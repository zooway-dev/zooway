"""Bedrock REST transport, checked against an independent SigV4 verifier and a fragmented AWS EventStream."""
import hashlib
import hmac
import base64
import json
import secrets
import struct
import threading
import time
import unittest
import uuid
import zlib
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from unittest.mock import patch
from urllib.parse import quote

from accounts_smoke import wait_for_model_key
from chat_chain_smoke import HOST, jsonl_rows, post, read_sse_frame, service, service_directory, sse_data
from conversation_conversion_smoke import INTERNAL, PROFILES, inputs
from runtime_catalog_fixture import CatalogHandler, request_body, runtime_snapshot


COUNTS = {"inputTokens": 6, "outputTokens": 3, "cacheReadInputTokens": 8, "cacheWriteInputTokens": 4,
          "totalTokens": 21, "cacheDetails": [{"ttl": "1h", "inputTokens": 3}, {"ttl": "5m", "inputTokens": 1}]}
MODEL = "arn:aws:bedrock:us-west-2:123456789012:inference-profile/local"
SECRET = "local-secret-only"


def valid_signature(path, headers, body):
    credential, signed, actual = headers.get("Authorization", "").removeprefix("AWS4-HMAC-SHA256 ").split(", ")
    key, scope = credential.removeprefix("Credential=").split("/", 1)
    date, region, service_name, suffix = scope.split("/")
    names = signed.removeprefix("SignedHeaders=")
    if (key, region, service_name, suffix, headers.get("x-amz-security-token")) != (
            "fixture-access-id", "us-west-2", "bedrock", "aws4_request", "local-session"):
        return False
    if names != "content-type;host;x-amz-date;x-amz-security-token":
        return False
    fields = "".join(f"{name}:{headers[name]}\n" for name in names.split(";"))
    canonical = "\n".join(["POST", quote(path, safe="/-._~"), "", fields, names, hashlib.sha256(body).hexdigest()])
    to_sign = "\n".join(["AWS4-HMAC-SHA256", headers["x-amz-date"], scope, hashlib.sha256(canonical.encode()).hexdigest()])
    signing = ("AWS4" + SECRET).encode()
    for component in (date, region, service_name, suffix):
        signing = hmac.digest(signing, component.encode(), "sha256")
    return hmac.compare_digest(hmac.new(signing, to_sign.encode(), "sha256").hexdigest(), actual.removeprefix("Signature="))


def frame(event, data, message="event"):
    headers = bytearray()
    for name, value in ((":message-type", message), (":event-type" if message == "event" else ":exception-type", event),
                        (":content-type", "application/json")):
        key, val = name.encode(), value.encode()
        headers.extend(bytes([len(key)]) + key + b"\x07" + struct.pack(">H", len(val)) + val)
    payload = json.dumps(data).encode()
    head = struct.pack(">II", 16 + len(headers) + len(payload), len(headers))
    initial = head + struct.pack(">I", zlib.crc32(head)) + headers + payload
    return initial + struct.pack(">I", zlib.crc32(initial))


class Bedrock(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        body = request_body(self)
        self.server.last_wire = bytes(body)
        data = json.loads(body)
        signature = valid_signature(self.path, self.headers, body)
        self.server.calls.put((self.path, data, signature, self.headers.get("Accept")))
        status = 403 if not signature else (429 if self.server.variant == "429" else 200)
        stream = self.path.endswith("/converse-stream")
        self.send_response(status)
        self.send_header("x-amzn-requestid", "aws-request-123")
        self.send_header("Content-Type", "application/vnd.amazon.eventstream" if stream and status == 200 else "application/json")
        if status == 429:
            self.send_header("Retry-After", "4")
        self.end_headers()
        if status != 200:
            self.wfile.write(b'{"message":"provider rejected request"}')
        elif self.path.endswith("/chat/completions"):
            self.wfile.write(b'{"model":"wire","choices":[{"message":{"content":"native"}}]}')
        elif not stream:
            self.wfile.write(json.dumps({"output": {"message": {"role": "assistant", "content": [
                {"text": "answer"}, {"toolUse": {"toolUseId": "call-new", "name": "weather", "input": {"city": "Paris"}}}]}},
                                        "usage": COUNTS, "stopReason": "tool_use"}).encode())
        else:
            self.stream()

    def stream(self):
        start = frame("messageStart", {"role": "assistant"})
        if self.server.variant == "crc":
            self.wfile.write(start[:-1] + bytes([start[-1] ^ 1]))
            return
        if self.server.variant == "prelude":
            self.wfile.write(start[:8] + bytes([start[8] ^ 1]) + start[9:])
            return
        if self.server.variant == "exception":
            self.wfile.write(frame("modelStreamErrorException", {"message": "provider stream failed"}, "exception"))
            return
        if self.server.variant == "truncated":
            self.wfile.write(start[:-1])
            return
        self.wfile.write(start[:7])
        self.wfile.flush()
        time.sleep(.1)
        delta = frame("contentBlockDelta", {"contentBlockIndex": 0, "delta": {"text": "answer"}})
        self.wfile.write(start[7:] + delta)
        self.wfile.flush()
        if self.server.gate is not None:
            self.server.gate.wait(8)
        self.wfile.write(frame("contentBlockStop", {"contentBlockIndex": 0}) +
                         frame("contentBlockStart", {"contentBlockIndex": 1, "start": {"toolUse": {"toolUseId": "call-new", "name": "weather"}}}) +
                         frame("contentBlockDelta", {"contentBlockIndex": 1, "delta": {"toolUse": {"input": '{"city":'}}}) +
                         frame("contentBlockDelta", {"contentBlockIndex": 1, "delta": {"toolUse": {"input": '"Paris"}'}}}) +
                         frame("contentBlockStop", {"contentBlockIndex": 1}) + frame("messageStop", {"stopReason": "tool_use"}) +
                         frame("metadata", {"usage": COUNTS}))


class BedrockSmoke(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        stack = ExitStack()
        cls.addClassCleanup(stack.close)
        cls.root = Path(stack.enter_context(service_directory()))
        cls.vendor = stack.enter_context(ThreadingHTTPServer((HOST, 0), Bedrock))
        cls.vendor.calls = Queue()
        cls.vendor.gate = None
        cls.vendor.variant = ""
        worker = threading.Thread(target=cls.vendor.serve_forever, daemon=True)
        worker.start()
        stack.callback(worker.join)
        stack.callback(cls.vendor.shutdown)
        base = f"http://{HOST}:{cls.vendor.server_port}/openai/v1"

        def snapshot(env, settings):
            catalog = runtime_snapshot(env, settings)
            catalog["providers"] = [{"id": "amazon-bedrock", "baseUrl": base, "apiKeyEnv": "FIXTURE_AWS"}]
            endpoint = {"id": "converse", "providerId": "amazon-bedrock", "modelId": "wire", "providerEndpointId": MODEL,
                        "enabled": True, "maxOutputTokens": 120, "requestProfiles": {}, "validationStatus": "passed", "taskProtocols": []}
            catalog["endpoints"] = [{**endpoint, "protocols": ["bedrock-converse"], "approvedProtocols": list(PROFILES.values()),
                                     "protocolConversions": {p: "bedrock-converse" for p in PROFILES.values()}},
                                    {**endpoint, "id": "native", "protocols": ["openai-chat"], "approvedProtocols": ["openai-chat"]}]
            catalog["publications"] = [{"modelId": "wire", "publicModel": "public", "endpointIds": ["converse"],
                "requestProfiles": {}, "apiEndpoints": {api: ["converse"] for api in PROFILES.values()}}]
            return catalog

        stack.enter_context(patch("runtime_catalog_fixture.runtime_snapshot", snapshot))
        cls.port = stack.enter_context(service("protocol", {"BEDROCK_BASE_URL": base, "BEDROCK_CHAT_AUTH": "aws-sigv4",
            "FIXTURE_AWS_ACCESS_KEY_ID": "fixture-access-id", "FIXTURE_AWS_SECRET_ACCESS_KEY": SECRET,
            "FIXTURE_AWS_SESSION_TOKEN": "local-session", "FIXTURE_AWS_REGION": "us-west-2"}, cls.root))
        cls.convert_key = "sk-" + secrets.token_urlsafe(32)
        digest = hashlib.sha256(cls.convert_key.encode()).hexdigest()
        original = CatalogHandler.control_fixture

        def control_fixture(handler):
            if handler.path == "/internal/accounts/access":
                keys = handler.server.access["keys"]
                if digest not in keys:
                    client = next(iter(keys.values()))
                    keys[digest] = {**client, "keyId": str(uuid.uuid4()), "allowProtocolConversion": True}
            return original(handler)

        stack.enter_context(patch.object(CatalogHandler, "control_fixture", control_fixture))
        gateway_dir = cls.root / "gateway"
        gateway_dir.mkdir()
        cls.gateway = stack.enter_context(service("gateway", {"GATEWAY_PROTOCOL_MODE": "remote",
            "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{cls.port}"}, gateway_dir))

    def send(self, api, rid, stream=False, allow=True, endpoint="converse"):
        headers = {"X-Request-Id": rid, "X-Attempt-Id": "attempt-" + rid, "X-Gateway-Endpoint-Id": endpoint,
                   "X-Gateway-Public-Model": "public", "X-Gateway-Prepaid-Max-Output-Tokens": "11",
                   "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}
        if allow:
            headers["X-Gateway-Allow-Protocol-Conversion"] = "true"
        if api == "gemini":
            headers["X-Gateway-Gemini-Action"] = "streamGenerateContent" if stream else "generateContent"
        return post(self.port, "/internal/" + INTERNAL[api], inputs(api, stream), headers)

    def event(self, stream, rid, kind):
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            found = [e for e in jsonl_rows(self.root, stream) if e["requestId"] == rid and e["event"] == kind]
            if found:
                self.assertEqual(1, len(found))
                return found[0]
            time.sleep(.05)
        self.fail(f"{kind} for {rid} missing")

    def test_converse_json_and_stream(self):
        for api in PROFILES:
            for stream in (False, True):
                rid = f"bedrock-{api}-{int(stream)}"
                with self.subTest(api=api, stream=stream), self.send(api, rid, stream) as response:
                    self.assertEqual(200, response.status)
                    if stream:
                        self.assertIn("text/event-stream", response.getheader("Content-Type"))
                        result = "".join(sse_data(response))
                    else:
                        result = json.dumps(json.load(response))
                    for marker in ("public", "answer", "call-new", "Paris"):
                        self.assertIn(marker, result)
                path, body, signed, accept = self.vendor.calls.get(timeout=1)
                self.assertTrue(signed)
                self.assertEqual("/model/" + quote(MODEL, safe="") + ("/converse-stream" if stream else "/converse"), path)
                self.assertEqual("application/vnd.amazon.eventstream" if stream else "application/json", accept)
                self.assertEqual(11, body["inferenceConfig"]["maxTokens"])
                self.assertEqual("weather", body["toolConfig"]["tools"][0]["toolSpec"]["name"])
                self.assertIn("call_old", json.dumps(body["messages"]))
                self.assertNotIn("stream", body)
                self.assertNotIn("model", body)
                row = self.event("billing", rid, "attempt_finished")
                self.assertTrue(row["usageFinal"])
                self.assertEqual("bedrock-converse", row["nativeProtocol"])
                self.assertEqual("aws-request-123", row["providerRequestId"])
                usage = row["reconciliation"]
                self.assertEqual(("consistent", 18, 8, 10, 4, 3, 3, 21), tuple(usage[k] for k in (
                    "status", "inputTokens", "cacheHitTokens", "cacheMissTokens", "cacheWriteTokens", "cacheWrite1hTokens", "outputTokens", "totalTokens")))

    def test_native_and_permissions(self):
        with self.send("chat", "default-native", allow=False) as response:
            self.assertEqual(503, response.status)
        self.assertTrue(self.vendor.calls.empty())
        with self.send("chat", "signed-native", endpoint="native", allow=False) as response:
            self.assertEqual(200, response.status, response.read())
        path, body, signed, _ = self.vendor.calls.get(timeout=1)
        self.assertTrue(signed)
        self.assertEqual("/openai/v1/chat/completions", path)
        self.assertEqual(MODEL, body["model"])

    def test_gateway_filters_converse_and_delegates_an_authorized_key(self):
        body = inputs("chat", False)
        deadline = time.monotonic() + 8
        while True:
            with post(self.gateway, "/gateway/v1/chat/completions", body, {"X-Gateway-Allow-Protocol-Conversion": "true"}) as response:
                if response.status == 503 and time.monotonic() < deadline:
                    time.sleep(.1)
                    continue
                self.assertEqual(404, response.status, response.read())
                break
        self.assertTrue(self.vendor.calls.empty())
        with post(self.gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + self.convert_key}) as response:
            self.assertEqual(200, response.status)
            self.assertEqual("answer", json.load(response)["choices"][0]["message"]["content"])
        path, outgoing, signed, _ = self.vendor.calls.get(timeout=1)
        self.assertEqual("/model/" + quote(MODEL, safe="") + "/converse", path)
        self.assertTrue(signed)
        self.assertEqual(11, outgoing["inferenceConfig"]["maxTokens"])

    def test_signed_converse_body_restores_from_recorded_prompt(self):
        # Python's JSON writer would round a float. Keep this one fixture decimal literal exact.
        decimal = "0.123456789012345678901234567891"
        def compact(value):
            return json.dumps(value, ensure_ascii=False, separators=(",", ":")).replace('"' + decimal + '"', decimal).encode()

        source = inputs("chat", False)
        source["messages"][0]["content"] = "文A" * 12800
        parameters = source["tools"][0]["function"]["parameters"]
        ratio = {"type": "number", "minimum": decimal, "description": "arbitrary long number"}
        source["tools"][0]["function"]["parameters"] = {**parameters, "properties": {**parameters["properties"], "x": ratio}}
        wait_for_model_key(self.gateway, self.convert_key, ["public"])
        with post(self.gateway, "/gateway/v1/chat/completions", compact(source), {"Authorization": "Bearer " + self.convert_key}) as response:
            self.assertEqual(200, response.status, response.read())
            rid = response.getheader("X-Request-Id")
        path, _, signed, _ = self.vendor.calls.get(timeout=1)
        self.assertTrue(signed)
        self.assertEqual("/model/" + quote(MODEL, safe="") + "/converse", path)
        wire = self.vendor.last_wire
        self.assertIn(decimal.encode(), wire)
        entry = self.event("inference", rid, "chat_requesting")
        source = json.loads(base64.b64decode(entry["body"]), parse_float=str)
        changes = base64.b64decode(self.event("inference", rid, "send_to_provider_delta")["body"])
        self.assertLess(len(changes), 2048)
        delta = json.loads(changes, parse_float=str)
        self.assertEqual(entry["attemptId"], delta["sourceAttemptId"])
        self.assertEqual(("openai-chat", "bedrock-converse", MODEL), (delta["inboundProtocol"], delta["outboundProtocol"], delta["outboundModel"]))
        self.assertEqual((len(wire), hashlib.sha256(wire).hexdigest()), (delta["bytes"], delta["sha256"]))
        restored = delta["template"]
        for ref in delta["refs"]:
            value, parent = source, restored
            for key in ref["from"]:
                value = value[key]
            for key in ref["to"][:-1]:
                parent = parent[key]
            parent[ref["to"][-1]] = value
        self.assertEqual(wire, compact(restored))

    def test_detached_reads_late_usage_once_and_measures_model_output(self):
        rid = "bedrock-detach"
        self.vendor.gate = gate = threading.Event()
        try:
            with self.send("chat", rid, True) as response:
                self.assertEqual(200, response.status)
                self.assertIn(b"data:", read_sse_frame(response))
            gate.set()
            row = self.event("trace", rid, "upstream_attempt_finished")
            self.assertEqual("attempt-" + rid, row["attemptId"])
            self.assertEqual(21, row["reconciliation"]["totalTokens"])
            self.assertGreaterEqual(row["ttftMs"] - row["upstreamHeadersMs"], 65)
            answer = json.loads(base64.b64decode(self.event("inference", rid, "sse_answer")["body"]))
            self.assertEqual("bedrock-converse", answer["protocol"])
            self.assertEqual("answer", "".join(p["value"] for p in answer["parts"] if p["type"] == "text"))
            self.assertIn("Paris", json.dumps(answer["parts"]))
            self.assertEqual(row["usage"], answer["usage"])
            self.assertTrue(answer["final"])
            self.assertFalse(answer["interrupted"])

            self.vendor.calls.get(timeout=1)
            self.assertTrue(self.vendor.calls.empty())
        finally:
            gate.set()
            self.vendor.gate = None

    def test_corrupt_exception_and_native_errors(self):
        try:
            for variant in ("crc", "prelude", "truncated", "exception", "429"):
                self.vendor.variant = variant
                with self.subTest(variant=variant), self.send("chat", "bad-" + variant, True) as response:
                    if variant == "429":
                        self.assertEqual(429, response.status)
                        self.assertEqual("4", response.getheader("Retry-After"))
                        self.assertEqual({"message": "provider rejected request"}, json.load(response))
                    else:
                        self.assertEqual(502, response.status, response.read())
                self.vendor.calls.get(timeout=1)
        finally:
            self.vendor.variant = ""


if __name__ == "__main__":
    unittest.main()
