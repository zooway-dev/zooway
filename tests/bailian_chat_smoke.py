"""Exercise every Beijing chat route through real Gateway/Protocol JARs and an isolated HTTP provider."""
import json
import os
import tempfile
import threading
import unittest
from contextlib import ExitStack, contextmanager
from datetime import date
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import chat_chain_smoke as chain
from chat_chain_smoke import HOST, DeepSeekHandler, jsonl_rows, post, service, sse_data, sse_frame
from local_mode_smoke import wait_for
from runtime_catalog_fixture import FIXTURE_CREDENTIALS, factory_endpoints

APIS = ("openai-chat", "openai-responses", "anthropic-messages")
START = date(2026, 7, 1)
AS_OF = date(2026, 11, 24)


def manifest():
    catalog = {}
    for model, endpoint in factory_endpoints("bailian-beijing"):
        supported = tuple(api for api in APIS if api in endpoint["protocols"])
        if not supported:
            continue
        # Cross-cloud models can have several Beijing releases under distinct public names.
        name = endpoint.get("upstreamModel", model["id"])
        released = endpoint.get("release", model["release"])
        assert name not in catalog and endpoint["profile"] == "standard", name
        if name != model["id"]:
            aliases = [a for a in model["aliases"] if a["name"] == name]
            assert len(aliases) == 1 and aliases[0]["endpoint"] == endpoint["id"], name
            assert aliases[0]["contract"] == endpoint["contract"] == "bailian", name
        assert START <= date.fromisoformat(released) <= AS_OF and APIS[0] in supported, name
        catalog[name] = released, supported
    return catalog

PATHS = dict(zip(APIS, ("/v1/chat/completions", "/v1/responses", "/v1/messages")))
UPSTREAM = {api: ("/apps/anthropic" if api == "anthropic-messages" else "/compatible-mode") + path
            for api, path in PATHS.items()}
USAGE = {
    "openai-chat": {"prompt_tokens":100, "completion_tokens":11, "total_tokens":111,
                    "prompt_tokens_details":{"cached_tokens":40, "cache_write_tokens":15, "cache_creation_input_tokens":15,
                                              "cache_creation":{"ephemeral_5m_input_tokens":5, "ephemeral_1h_input_tokens":10}}},
    "openai-responses": {"input_tokens":100, "output_tokens":11, "total_tokens":111,
                          "input_tokens_details":{"cached_tokens":40, "cache_write_tokens":15,
                                                  "cache_write_tokens_details":{"ttl_5m_tokens":5, "ttl_1h_tokens":10}}},
    "anthropic-messages": {"input_tokens":45, "output_tokens":11, "cache_read_input_tokens":40, "cache_creation_input_tokens":15,
                           "cache_creation":{"ephemeral_5m_input_tokens":5, "ephemeral_1h_input_tokens":10}},
}


class Provider(DeepSeekHandler):
    def do_POST(self):
        obj = json.loads(self.read_body())
        self.server.calls.append((self.path, obj, self.headers))
        api = next((api for api, path in UPSTREAM.items() if path == self.path), None)
        if api is None:
            self.send_error(404)
            return
        ref = "beijing-" + str(len(self.server.calls))
        answer = {"id":ref, "model":obj["model"], "usage":USAGE[api]}
        if api == "openai-chat":
            answer.update(object="chat.completion", choices=[{"index":0, "message":{"role":"assistant", "content":"ok"}}])
        elif api == "openai-responses":
            answer.update(object="response", status="completed", output=[])
        else:
            answer.update(type="message", role="assistant", content=[{"type":"text","text":"ok"}], stop_reason="end_turn")

        if not obj.get("stream"):
            content_type, payload = "application/json", json.dumps(answer).encode()
        elif api == "openai-chat":
            chunk = {"id":ref, "model":obj["model"], "object":"chat.completion.chunk", "choices":[{"delta":{"content":"ok"}}]}
            def data(item):
                return b"data: " + json.dumps(item).encode() + b"\n\n"
            content_type = "text/event-stream"
            payload = data(chunk) + data({**chunk,"choices":[], "usage":USAGE[api]}) + b"data: [DONE]\n\n"
        elif api == "openai-responses":
            content_type = "text/event-stream"
            payload = sse_frame("response.created", response={"id":ref, "object":"response","model":obj["model"]})
            payload += sse_frame("response.completed", response=answer)
        else:
            content_type = "text/event-stream"
            payload = sse_frame("message_start", message={**answer, "usage":{**USAGE[api], "output_tokens":0}})
            payload += sse_frame("message_delta", delta={"stop_reason":"end_turn"}, usage={"output_tokens":11})
            payload += sse_frame("message_stop")
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("x-request-id", ref + "-http")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)


@contextmanager
def running(mode):
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        if jar_root := os.environ.get("BAILIAN_TEST_JAR_ROOT"):
            stack.enter_context(patch.object(chain, "ROOT", Path(jar_root).resolve()))
        upstream = stack.enter_context(ThreadingHTTPServer((HOST, 0), Provider))
        upstream.calls = []
        thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(upstream.shutdown)
        config = {"BAILIAN_ENABLED":"true", "DASHSCOPE_API_KEY":"fixture-beijing",
                  "BAILIAN_BASE_URL":f"http://{HOST}:{upstream.server_port}", "GATEWAY_PROTOCOL_MODE":mode,
                  "ZOOWAY_LOG_DIR":str(directory / "logs"), "ZOOWAY_INSTANCE_ID":"matrix"}
        if mode == "remote":
            protocol = stack.enter_context(service("protocol", config, directory))
            config["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{protocol}"
        gateway = stack.enter_context(service("gateway", config, directory))
        yield gateway, upstream.calls, directory / "logs"


class BailianChatSmoke(unittest.TestCase):
    def call(self, gateway, calls, model, api, *, stream=False, expected_status=200, mirror_key=False):
        public = "bailian/" + model if model in ("kimi-k3", "kimi-k3.1-pro") else model
        body = {"model":public}
        if api == "openai-responses":
            body.update(input="hello", store=False)
        else:
            body["messages"] = [{"role":"user", "content":"hello"}]
        if api == "anthropic-messages":
            body["max_tokens"] = 17
        if stream:
            body["stream"] = True
            if api == "openai-chat":
                body["stream_options"] = {"include_usage":False}
        before = len(calls)
        headers = {"Cookie":"private=client", "X-Request-Id":"spoof",
                   "anthropic-version":"2023-06-01", "anthropic-beta":"fixture-beta"}
        if mirror_key:
            key = FIXTURE_CREDENTIALS[gateway]
            headers.update({"Authorization": "Bearer " + key, "X-Api-Key": key})
        elif api == "anthropic-messages":
            headers["X-Api-Key"] = FIXTURE_CREDENTIALS[gateway]
        with post(gateway, "/gateway" + PATHS[api], body, headers) as response:
            self.assertEqual(response.status, expected_status, (model, api, response.reason))
            if expected_status != 200:
                response.read()
                self.assertEqual(len(calls), before)
                return None
            request_id = response.getheader("X-Request-Id")
            self.assertTrue(request_id and request_id != "spoof")
            ref = "beijing-" + str(before + 1)
            if stream:
                self.assertEqual(response.getheader("Content-Type").split(";")[0], "text/event-stream")
                data = list(sse_data(response))
                if api == "openai-chat":
                    self.assertEqual(data.pop(), "[DONE]")
                frames = [json.loads(event) for event in data]
                if api == "openai-responses":
                    self.assertEqual(frames[-1]["type"], "response.completed")
                    answer = frames[-1]["response"]
                elif api == "anthropic-messages":
                    self.assertEqual(frames[-1]["type"], "message_stop")
                    self.assertEqual(frames[-2]["usage"]["output_tokens"], 11)
                    answer = frames[0]["message"]
                else:
                    answer = frames[-1]
            else:
                answer = json.load(response)
                self.assertEqual(answer["usage"], USAGE[api])
            self.assertEqual((answer["id"], answer["model"]), (ref, public))
        self.assertEqual(len(calls), before + 1)
        actual_path, wire, upstream_headers = calls[-1]
        expected_wire = {**body, "model":model}
        if stream and api == "openai-chat":
            expected_wire["stream_options"] = {"include_usage":True}
        self.assertEqual((actual_path, wire), (UPSTREAM[api], expected_wire))
        for name in ("Cookie", "X-Request-Id", "X-Attempt-Id", "X-Request-Deadline-Ms"):
            self.assertIsNone(upstream_headers.get(name))
        if api == "anthropic-messages":
            self.assertEqual(upstream_headers.get("x-api-key"), "fixture-beijing")
            self.assertIsNone(upstream_headers.get("Authorization"))
            self.assertEqual(upstream_headers.get("anthropic-beta"), "fixture-beta")
        else:
            self.assertEqual(upstream_headers.get_all("Authorization"), ["Bearer fixture-beijing"])
            self.assertIsNone(upstream_headers.get("x-api-key"))
            self.assertIsNone(upstream_headers.get("anthropic-beta"))
        return request_id, (public, model, api, ref, stream)

    def check_usage(self, directory, expected):
        def finished():
            return [e for e in jsonl_rows(directory, "billing") if e["event"] == "attempt_finished"]
        events = wait_for(finished, lambda result: len(result) >= len(expected), "Beijing final usage")
        self.assertCountEqual([e["requestId"] for e in events], expected.keys())
        for row in events:
            public, model, api, ref, stream = expected[row["requestId"]]
            self.assertEqual((row["providerId"], row["publicModel"], row["outboundModel"], row["reportedModel"]),
                             ("bailian-beijing", public, model, model))
            self.assertEqual((row["providerResponseId"], row["reason"], row["usageFinal"]), (ref, "done" if stream else "complete", True))
            self.assertEqual((row["api"], row["streaming"]), (PATHS[api].removeprefix("/v1/"), stream))
            self.assertEqual(row["endpointId"], "bl-" + model.lower().replace("/", "-"))
            counts = row["reconciliation"]
            self.assertEqual(counts["status"], "consistent")
            keys = ("inputTokens", "cacheHitTokens", "cacheMissTokens", "cacheWriteTokens", "cacheWrite1hTokens", "outputTokens", "totalTokens")
            self.assertEqual([counts[key] for key in keys], [100, 40, 60, 15, 10, 11, 111], (model, api))

    def check_mirrored_key(self, gateway, calls, expected):
        # WorkBuddy 5.13.2 sends both headers during a conversation, unlike its connection test.
        for api in APIS:
            request_id, record = self.call(gateway, calls, "qwen3.8-flash", api, stream=True, mirror_key=True)
            expected[request_id] = record

    def test_remote_complete_matrix(self):
        with running("remote") as (gateway, calls, directory):
            expected = {}
            for model, (_, enabled) in manifest().items():
                for api in APIS:
                    with self.subTest(model=model, api=api):
                        result = self.call(gateway, calls, model, api, expected_status=200 if api in enabled else 404)
                        if result:
                            expected[result[0]] = result[1]
            # The preview model is absent from the team's published catalog.
            self.call(gateway, calls, "qwen4-max-preview", "openai-chat", expected_status=403)
            sent = len(calls)
            for reference in ({"previous_response_id":"not-owned"}, {"tools":[{"type":"file_search","vector_store_ids":["private"]}]}):
                with post(gateway, "/gateway" + PATHS["openai-responses"], {"model":"qwen4-max", "input":"hi", **reference}) as rejected:
                    self.assertEqual(rejected.status, 400)
                    rejected.read()
            self.assertEqual(len(calls), sent)
            self.check_mirrored_key(gateway, calls, expected)
            self.check_usage(directory, expected)

    def test_embedded_json_and_sse(self):
        with running("embedded") as (gateway, calls, directory):
            expected = {}
            for api, model in zip(APIS, ("ZHIPU/GLM-5.3", "qwen3.8-omni-flash", "kimi-k3")):
                for stream in (False, True):
                    with self.subTest(api=api, stream=stream):
                        request_id, record = self.call(gateway, calls, model, api, stream=stream)
                        expected[request_id] = record
            self.check_mirrored_key(gateway, calls, expected)
            self.check_usage(directory, expected)


if __name__ == "__main__":
    unittest.main()
