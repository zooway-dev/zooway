"""Exercise errors-only evidence and cancellation through real Gateway and Protocol against a loopback provider."""
import base64
import http.client
import json
import os
import socket
import uuid
import unittest
from contextlib import ExitStack, closing

from chat_chain_smoke import HOST, PUBLIC_MODEL, ROOT, VENDOR_MODEL, ERROR_MESSAGE, StreamGate
from chat_chain_smoke import fake_deepseek, jsonl_rows, post, service, sse_data
from local_mode_smoke import wait_for
from accounts_smoke import wait_for_model_key
from runtime_catalog_fixture import fixture_headers


class ChatErrorCapture(unittest.TestCase):
    def test_headers_rejection_bad_frame_and_client_cancel(self):
        root = ROOT / "logs" / "chat-error-capture" / uuid.uuid4().hex
        root.mkdir(parents=True)
        print("Error-capture evidence:", root, flush=True)
        for deployment in os.getenv("CHAT_ERROR_DEPLOYMENTS", "embedded,remote").split(","):
            with self.subTest(deployment=deployment), ExitStack() as stack:
                folder = root / deployment
                folder.mkdir()
                provider = stack.enter_context(fake_deepseek())
                args = dict(CONTROL_INFERENCE_CAPTURE="errors-only", CONTROL_BILLING_MODE="off",
                            CONTROL_TRACE_CAPTURE="full", ZOOWAY_LOG_DIR=str(folder / "jsonl"),
                            GATEWAY_CHAT_MODEL=PUBLIC_MODEL, GATEWAY_ACCOUNTS_REFRESH_INTERVAL="1s",
                            DEEPSEEK_MODEL=VENDOR_MODEL, DEEPSEEK_API_KEY="mock-only",
                            DEEPSEEK_BASE_URL=f"http://{HOST}:{provider.server_port}", GATEWAY_REQUEST_TIMEOUT="6s")
                if deployment == "remote":
                    private = stack.enter_context(service("protocol", args, folder))
                    args["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{private}"
                gateway = stack.enter_context(service("gateway", dict(args, GATEWAY_PROTOCOL_MODE=deployment), folder))
                wait_for_model_key(gateway, fixture_headers(gateway)["Authorization"].removeprefix("Bearer "), [PUBLIC_MODEL])
                self.check(gateway, provider, folder / "jsonl")

    def check(self, gateway, provider, folder):
        fixture = [{"role": "user", "content": "private-normal-prompt-" + "客" * 2048}]
        def chat(messages=fixture, **fields):
            return post(gateway, "/gateway/v1/chat/completions", dict(model=PUBLIC_MODEL, messages=messages, **fields))
        def records(request):
            return [r for r in jsonl_rows(folder, "inference") if r.get("requestId") == request]
        def terminal(request):
            return wait_for(lambda: jsonl_rows(folder, "trace"),
                            lambda rows: any(r.get("requestId") == request and r.get("event") == "upstream_attempt_finished" for r in rows),
                            "Protocol terminal metadata")
        def observed(request, kind):
            return wait_for(lambda: records(request), lambda rows: any(r["event"] == kind for r in rows), kind)
        provider.stream.allow_usage.set()
        normal = []
        for stream in (False, True):
            with chat(stream=stream) as reply:
                self.assertEqual(200, reply.status)
                self.assertIsNone(reply.headers.get("X-Gateway-Provider-Accepted"))
                normal.append(reply.headers["X-Request-Id"])
                self.assertTrue(reply.read())

        with post(gateway, "/gateway/v1/chat/completions", {"messages": fixture}, {"Authorization": "Bearer invalid"}) as reply:
            self.assertEqual(401, reply.status)
            unauthorized = reply.headers["X-Request-Id"]
            reply.read()
        observed(unauthorized, "chat_requesting")
        self.assertEqual({"chat_requesting", "gateway_error_response"}, {r["event"] for r in records(unauthorized)})

        with closing(http.client.HTTPConnection(HOST, gateway, timeout=5)) as connection:
            path = "/gateway/v1/chat/completions"
            connection.request("POST", path, b"", {"Content-Type": "application/json", "Content-Length": "10000000",
                                                   **fixture_headers(gateway)})
            with connection.getresponse() as reply:
                self.assertEqual(413, reply.status)
                oversized = reply.headers["X-Request-Id"]
                reply.read()
        observed(oversized, "gateway_error_response")
        self.assertEqual({"gateway_error_response"}, {r["event"] for r in records(oversized)})

        with chat(fixture_drop_connection=True) as reply:
            self.assertEqual(502, reply.status)
            disconnected = reply.headers["X-Request-Id"]
            reply.read()
        observed(disconnected, "send_to_provider")
        observed(disconnected, "chat_requesting")

        good = b'data: {"model":"vendor","choices":[{"delta":{"content":"good-before-bad"}}]}\n\n'
        bad = b"data: {bad-frame\n\n"
        provider.native_stream = good, [bad]
        with chat(stream=True) as reply:
            broken = reply.headers["X-Request-Id"]
            try:
                reply.read()
            except (http.client.IncompleteRead, ConnectionError):
                pass
        observed(broken, "protocol_error_response")
        pieces = records(broken)
        self.assertEqual([bad], [base64.b64decode(r["body"]) for r in pieces if r["event"] == "sse_chunk"])
        self.assertFalse({"chat_requesting", "send_to_provider", "sse_answer"} & {r["event"] for r in pieces}, pieces)

        provider.native_stream = None
        provider.stream = StreamGate()
        try:
            with chat(stream=True) as reply:
                cancelled = reply.headers["X-Request-Id"]
                self.assertIn("first token", next(sse_data(reply)))
            self.assertTrue(provider.stream.peer_closed.wait(3), "off must close the same provider socket before its final usage")
            normal.append(cancelled)
        finally:
            provider.stream.allow_usage.set()
        for request in normal:
            terminal(request)
            with self.subTest(request=request):
                self.assertEqual([], records(request))

        # A provider can acknowledge a stream, then spend the entire remaining deadline thinking.
        # No prompt should be printed merely because the client never saw the first model token.
        provider.stream = StreamGate()
        provider.stream.allow_first.clear()
        try:
            with chat(stream=True) as reply:
                timed_out = reply.headers["X-Request-Id"]
                try:
                    reply.read()
                except (http.client.IncompleteRead, ConnectionError, socket.timeout):
                    pass
            terminal(timed_out)
            self.assertFalse({"chat_requesting", "send_to_provider", "send_to_provider_delta"} &
                             {r["event"] for r in records(timed_out)}, records(timed_out))
        finally:
            provider.stream.allow_first.set()
            provider.stream.allow_usage.set()

        # A 429 cools this fixture's sole endpoint immediately. Check it after all the accepted calls.
        with chat(ERROR_MESSAGE) as reply:
            self.assertEqual(429, reply.status)
            rejected = reply.headers["X-Request-Id"]
            error = json.load(reply)
        for kind in ("send_to_provider", "chat_requesting", "received_no_stream_info"):
            observed(rejected, kind)
        def captured(kind):
            return json.loads(b"".join(base64.b64decode(r["body"]) for r in sorted(
                (r for r in records(rejected) if r["event"] == kind), key=lambda r: r["piece"])))
        self.assertEqual(ERROR_MESSAGE, captured("chat_requesting")["messages"])
        self.assertEqual(VENDOR_MODEL, captured("send_to_provider")["model"])
        self.assertEqual(error, captured("received_no_stream_info"))


if __name__ == "__main__":
    unittest.main()
