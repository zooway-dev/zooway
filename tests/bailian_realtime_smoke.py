"""A real WebSocket client, Gateway and optional standalone Protocol talk to a loopback DashScope peer."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import socket
import struct
import threading
import time
import unittest
import uuid
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlsplit

from chat_chain_smoke import HOST, jsonl_rows, request_body, service


PLUS = "qwen-audio-3.1-realtime-plus"
FLASH = "qwen-audio-3.1-realtime-flash"
ALIAS = "studio-audio"
USAGE = {"total_tokens": 38, "input_tokens": 31, "output_tokens": 7,
         "input_tokens_details": {"text_tokens": 11, "audio_tokens": 20, "cached_tokens": 0,
                                 "cached_tokens_details": {"audio_tokens": 0}},
         "output_tokens_details": {"text_tokens": 2, "audio_tokens": 5},
         "plugins": {"search": {"count": 1, "strategy": "agent"}}}
PRIVATE_MARKER = "private fixture extension in usage"
WIRE_USAGE = {**USAGE, "vendor_extension": {"transcript": PRIVATE_MARKER}, "output_token_details": None,
              "input_tokens_details": {**USAGE["input_tokens_details"], "prompt": PRIVATE_MARKER, "image_tokens": 0},
              "plugins": {"search": {**USAGE["plugins"]["search"], "query": PRIVATE_MARKER}}}
# These supplier confirmations intentionally omit response.created, so their individual start times stay unknown.
INCOMPLETE_RECEIPTS = {
    "only-done": ({"input_tokens": -1, "output_tokens": PRIVATE_MARKER, "total_tokens": 7},
                  {"_invalidMetering": True, "total_tokens": 7}),
    "image-input": ({"input_tokens": 10, "input_tokens_details": {"audio_tokens": 6, "image_tokens": 4}},
                    {"_invalidMetering": True, "input_tokens": 10, "input_tokens_details": {"audio_tokens": 6}}),
    "unknown-search": ({"input_tokens": 10, "plugins": {"search": {}}},
                       {"input_tokens": 10, "plugins": {"search": {}}, "_textOutputIncludedInAudio": True}),
}
AUDIO = base64.b64encode(b"offline audio sample " * 5000).decode()
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def accept(key):
    return base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()


def send_frame(sock, opcode, body, *, masked=False, final=True):
    header = bytearray([(128 if final else 0) | opcode])
    mask_flag = 128 if masked else 0
    length = len(body)
    if length < 126:
        header.append(mask_flag | length)
    else:
        header.append(mask_flag | (126 if length < 65536 else 127))
        header.extend(struct.pack("!H" if length < 65536 else "!Q", length))
    if masked:
        mask = os.urandom(4)
        header.extend(mask)
        body = bytes(b ^ mask[index % 4] for index, b in enumerate(body))
    sock.sendall(header + body)


def read_frame(stream):
    header = stream.read(2)
    if not header:
        return 8, b""
    opcode, length = header[0] & 15, header[1] & 127
    if length >= 126:
        width = 2 if length == 126 else 8
        length = int.from_bytes(stream.read(width), "big")
    if length > 9 * 1024 * 1024:
        raise ValueError("unexpected fixture frame size")
    mask = stream.read(4) if header[1] & 128 else None
    data = stream.read(length)
    if len(data) != length:
        raise EOFError("truncated WebSocket fixture frame")
    return opcode, bytes(v ^ mask[i % 4] for i, v in enumerate(data)) if mask else data


class Peer(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def control_reply(self, value):
        if self.headers.get("Authorization") != "Bearer " + self.server.service_token:
            self.send_error(401)
            return
        blob = json.dumps(value).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(blob)))
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        self.wfile.write(blob)

    def do_POST(self):
        if self.path == "/internal/provider-concurrency/refresh":
            request_body(self)
            now = int(time.time() * 1000)
            return self.control_reply({"round": now // 60000, "version": 1, "validUntilMs": now + 60000,
                                       "endpoints": {}, "resources": {}})
        if urlsplit(self.path).path == "/internal/media-batches/claim":
            if self.headers.get("Authorization") != "Bearer " + self.server.service_token:
                return self.send_error(401)
            self.send_response(204)
            self.end_headers()
            return
        if self.path not in ("/internal/billing/wallet/reserve", "/internal/billing/realtime/open"):
            return self.send_error(404)
        request_body(self)
        self.control_reply({"prepaid": False})

    def do_GET(self):
        if self.path == "/internal/accounts/access":
            return self.control_reply(self.server.snapshot)
        url = urlsplit(self.path)
        if url.path != "/api-ws/v1/realtime":
            self.send_error(404)
            return
        model = parse_qs(url.query)["model"][0]
        self.server.calls.append((model, dict((k.lower(), v) for k, v in self.headers.items())))
        if self.server.reject:
            self.send_error(429)
            return
        self.send_response(101)
        self.send_header("Connection", "Upgrade")
        self.send_header("Upgrade", "websocket")
        self.send_header("Sec-WebSocket-Accept", accept(self.headers["Sec-WebSocket-Key"]))
        self.end_headers()
        self.close_connection = True
        self.connection.settimeout(12)
        self.model, self.turn = model, 0
        self.observed_event_ids = set()
        self.wallet_peer = getattr(self.server, "funded_model", None) == model
        self.audio_ms = 0
        self.vad = False
        self.emit("session.created", session={"id": "fixture-session", "model": model})
        try:
            self.read_events()
        except (ConnectionError, EOFError):
            pass
        finally:
            self.server.closed_event_ids.update(self.observed_event_ids)
            self.server.closed.set()

    def emit(self, kind, **fields):
        send_frame(self.connection, 1, json.dumps({"type": kind, **fields}).encode())

    def read_events(self):
        while True:
            opcode, raw = read_frame(self.rfile)
            if opcode == 8:
                send_frame(self.connection, 8, raw)
                return
            if opcode == 9:
                send_frame(self.connection, 10, raw)
                continue
            event = json.loads(raw)
            self.server.messages.append(event)
            if isinstance(event.get("event_id"), str):
                self.observed_event_ids.add(event["event_id"])
            kind = event["type"]
            if kind == "session.update":
                self.vad = isinstance(event["session"].get("turn_detection"), dict)
                session = {"id": "fixture-session", **event["session"]}
                if self.wallet_peer and session.get("turn_detection") is None:
                    session.pop("turn_detection", None)  # Bailian omits the field when manual mode is active.
                self.emit("session.updated", session=session)
            elif kind == "input_audio_buffer.append":
                self.emit("response.audio.delta", delta=event["audio"])
                if self.wallet_peer and self.vad:
                    samples = base64.b64decode(event["audio"])
                    self.audio_ms += len(samples) // 32
                    if any(samples):
                        self.emit("input_audio_buffer.speech_stopped", audio_end_ms=self.audio_ms)
                        self.funded_turn()
            elif kind == "response.create":
                if self.wallet_peer:
                    self.funded_turn(late_details=event.get("event_id")=="late-usage-without-start")
                    continue
                reported = event.get("event_id")
                if reported in INCOMPLETE_RECEIPTS:
                    self.emit("response.done", response={"id": reported, "status": "completed", "usage": INCOMPLETE_RECEIPTS[reported][0]})
                    continue
                self.turn += 1
                self.emit("response.created", response={"id": f"turn-{self.turn}", "model": self.model})
                if self.turn == 1:
                    finished = {"id": "turn-1", "model": self.model, "status": "completed", "usage": WIRE_USAGE}
                    self.emit("response.done", response=finished)
                    self.emit("response.done", response=finished)
            elif kind == "response.cancel":
                self.emit("response.done", response={"id": f"turn-{self.turn}", "status": "cancelled"})


    def funded_turn(self, late_details=False):
        self.turn += 1
        response = {"id": f"turn-{self.turn}","model":self.model}
        usage = {key:value for key,value in USAGE.items() if key!="plugins"}
        if late_details:
            self.emit("response.done",response={**response,"status":"completed","usage":{"output_tokens":usage["output_tokens"]}})
        else:
            self.emit("response.created",response=response)
        self.emit("response.done",response={**response,"status":"completed","usage":usage})
        self.emit("response.done",response={**response,"status":"completed","usage":usage})


@contextmanager
def server():
    with ThreadingHTTPServer((HOST, 0), Peer) as peer:
        peer.calls, peer.messages, peer.closed_event_ids = [], [], set()
        peer.closed, peer.reject = threading.Event(), False
        peer.service_token = secrets.token_hex(32)
        peer.key = "sk-" + secrets.token_urlsafe(32)
        peer.ids = {name: str(uuid.uuid4()) for name in ("teamId", "userId", "keyId")}
        models = (PLUS, FLASH, ALIAS)
        peer.snapshot = {"keys": {hashlib.sha256(peer.key.encode()).hexdigest(): {
            **peer.ids, "retryEnabled": True, "affinityEnabled": False, "revision": 1,
            "customerRpmScopes": 0, "customerTpmScopes": 0}},
            "teamModels": {peer.ids["teamId"]: list(models)},
            "publicationEndpoints": {m: {"dashscope-realtime": ["bl-" + (PLUS if m == ALIAS else m)]} for m in (ALIAS, PLUS)}}
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        try:
            yield peer
        finally:
            peer.shutdown()
            thread.join()


class Wire:
    def __init__(self, sock, stream):
        self.sock, self.stream = sock, stream

    def send(self, kind, fragment=False, **kwargs):
        raw = json.dumps({"type": kind, **kwargs}).encode()
        if fragment:
            send_frame(self.sock, 1, raw[:64], masked=True, final=False)
            send_frame(self.sock, 0, raw[64:], masked=True)
        else:
            send_frame(self.sock, 1, raw, masked=True)

    def event(self, expected):
        opcode, raw = read_frame(self.stream)
        if opcode != 1:
            raise AssertionError(f"Expected {expected}, received frame opcode {opcode}, bytes {raw[:80]!r}")
        result = json.loads(raw)
        if result["type"] != expected:
            raise AssertionError(f"Expected {expected}, received {result['type']}")
        return result

    def close(self):
        send_frame(self.sock, 8, struct.pack("!H", 1000), masked=True)


@contextmanager
def handshake(port, path, headers=None):
    key = base64.b64encode(os.urandom(16)).decode()
    fields = {"Host": f"{HOST}:{port}", "Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
              "Sec-WebSocket-Key": key, **(headers or {})}
    request = f"GET {path} HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in fields.items()) + "\r\n"
    with socket.create_connection((HOST, port), timeout=10) as sock, sock.makefile("rb") as stream:
        sock.sendall(request.encode("ascii"))
        line = stream.readline()
        if not line.startswith(b"HTTP/"):
            raise AssertionError(f"No HTTP handshake: {line!r}")
        status = int(line.split()[1])
        received = http.client.parse_headers(stream)
        if status == 101 and received.get("Sec-WebSocket-Accept") != accept(key):
            raise AssertionError("Invalid server WebSocket accept")
        yield status, received, Wire(sock, stream)


def path(model):
    return "/gateway/v1/realtime?" + urlencode({"model": model})


class RealtimeTest(unittest.TestCase):
    def exercise(self, mode):
        work = Path(__file__).resolve().parents[1] / "logs" / "realtime-provider" / (mode + "-" + uuid.uuid4().hex[:12])
        work.mkdir(parents=True)
        with server() as peer, ExitStack() as stack:
            origin = f"http://{HOST}:{peer.server_port}"
            vendor_key = "offline-" + secrets.token_hex(20)
            log_dir = work / "logs"
            protocol_config = {"BAILIAN_BASE_URL": origin, "DASHSCOPE_API_KEY": vendor_key}
            models = [{"name": public, "native-endpoints": {"dashscope-realtime": "bl-" + model}}
                      for public, model in ((PLUS, PLUS), (FLASH, FLASH), (ALIAS, PLUS))]
            # This case compares file order with the WebSocket turn order. Each billing shard orders only its own rows.
            capture = {"ZOOWAY_LOG_DIR": str(log_dir), "ZOOWAY_LOG_REPORT_BILLING_SHARDS": "1"}
            config = {**capture, "GATEWAY_PROTOCOL_MODE": mode,
                      "SPRING_APPLICATION_JSON": json.dumps({"gateway": {"models": models}})}
            if mode == "embedded":
                config.update(protocol_config, GATEWAY_REQUEST_TIMEOUT="4s")
            else:
                internal = stack.enter_context(service("protocol", {**protocol_config, **capture}, work))
                config["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{internal}"
            config.update(GATEWAY_ACCOUNTS_CONTROL_URL=origin, CONTROL_ACCOUNTS_SERVICE_TOKEN=peer.service_token)
            port = stack.enter_context(service("gateway", config, work))
            self.verify_denials(port, peer)
            self.verify_turns(port, peer, ALIAS, vendor_key, log_dir)
            self.verify_rejected_event(port, peer, "session.update", session={"model": FLASH})
            clone = PLUS + "-teamvoice-32a1"
            self.verify_rejected_event(port, peer, "session.update", session={"voice": clone})
            self.verify_rejected_event(port, peer, "response.create", response={"voice": clone})
            if mode == "embedded":
                self.verify_deadline(port, peer, log_dir)

    def verify_denials(self, port, peer):
        with handshake(port, path("unknown"), {"Authorization": "Bearer " + peer.key}) as (status, _, _):
            self.assertEqual(status, 403)
        with handshake(port, path(PLUS)) as (status, _, _):
            self.assertEqual(status, 401)
        with handshake(port, path(FLASH), {"Authorization": "Bearer " + peer.key}) as (status, _, _):
            self.assertEqual(status, 403)
        with handshake(port, "/internal/realtime?endpoint=bl-" + PLUS) as (status, _, _):
            self.assertEqual(status, 404)
        self.assertEqual(peer.calls, [])
        peer.reject = True
        with handshake(port, path(PLUS), {"Authorization": "Bearer " + peer.key}) as (status, _, _):
            self.assertEqual(status, 429)
        peer.reject = False
        self.assertEqual(len(peer.calls), 1)

    def verify_turns(self, port, peer, model, vendor_key, log_dir):
        headers = {"Authorization": "Bearer " + peer.key, "Cookie": "s=fixture-only", "X-Gateway-Team-Id": "forged",
                   "X-Gateway-Public-Model": "other", "X-Request-Id": "spoofed"}
        with handshake(port, path(model), headers) as (status, handshake_headers, wire):
            self.assertEqual(status, 101)
            request_id = handshake_headers["X-Request-Id"]
            self.assertTrue(request_id and request_id != "spoofed")
            self.assertEqual(wire.event("session.created")["session"]["model"], model)
            voice = "longanqian_v3.1"
            wire.send("session.update", session={"model": model, "voice": voice, "instructions": "private fixture instruction"})
            updated = wire.event("session.updated")["session"]
            self.assertEqual((updated["model"], updated["voice"]), (model, voice))
            wire.send("input_audio_buffer.append", fragment=True, audio=AUDIO)
            self.assertEqual(wire.event("response.audio.delta")["delta"], AUDIO)
            wire.send("response.create", response={"model": model, "voice": "qwen-audio-3.1-tts-flash-zora_bg"})
            self.assertEqual(wire.event("response.created")["response"]["model"], model)
            for _ in range(2):
                self.assertEqual(wire.event("response.done")["response"]["usage"], WIRE_USAGE)
            wire.send("response.create")
            wire.event("response.created")
            wire.send("response.cancel")
            self.assertEqual(wire.event("response.done")["response"]["status"], "cancelled")
            for turn, (raw, _) in INCOMPLETE_RECEIPTS.items():
                wire.send("response.create", event_id=turn)
                self.assertEqual(wire.event("response.done")["response"]["usage"], raw)
            wire.send("response.create")
            wire.event("response.created")
            wire.close()
        self.assertTrue(peer.closed.wait(3), "The supplier WebSocket stayed open after the client closed")
        supplier_model, sent = peer.calls[-1]
        self.assertEqual(supplier_model, PLUS if model == ALIAS else model)
        self.assertEqual(sent.get("authorization"), "Bearer " + vendor_key)
        for header in ("cookie", "x-request-id", "x-gateway-public-model", "x-gateway-team-id"):
            self.assertNotIn(header, sent)
        self.assertEqual(peer.messages[0]["session"]["model"], supplier_model)
        self.assertEqual(peer.messages[2]["response"]["model"], supplier_model)
        events = self.turns(log_dir, request_id, "billing")
        self.assertEqual(len(events), 3 + len(INCOMPLETE_RECEIPTS))
        self.assertEqual(len({e["attemptId"] for e in events}), 1)
        for e in events:
            self.assertEqual((e["api"], e["sessionId"], e["publicModel"], e["outboundModel"]),
                             ("dashscope-realtime", "fixture-session", model, supplier_model))
            self.assertEqual((e["providerId"], e["endpointId"]), ("bailian-beijing", "bl-" + supplier_model))
            for name, value in peer.ids.items():
                self.assertEqual(e.get(name), value)
        self.assertEqual([(e["upstreamResponseId"], e["status"], e["usageFinal"], e["usage"]) for e in events],
                         [("turn-1", "completed", True, {**USAGE, "_textOutputIncludedInAudio": True}), ("turn-2", "cancelled", False, None),
                          *((turn, "completed", True, clean) for turn, (_, clean) in INCOMPLETE_RECEIPTS.items()),
                          ("turn-3", "unknown", False, None)])
        self.assertTrue(all(e["startedAt"] is None for e in events if e["upstreamResponseId"] in INCOMPLETE_RECEIPTS))
        self.assertTrue(all(e["startedAt"] for e in events if e["upstreamResponseId"] not in INCOMPLETE_RECEIPTS))
        self.assertEqual(self.turns(log_dir, request_id, "trace"), events)
        logs = json.dumps(jsonl_rows(log_dir, "billing") + jsonl_rows(log_dir, "trace"))
        for secret in (AUDIO[:60], peer.key, vendor_key, "private fixture instruction", PRIVATE_MARKER):
            self.assertNotIn(secret, logs)
        self.assertEqual(len(peer.calls), 2)

    @staticmethod
    def turns(log_dir, request_id, stream, expected=3 + len(INCOMPLETE_RECEIPTS)):
        deadline = time.monotonic() + 4
        while True:
            events = [row for row in jsonl_rows(log_dir, stream)
                      if row["event"] == "realtime_response_usage" and row["requestId"] == request_id]
            if len(events) >= expected or time.monotonic() > deadline:
                return events
            time.sleep(.03)

    def verify_rejected_event(self, port, peer, event, **fields):
        old_count = len(peer.messages)
        with handshake(port, path(PLUS), {"Authorization": "Bearer " + peer.key}) as (status, _, wire):
            self.assertEqual(status, 101)
            wire.event("session.created")
            wire.send(event, **fields)
            opcode, raw = read_frame(wire.stream)
            self.assertEqual((opcode, int.from_bytes(raw[:2], "big")), (8, 1008))
        self.assertEqual(len(peer.messages), old_count)

    def verify_deadline(self, port, peer, log_dir):
        with handshake(port, path(PLUS), {"Authorization": "Bearer " + peer.key}) as (status, headers, wire):
            self.assertEqual(status, 101)
            request_id = headers["X-Request-Id"]
            wire.event("session.created")
            wire.send("response.create")
            wire.event("response.created")
            wire.event("response.done")
            wire.event("response.done")
            wire.send("response.create")
            wire.event("response.created")
            peer.closed.clear()
            opcode, _ = read_frame(wire.stream)
            self.assertEqual(opcode, 8)
        self.assertTrue(peer.closed.wait(3), "Deadline left the supplier connection running")
        pending = self.turns(log_dir, request_id, "billing", expected=2)[-1]
        self.assertEqual((pending["upstreamResponseId"], pending["status"], pending["reason"], pending["usage"]),
                         ("turn-2", "unknown", "deadline", None))

    def test_embedded_two_way_websocket(self):
        self.exercise("embedded")

    def test_remote_managed_websocket(self):
        self.exercise("remote")


if __name__ == "__main__":
    unittest.main(verbosity=2)
