"""An HTTP/1.1 load client and an independently scheduled, keep-alive SSE supplier on loopback."""
import asyncio
import json
import math
import multiprocessing
import time
import uuid
from collections import Counter
from contextlib import contextmanager
from types import SimpleNamespace

from billing_latency_smoke import MODEL
from chat_chain_smoke import HOST, USAGE
from performance_modes_upstream import IncompleteChunkedBody, frame, headers_of, read_body


class Wave:
    def __init__(self, count, manual=False):
        self.count = count
        self.manual = manual
        self.release = asyncio.Event()
        self.active = set()
        self.seen = set()
        self.rejected = set()
        self.peers = set()
        self.output_limits = Counter()
        self.duplicates = self.peak = 0
        self.first = self.last = 0.0
        self.timed_out = False

    async def wait(self, ordinal, peer, output_limit):
        if ordinal in self.seen or not 0 <= ordinal < self.count:
            self.duplicates += 1
            return
        self.peers.add(peer)
        self.output_limits[output_limit] += 1
        self.seen.add(ordinal)
        self.active.add(ordinal)
        self.last = time.monotonic()
        if not self.first:
            self.first = self.last
        self.peak = max(self.peak, len(self.active))
        if not self.manual and len(self.seen | self.rejected) == self.count:
            self.release.set()
        try:
            await asyncio.wait_for(self.release.wait(), 90)
        except asyncio.TimeoutError:
            self.timed_out = True
            self.release.set()
        finally:
            self.active.discard(ordinal)


async def supplier_process(control):
    waves = {}
    accepted_connections = 0

    async def reply(reader, writer):
        nonlocal accepted_connections
        accepted_connections += 1
        try:
            while True:
                _, headers = await headers_of(reader)
                request = json.loads(await read_body(reader, headers))
                prompt = request["messages"][-1]["content"]
                base = {"id": str(uuid.uuid4()), "model": request["model"], "object": "chat.completion.chunk"}
                def send(data):
                    writer.write(f"{len(data):x}\r\n".encode() + data + b"\r\n")
                writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n")
                send(frame(base, choices=[{"index": 0, "delta": {"content": "x "}, "finish_reason": None}]))
                await writer.drain()
                if prompt.startswith("burst/"):
                    _, cohort, ordinal = prompt.split("/")
                    await waves[cohort].wait(int(ordinal), writer.get_extra_info("peername"), request.get("max_tokens"))
                send(frame(base, usage=USAGE, choices=[]))
                send(b"data: [DONE]\n\n")
                writer.write(b"0\r\n\r\n")
                await writer.drain()
                if headers.get(b"connection", b"").lower() == b"close":
                    break
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            writer.close()

    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    def command():
        op, name, arg = control.recv()
        if op in ("arm","hold"):
            waves[name] = Wave(arg, manual=op == "hold")
            control.send(True)
        elif op == "release":
            waves[name].release.set()
            control.send(True)
        elif op == "rejected":
            wave = waves[name]
            wave.rejected.update(arg)
            if len(wave.seen | wave.rejected) == wave.count:
                wave.release.set()
            control.send(True)
        elif op == "stats":
            wave = waves[name]
            control.send(dict(uniqueArrived=len(wave.seen), livePeak=wave.peak, duplicateOrdinals=wave.duplicates,
                              uniqueTcpPeers=len(wave.peers), barrierTimedOut=wave.timed_out,
                              requestedOutputLimits=dict(wave.output_limits),
                              tcpPeersReusedFromPriorWave=(len(wave.peers & waves[arg].peers) if arg else 0),
                              firstToLastArrivalMs=round(1000 * (wave.last - wave.first), 2)))
        elif op == "accepted_connections":
            control.send(accepted_connections)
        elif op == "stop":
            stop.set()
    async with await asyncio.start_server(reply, HOST, 0, backlog=16384) as server:
        control.send(server.sockets[0].getsockname()[1])
        loop.add_reader(control.fileno(), command)
        await stop.wait()


def start_supplier(pipe):
    asyncio.run(supplier_process(pipe))


@contextmanager
def burst_supplier():
    parent, child = multiprocessing.Pipe()
    process = multiprocessing.get_context("spawn").Process(target=start_supplier, args=(child,))
    process.start()
    child.close()
    try:
        assert parent.poll(15), "Mock failed to listen"
        def command(op, wave, arg=None):
            parent.send((op, wave, arg))
            if not parent.poll(15):
                raise TimeoutError("Mock control channel is unresponsive")
            return parent.recv()
        yield SimpleNamespace(server_port=parent.recv(), command=command, pid=process.pid)
    finally:
        if process.is_alive():
            parent.send(("stop", "", None))
        process.join(5)
        if process.is_alive():
            process.terminate()
            process.join()
        parent.close()


def complete_mock_reply(data):
    frames = [line for line in data.splitlines() if line]
    if len(frames) != 3 or frames[-1] != b"data: [DONE]" or not all(line.startswith(b"data: ") for line in frames):
        return False
    first, second = (json.loads(line[6:]) for line in frames[:2])
    return (first.get("choices") == [{"index": 0, "delta": {"content": "x "}, "finish_reason": None}]
            and second.get("choices") == [] and second.get("usage") == USAGE
            and first.get("id") and first.get("id") == second.get("id")
            and all(f.get("model")==MODEL and f.get("object")=="chat.completion.chunk" for f in (first, second))
            and data.endswith(b"data: [DONE]\n\n"))


async def single(port, key, prompt, start, existing, raw_mock, *, verify_sse=False):
    reader, writer = existing or (None, None)
    initiated = time.perf_counter()
    connected = sent = headers_at = body_at = None
    response_bytes = 0
    ident, status = "", 0
    try:
        if writer is None:
            reader, writer = await asyncio.open_connection(HOST, port)
        connected = time.perf_counter()
        payload = {"model": MODEL, "stream": True, "max_tokens": 16,
                   "messages": [{"role": "user", "content": prompt}]}
        if verify_sse:
            payload["stream_options"] = {"include_usage": True}
        body = json.dumps(payload).encode()
        path = "/v1/chat/completions" if raw_mock else "/gateway/v1/chat/completions"
        writer.write((f"POST {path} HTTP/1.1\r\nHost: {HOST}\r\nAuthorization: Bearer {key}\r\n"
                      f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n\r\n").encode() + body)
        sent = time.perf_counter()
        await writer.drain()
        first, headers = await headers_of(reader)
        headers_at = time.perf_counter()
        status = int(first.split()[1])
        ident = str(uuid.UUID(headers[b"x-request-id"].decode())) if not raw_mock else prompt
        data = await read_body(reader, headers)
        body_at = time.perf_counter()
        response_bytes = len(data)
        code = headers.get(b"x-gateway-error-code", b"").decode("ascii", "replace")
        if status == 200:
            if verify_sse and not complete_mock_reply(data):
                code = "invalid_mock_frames"
            elif b"[DONE]" not in data or b'"usage"' not in data:
                code = "incomplete_sse"
        elif not code:
            code = data.decode("utf-8", "replace")[:240] or "empty_http_error"
    except (ConnectionError, TimeoutError, OSError, asyncio.IncompleteReadError, ValueError, KeyError) as error:
        # A committed 200 may end before the last SSE chunk. Keep its header ID for wallet reconciliation.
        code = f"{type(error).__name__}: {error}"
        if isinstance(error, IncompleteChunkedBody) and status == 200:
            has_done = b"[DONE]" in error.partial
            code = f"missing_http_chunk_terminator bytes={len(error.partial)} done={has_done} waitingFor={error.waiting_for}"
    elapsed = round((time.perf_counter() - start) * 1000, 3)
    marks = {label: round((stamp-start)*1000,3) for label, stamp in
             (("initiatedMs",initiated),("connectedMs",connected),("sentMs",sent),("headersMs",headers_at)) if stamp}
    if verify_sse and body_at is not None:
        marks.update(bodyMs=(body_at-start)*1000, bodyBytes=response_bytes)
    return (reader, writer), dict(requestId=ident, status=status, error=code, elapsedMs=elapsed, **marks)


async def wave(port, key, count, name, conns=None, raw_mock=False, on_failure=None):
    # Every worker is registered on a single start event before the timer starts. Cold includes the TCP handshake.
    barrier = asyncio.Event()
    start = 0.0
    async def worker(index):
        await barrier.wait()
        try:
            result = await asyncio.wait_for(single(port, key, f"burst/{name}/{index}", start,
                                                  conns[index] if conns is not None else None, raw_mock), 150)
        except asyncio.TimeoutError:
            result = (None, None), dict(requestId="", status=0, error="client_deadline_150s",
                                        elapsedMs=round(1000 * (time.perf_counter() - start), 3))
        if on_failure and result[1]["status"] != 200:
            on_failure(index)
        return result
    jobs = [asyncio.create_task(worker(i)) for i in range(count)]
    await asyncio.sleep(0)
    start = time.perf_counter()
    barrier.set()
    done = await asyncio.gather(*jobs)
    elapsed = time.perf_counter() - start
    connections, rows = zip(*done)
    return connections, rows, elapsed


def summarize(rows, seconds):
    times = sorted(row["elapsedMs"] for row in rows)
    errors = Counter(f"{row['status']} {row['error']}" for row in rows if row["error"] or row["status"] != 200)
    spans = {}
    for name in ("initiatedMs", "sentMs"):
        marks = [row[name] for row in rows if name in row]
        if marks:
            spans[name] = round(max(marks) - min(marks), 3)
    return dict(attempted=len(rows), successes=len(rows) - errors.total(), errorClasses=errors,
                status=Counter(row["status"] for row in rows), seconds=round(seconds, 3), clientLaunchSpan=spans,
                latencyMs={p: times[math.ceil(len(times) * p / 100) - 1] for p in (50, 95, 99)})


async def close_streams(connections):
    writers = [w for _, w in connections if w is not None]
    for writer in writers:
        writer.close()
    await asyncio.gather(*(w.wait_closed() for w in writers), return_exceptions=True)
