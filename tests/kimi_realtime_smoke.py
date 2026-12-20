"""Exercise the two built-in Kimi models through real Gateway and Protocol using only loopback."""
import json
import queue
import secrets
import tempfile
import threading
import unittest
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
from pathlib import Path

from accounts_smoke import call
from chat_chain_smoke import DeepSeekHandler, HOST, jsonl_rows, post, service
from runtime_catalog_fixture import FIXTURE_CREDENTIALS


def native_usage(api):
    if api == "messages":
        return {"input_tokens": 15, "output_tokens": 12, "cache_read_input_tokens": 80, "cache_creation_input_tokens": 5,
                "cache_creation": {"ephemeral_5m_input_tokens": 0, "ephemeral_1h_input_tokens": 5}}
    prefix, output = ("prompt", "completion") if api == "chat/completions" else ("input", "output")
    return {prefix + "_tokens": 100, output + "_tokens": 12, "total_tokens": 112,
            prefix + "_tokens_details": {"cached_tokens": 80, "cache_write_tokens": 5}}


def native_reply(api, model):
    base = {"id": "kimi-local-reply", "model": model, "usage": native_usage(api)}
    if api == "chat/completions":
        message = {"role": "assistant", "reasoning_content": "fixture reasoning", "content": "ok"}
        return {**base, "object": "chat.completion", "choices": [{"index": 0, "message": message, "finish_reason": "stop"}]}
    if api == "responses":
        return {**base, "object": "response", "status": "completed", "output": []}
    return {**base, "type": "message", "role": "assistant", "content": [{"type": "text", "text": "ok"}], "stop_reason": "end_turn"}


def native_sse(api, reply):
    if api == "chat/completions":
        base = {"model": reply["model"], "id": reply["id"], "object": "chat.completion.chunk"}
        text = {**base, "choices": [{"index": 0, "delta": {"reasoning_content": "fixture reasoning"}}]}
        end = {**base, "choices": [], "usage": reply["usage"]}
        return "".join("data: " + json.dumps(part) + "\n\n" for part in (text, end)) + "data: [DONE]\n\n"
    if api == "responses":
        events = [("response.completed", {"response": reply})]
    else:
        events = [("message_start", {"message": reply}), ("message_delta", {"delta": {"stop_reason": "end_turn"},
                   "usage": {"output_tokens": 12}}), ("message_stop", {})]
    return "".join("event: " + name + "\ndata: " + json.dumps({"type": name, **fields}) + "\n\n" for name, fields in events)


class KimiHandler(DeepSeekHandler):
    def do_POST(self):
        paths = {"/v1/chat/completions": "chat/completions", "/v1/responses": "responses", "/anthropic/v1/messages": "messages"}
        api = paths[self.path]
        body = json.loads(self.read_body())
        self.server.calls.put((api, body, self.headers))
        reply = native_reply(api, body["model"])
        payload = (native_sse(api, reply) if body.get("stream") else json.dumps(reply)).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream" if body.get("stream") else "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)


def request_body(model, api, stream):
    base = {"model": model, "stream": stream}
    message = {"role": "user", "content": [{"type": "text", "text": "look"}]}
    cache = {"mode": "implicit", "ttl": "1h"}
    if api == "responses":
        return {**base, "input": "hello", "reasoning": {"effort": "low"}, "prompt_cache_options": cache}
    if api == "messages":
        return {**base, "messages": [message], "max_tokens": 80, "output_config": {"effort": "low"},
                "cache_control": {"type": "ephemeral", "ttl": "1h"}}
    message["content"].append({"type": "image_url", "image_url": {"url": "data:image/png;base64,AAAA"}})
    return {**base, "messages": [{"role": "assistant", "content": "earlier", "reasoning_content": "history"}, message],
            "reasoning_effort": "low", "prompt_cache_options": cache, "tools": [
                {"type": "function", "function": {"name": "lookup", "parameters": {"type": "object"}}}]}


class KimiRealtimeSmoke(unittest.TestCase):
    def exercise(self, gateway, server, key, stream):
        for model in ("kimi-k3.1-pro", "kimi-k3"):
            for api in ("chat/completions", "responses", "messages"):
                with self.subTest(model=model, api=api, stream=stream):
                    body = request_body(model, api, stream)
                    with post(gateway, "/gateway/v1/" + api, body, {"X-Noise": "caller"}) as reply:
                        raw = reply.read()
                        self.assertEqual(reply.status, 200, raw)
                        self.assertIn(model.encode(), raw)
                        self.assertEqual(reply.headers.get_content_type(), "text/event-stream" if stream else "application/json")
                        if api == "chat/completions":
                            self.assertIn(b"fixture reasoning", raw)
                    seen_api, seen_body, headers = server.calls.get(timeout=2)
                    self.assertEqual(seen_api, api)
                    self.assertEqual(headers.get("Authorization") == "Bearer " + key, True)
                    self.assertIsNone(headers.get("x-api-key"))
                    self.assertIsNone(headers.get("X-Noise"))
                    if stream and api == "chat/completions":
                        self.assertTrue(seen_body.pop("stream_options")["include_usage"])
                    # Stateless Responses forbids upstream conversation storage even when omitted by the caller.
                    self.assertEqual(seen_body, {**body, "store": False} if api == "responses" else body)

    def test_builtin_routes_json_sse_usage_and_public_validation(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            server = stack.enter_context(ThreadingHTTPServer((HOST, 0), KimiHandler))
            server.calls = queue.Queue()
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            stack.callback(server.shutdown)
            key = secrets.token_urlsafe(32)
            standalone = {"BAILIAN_ENABLED": "false", "ARK_ENABLED": "false"}
            env = {**standalone, "MOONSHOT_API_KEY": key, "KIMI_BASE_URL": f"http://{HOST}:{server.server_port}"}
            def start(module, label, config):
                folder = root / label
                folder.mkdir()
                return stack.enter_context(service(module, config, folder))
            embedded = start("gateway", "embedded", env)
            protocol = start("protocol", "protocol", env)
            remote = start("gateway", "remote", {**standalone, "GATEWAY_PROTOCOL_MODE": "remote",
                                                  "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"})
            call(embedded, "GET", "/gateway/v1/models", expect=401)
            names = [m["id"] for m in call(embedded, "GET", "/gateway/v1/models", FIXTURE_CREDENTIALS[embedded])["data"]]
            self.assertEqual(set(names), {"kimi-k3","kimi-k3.1-pro","deepseek-flash","deepseek-v4-pro"})
            self.exercise(embedded, server, key, False)
            self.exercise(remote, server, key, True)
            invalid = request_body("kimi-k3", "chat/completions", False)
            for extra in ({"thinking": {"type": "disabled"}}, {"reasoning_effort": "medium"}):
                with post(embedded, "/gateway/v1/chat/completions", {**invalid, **extra}) as reply:
                    self.assertEqual(reply.status, 400, reply.read())
            self.assertTrue(server.calls.empty())
            for label in ("embedded","protocol"):
                events = [r for r in jsonl_rows(root / label / "logs", "billing") if r.get("event") == "attempt_finished" and r.get("usageFinal")]
                self.assertEqual(len(events), 6)
                for row in events:
                    counts = row["reconciliation"]
                    self.assertEqual([counts[k] for k in ("status","cacheHitTokens","cacheMissTokens","cacheWriteTokens","cacheWrite1hTokens","outputTokens")],
                                     ["consistent",80,20,5,5,12])


if __name__ == "__main__":
    unittest.main()
