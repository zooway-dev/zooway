"""Exercise public Gemini and Claude routes against loopback OAuth and Vertex servers."""
import json
import os
import time
import unittest
import uuid
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Event, Thread
from unittest.mock import patch
from urllib.parse import parse_qs

from chat_chain_smoke import HOST, ROOT, post, service
from runtime_catalog_fixture import request_body, runtime_snapshot


class Vertex(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        body = request_body(self)
        content = "application/json"
        if self.path == "/token":
            self.server.refreshes.append(parse_qs(body.decode()))
            result = {"access_token": "mock-oauth-bearer", "expires_in": 3600, "token_type": "Bearer"}
        else:
            self.server.calls.append((self.path, json.loads(body), {k.lower(): v for k, v in self.headers.items()}))
            if "/publishers/anthropic/" in self.path:
                return self.claude(json.loads(body))
            result = {"responseId": "vertex-response", "modelVersion": "wire-native", "candidates": [
                {"content": {"role": "model", "parts": [{"text": "hi"}]}, "finishReason": "STOP"}],
                "usageMetadata": {"promptTokenCount": 5, "cachedContentTokenCount": 3, "candidatesTokenCount": 1, "totalTokenCount": 6}}
            if self.path.endswith(":countTokens"):
                result = {"totalTokens": 5}
            elif self.path.endswith("?alt=sse"):
                content = "text/event-stream"
        raw = json.dumps(result).encode()
        if content == "text/event-stream":
            raw = b"data: " + raw + b"\n\n"
        self.send_response(200)
        self.send_header("Content-Type", content)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def claude(self, body):
        tag = body["messages"][0]["content"]
        usage = {"input_tokens": 3, "cache_creation_input_tokens": 5, "cache_read_input_tokens": 11, "output_tokens": 0}
        message = {"id":"vertex-message","model":"claude-wire","type":"message","role":"assistant","content":[],"usage":usage}
        status = int(tag) if tag in ("400","503") else 200
        self.send_response(status)
        if status != 200:
            self.send_header("Content-Type","application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"error":{"code":status,"message":"vendor refusal"}}).encode())
            return
        if not body.get("stream"):
            self.send_header("Content-Type","application/json")
            self.end_headers()
            self.wfile.write(json.dumps({**message,"usage":{**usage,"output_tokens":7}}).encode())
            return
        self.send_header("Content-Type","text/event-stream")
        self.end_headers()
        def send(kind, **fields):
            data = json.dumps({"type":kind, **fields})
            self.wfile.write(f"event: {kind}\ndata: {data}\n\n".encode())
            self.wfile.flush()
        send("message_start",message=message)
        if self.server.tail.wait(12):
            send("message_delta",delta={"stop_reason":"end_turn"},usage={"output_tokens":7})
            send("message_stop")


class VertexAdcSmoke(unittest.TestCase):
    def public_call(self, gateway, suffix, request, server):
        deadline = time.monotonic() + 6
        while True:
            with post(gateway, "/gateway/v1beta/models/public:" + suffix, request) as response:
                result = response.read()
                if response.status == 503 and not server.calls and time.monotonic() < deadline:
                    time.sleep(.1)
                    continue
                self.assertEqual(200, response.status, result)
                return result

    def test_project_routes_reuse_oauth_for_json_sse_and_count(self):
        with ExitStack() as stack:
            root = Path(os.environ.get("VERTEX_ADC_TEST_LOGS") or ROOT / "logs" / "vertex-adc" / uuid.uuid4().hex[:12])
            root.mkdir(parents=True, exist_ok=True)
            print("Vertex artifacts:", root, flush=True)
            server = stack.enter_context(ThreadingHTTPServer((HOST, 0), Vertex))
            server.calls, server.refreshes, server.tail = [], [], Event()
            def save_supplier_calls():
                calls = [{"path": path, "body": body} for path, body, _ in server.calls]
                (root / "supplier-calls.json").write_text(json.dumps(calls, indent=2), encoding="utf-8")
            stack.callback(save_supplier_calls)
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            stack.callback(worker.join)
            stack.callback(server.shutdown)
            origin = f"http://{HOST}:{server.server_port}"
            adc = root / "synthetic-adc.json"
            adc.write_text(json.dumps({"type": "authorized_user", "client_id": "mock-client", "client_secret": "mock-secret",
                "refresh_token": "mock-refresh", "token_uri": origin + "/token", "quota_project_id": "quota-project"}), encoding="utf-8")

            def snapshot(env, settings):
                data = runtime_snapshot(env, settings)
                data["providers"] = [{"id": "google-vertex", "baseUrl": None, "apiKeyEnv": None}]
                data["endpoints"] = [{"id": "vertex", "providerId": "google-vertex", "modelId": "native", "upstreamModel": "wire-native",
                    "protocols": ["google-gemini"], "approvedProtocols": ["google-gemini"], "taskProtocols": [], "enabled": True,
                    "maxOutputTokens": 5120, "requestProfiles": {}, "validationStatus": "passed"}]
                data["publications"] = [{"modelId": "native", "publicModel": "public", "endpointIds": ["vertex"], "requestProfiles": {}}]
                if not env.get("VERTEX_API_KEY"):
                    data["endpoints"].append({**data["endpoints"][0], "id":"claude-vertex","upstreamModel":"claude-wire",
                        "protocols":["anthropic-messages"],"approvedProtocols":["anthropic-messages"]})
                    data["publications"].append({"modelId":"native","publicModel":"claude-public","endpointIds":["claude-vertex"],"requestProfiles":{}})
                if env.get("VERTEX_API_KEY"):
                    data["endpoints"].append({**data["endpoints"][0], "id": "express", "upstreamModel": "wire-express"})
                return data
            stack.enter_context(patch("runtime_catalog_fixture.runtime_snapshot", snapshot))
            protocol_dir, gateway_dir = root / "protocol", root / "gateway"
            protocol_dir.mkdir()
            gateway_dir.mkdir()
            protocol = stack.enter_context(service("protocol", {"VERTEX_AUTH": "google-adc", "GOOGLE_CLOUD_PROJECT": "test-project",
                "GOOGLE_CLOUD_LOCATION": "us-west1", "VERTEX_BASE_URL": origin + "/v1/publishers/google",
                "GOOGLE_APPLICATION_CREDENTIALS": str(adc), "ZOOWAY_LOG_DIR": str(protocol_dir / "jsonl")}, protocol_dir))
            gateway = stack.enter_context(service("gateway", {"GATEWAY_PROTOCOL_MODE": "remote",
                "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"}, gateway_dir))
            body = {"contents": [{"role": "user", "parts": [{"text": "hello"}]}]}
            for action in ("countTokens", "generateContent", "streamGenerateContent"):
                request = {"generateContentRequest": {"model": "models/public", **body}} if action == "countTokens" else body
                suffix = action + ("?alt=sse" if action == "streamGenerateContent" else "")
                result = self.public_call(gateway, suffix, request, server)
                if action == "countTokens":
                    self.assertEqual(5, json.loads(result)["totalTokens"])
                elif action == "generateContent":
                    self.assertEqual("public", json.loads(result)["modelVersion"])
                else:
                    self.assertIn(b'"modelVersion":"public"', result)
                path, wire, headers = server.calls[-1]
                self.assertEqual("/v1/projects/test-project/locations/us-west1/publishers/google/models/wire-native:" + suffix, path)
                self.assertEqual(body, wire)
                self.assertEqual("Bearer mock-oauth-bearer", headers["authorization"])
                self.assertEqual("quota-project", headers["x-goog-user-project"])
                self.assertNotIn("x-goog-api-key", headers)
                self.assertNotIn("x-request-id", headers)
            self.assertEqual(3, len(server.calls))
            self.assertEqual([{"grant_type": ["refresh_token"], "refresh_token": ["mock-refresh"], "client_id": ["mock-client"],
                "client_secret": ["mock-secret"]}], server.refreshes)
            self.check_mixed_auth(root, stack, origin, adc, server, body)
            self.check_claude(gateway,protocol_dir,server)
            for log in (*root.rglob("*.log"), *root.rglob("*.jsonl")):
                recorded = log.read_text(encoding="utf-8", errors="replace")
                for credential in ("mock-oauth-bearer", "mock-refresh", "mock-secret", "mock-express-key"):
                    self.assertNotIn(credential, recorded, log.name)

    def check_claude(self,gateway,directory,server):
        before = len(server.calls)
        for tag,stream,status in [("hello",False,200),("400",False,400),("503",False,503),("stream",True,200)]:
            request = {"model":"claude-public","messages":[{"role":"user","content":tag}],"max_tokens":16,"stream":stream}
            with post(gateway,"/gateway/v1/messages",request) as response:
                self.assertEqual(status,response.status)
                rid = response.getheader("X-Request-Id")
                if stream:
                    self.assertIn(b"message_start",response.readline())
                elif status == 200:
                    self.assertEqual("claude-public",json.load(response)["model"])
                else:
                    self.assertEqual(status,json.load(response)["error"]["code"])
            path,wire,headers = server.calls[-1]
            self.assertEqual("/v1/projects/test-project/locations/us-west1/publishers/anthropic/models/claude-wire:" +
                             ("streamRawPredict" if stream else "rawPredict"),path)
            self.assertEqual("vertex-2023-10-16",wire["anthropic_version"])
            self.assertNotIn("model",wire)
            self.assertEqual("Bearer mock-oauth-bearer",headers["authorization"])
            self.assertNotIn("anthropic-version",headers)
        server.tail.set()
        until = time.monotonic()+12
        while time.monotonic()<until:
            rows = [json.loads(line) for f in directory.rglob("billing*.jsonl") for line in f.read_text(encoding="utf-8").splitlines() if line.endswith("}")]
            found = [r for r in rows if r.get("requestId")==rid and r.get("event")=="attempt_finished"]
            if found:
                counts=found[0]["reconciliation"]
                self.assertEqual([11,8,5,7],[counts[k] for k in ("cacheHitTokens","cacheMissTokens","cacheWriteTokens","outputTokens")])
                self.assertTrue(found[0]["usageFinal"])
                break
            time.sleep(.08)
        else:
            self.fail("Missing final Vertex Claude usage after disconnect")
        self.assertEqual(4,len(server.calls)-before)

    def check_mixed_auth(self, root, stack, origin, adc, server, body):
        directory = root / "mixed"
        directory.mkdir()
        settings = {"protocol": {"providers": [{"id": "google-vertex", "base-url": origin + "/v1/publishers/google",
            "api-key-env": "VERTEX_API_KEY", "protocols": [{"id": "google-gemini", "auth": "google-adc"}],
            "endpoints": [{"id": "express", "model": "wire-express", "auth": "google-key"}]}]}}
        port = stack.enter_context(service("protocol", {"SPRING_APPLICATION_JSON": json.dumps(settings), "VERTEX_API_KEY": "mock-express-key",
            "GOOGLE_APPLICATION_CREDENTIALS": str(adc), "GOOGLE_CLOUD_PROJECT": "test-project"}, directory))
        for endpoint in ("express", "vertex"):
            headers = {"X-Request-Id": "mixed-" + endpoint, "X-Attempt-Id": "call-" + endpoint, "X-Gateway-Public-Model": "public",
                "X-Gateway-Gemini-Action": "generateContent", "X-Gateway-Endpoint-Id": endpoint,
                "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}
            with post(port, "/internal/gemini", body, headers) as response:
                self.assertEqual(200, response.status, response.read())
            path, _, received = server.calls[-1]
            if endpoint == "express":
                self.assertEqual("/v1/publishers/google/models/wire-express:generateContent", path)
                self.assertEqual("mock-express-key", received["x-goog-api-key"])
                self.assertNotIn("authorization", received)
                self.assertNotIn("x-goog-user-project", received)
            else:
                self.assertEqual("/v1/projects/test-project/locations/global/publishers/google/models/wire-native:generateContent", path)
                self.assertEqual("Bearer mock-oauth-bearer", received["authorization"])
                self.assertNotIn("x-goog-api-key", received)
        self.assertEqual(5, len(server.calls))
        self.assertEqual(2, len(server.refreshes))


if __name__ == "__main__":
    unittest.main()
