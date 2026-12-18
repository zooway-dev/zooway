"""One asynchronous loopback supplier for both the timed runs and the live-connection barrier."""
import asyncio
import json
import threading
import uuid
from contextlib import contextmanager

from chat_chain_smoke import HOST, USAGE


class IncompleteChunkedBody(asyncio.IncompleteReadError):
    def __init__(self, body, waiting_for):
        super().__init__(bytes(body), None)
        self.waiting_for = waiting_for


async def read_body(reader, headers):
    if headers.get(b"transfer-encoding", b"").lower() != b"chunked":
        return await reader.readexactly(int(headers.get(b"content-length", 0)))
    body = bytearray()
    while True:
        header = await reader.readline()
        if not header.endswith(b"\r\n"):
            raise IncompleteChunkedBody(body, "chunk_size")
        size = int(header.split(b";", 1)[0].strip(), 16)
        if size == 0:
            break
        body.extend(await reader.readexactly(size))
        assert await reader.readexactly(2) == b"\r\n"
    while True:
        trailer = await reader.readline()
        if trailer == b"\r\n":
            break
        if not trailer.endswith(b"\r\n"):
            raise IncompleteChunkedBody(body, "trailer_end")
    return bytes(body)


async def headers_of(reader):
    block = await reader.readuntil(b"\r\n\r\n")
    first, *lines = block[:-4].split(b"\r\n")
    return first, {k.lower(): v.strip() for k, v in (line.split(b":", 1) for line in lines)}


def frame(base, **fields):
    return b"data: " + json.dumps(dict(base, **fields), separators=(",", ":")).encode() + b"\n\n"


class Upstream:
    def __init__(self, barrier):
        self.barrier = barrier
        self.live = self.peak = self.cancelled = 0
        self.ready = threading.Event()
        self.loop = asyncio.new_event_loop()

    async def handle(self, reader, writer):
        active = False
        try:
            _, headers = await headers_of(reader)
            body = json.loads(await read_body(reader, headers))
            prompt = body["messages"][-1]["content"]
            if prompt == "supplier-error":
                raw = b'{"error":{"message":"controlled supplier rejection"}}'
                writer.write(b"HTTP/1.1 500 Server Error\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: " +
                             str(len(raw)).encode() + b"\r\n\r\n" + raw)
                await writer.drain()
                return
            base = {"id": str(uuid.uuid4()), "model": body["model"], "object": "chat.completion.chunk"}
            writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n")
            part = frame(base, choices=[{"index": 0, "delta": {"content": "x "}, "finish_reason": None}])
            def send(chunk):
                writer.write(f"{len(chunk):x}\r\n".encode() + chunk + b"\r\n")
            send(part)
            await writer.drain()
            if prompt == "incomplete-affinity":
                # A perfectly valid HTTP end, with no successful Chat terminal frame.
                writer.write(b"0\r\n\r\n")
                await writer.drain()
                return
            if prompt == "affinity-cancel":
                await asyncio.sleep(.5)
            elif prompt == "hold-open":
                active = True
                self.live += 1
                self.peak = max(self.live, self.peak)
                if self.live >= self.barrier:
                    self.release.set()
                await asyncio.wait_for(self.release.wait(), 80)
            elif prompt == "cancel-after-first":
                if await asyncio.wait_for(reader.read(1), 8) == b"":
                    self.cancelled += 1
                return
            else:
                for _ in range(11):
                    await asyncio.sleep(.004)
                    send(part)
                    await writer.drain()
            send(frame(base, usage=USAGE, choices=[]))
            send(b"data: [DONE]\n\n")
            writer.write(b"0\r\n\r\n")
            await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            if active:
                self.live -= 1
            writer.close()

    async def start(self):
        self.release = asyncio.Event()
        self.server = await asyncio.start_server(self.handle, HOST, 0, backlog=16384)
        self.server_port = self.server.sockets[0].getsockname()[1]
        self.ready.set()

    def run(self):
        self.loop.run_until_complete(self.start())
        self.loop.run_forever()
        self.server.close()
        self.loop.run_until_complete(self.server.wait_closed())
        self.loop.close()


@contextmanager
def supplier(barrier):
    mock = Upstream(barrier)
    thread = threading.Thread(target=mock.run, daemon=True)
    thread.start()
    assert mock.ready.wait(10)
    try:
        yield mock
    finally:
        mock.loop.call_soon_threadsafe(mock.loop.stop)
        thread.join(10)
