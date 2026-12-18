"""All 12 directed conversation conversions over real HTTP, with a local catalog and provider."""
import base64
import hashlib
import json
from http.client import IncompleteRead
import threading
import time
import unittest
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from itertools import permutations
from pathlib import Path
from queue import Queue
from unittest.mock import patch

from chat_chain_smoke import HOST, jsonl_rows, post, read_sse_frame, service, service_directory, sse_data
from runtime_catalog_fixture import request_body, runtime_snapshot
from local_mode_smoke import wait_for


PROFILES = {"chat": "openai-chat", "messages": "anthropic-messages", "responses": "openai-responses", "gemini": "google-gemini"}
INTERNAL = {"chat": "chat/completions", "messages": "messages", "responses": "responses", "gemini": "gemini"}
PROMPT_VERSION = "c34af544-acc8-468e-a6ab-70f42f668d5b"
SCHEMA = {"type": "object", "properties": {"city": {"type": "string"}}}
ARGS = {"city": "Tokyo"}
TOOLS = {"name": "weather", "description": "local fixture"}
COUNTS = {"chat": {"prompt_tokens": 9, "completion_tokens": 2, "total_tokens": 11, "prompt_tokens_details": {"cached_tokens": 3}},
          "messages": {"input_tokens": 6, "output_tokens": 2, "cache_read_input_tokens": 3, "cache_creation_input_tokens": 0},
          "responses": {"input_tokens": 9, "output_tokens": 2, "total_tokens": 11, "input_tokens_details": {"cached_tokens": 3}},
          "gemini": {"promptTokenCount": 9, "candidatesTokenCount": 2, "totalTokenCount": 11, "cachedContentTokenCount": 3}}


def inputs(api, stream):
    function = {"name": "weather", "arguments": json.dumps(ARGS)}
    if api == "gemini":
        return {"contents": [{"role": "user", "parts": [{"text": "weather?"}]}, {"role": "model", "parts": [
            {"functionCall": {"name": "weather", "id": "call_old", "args": ARGS}}]}, {"role": "user", "parts": [
            {"functionResponse": {"name": "weather", "id": "call_old", "response": {"output": "sunny"}}}]}],
                "tools": [{"functionDeclarations": [{**TOOLS, "parametersJsonSchema": SCHEMA}]}],
                "generationConfig": {"maxOutputTokens": 11}}
    req = {"model": "public", "stream": stream}
    if api == "responses":
        return {**req, "input": [{"role": "user", "content": "weather?"}, {"type": "function_call", "call_id": "call_old", **function},
                                 {"type": "function_call_output", "call_id": "call_old", "output": "sunny"}],
                "tools": [{"type": "function", **TOOLS, "parameters": SCHEMA}], "max_output_tokens": 11}
    if api == "messages":
        return {**req, "messages": [{"role": "user", "content": "weather?"}, {"role": "assistant", "content": [
            {"id": "call_old", "type": "tool_use", "name": "weather", "input": ARGS}]}, {"role": "user", "content": [
            {"type": "tool_result", "tool_use_id": "call_old", "content": "sunny"}]}],
                "tools": [{**TOOLS, "input_schema": SCHEMA}], "max_tokens": 11}
    return {**req, "messages": [{"role": "user", "content": "weather?"}, {"role": "assistant", "content": None,
            "tool_calls": [{"type": "function", "id": "call_old", "function": function}]},
            {"role": "tool", "tool_call_id": "call_old", "content": "sunny"}],
            "tools": [{"type": "function", "function": {**TOOLS, "parameters": SCHEMA}}], "max_tokens": 11}


def reply(api):
    fn = {"name": "weather", "arguments": json.dumps(ARGS)}
    usage = COUNTS[api]
    if api == "gemini":
        return {"responseId": "gem-1", "modelVersion": "native", "candidates": [{"finishReason": "STOP", "content": {"parts": [
            {"text": "sun"}, {"functionCall": {"name": "weather", "id": "call_new", "args": ARGS}}]}}], "usageMetadata": usage}
    if api == "messages":
        return {"id": "msg-1", "type": "message", "model": "native", "content": [{"type": "text", "text": "sun"},
                {"type": "tool_use", "id": "call_new", "name": "weather", "input": ARGS}], "stop_reason": "tool_use", "usage": usage}
    if api == "responses":
        return {"id": "resp-1", "object": "response", "model": "native", "status": "completed", "output": [
            {"type": "message", "content": [{"type": "output_text", "text": "sun"}]},
            {"type": "function_call", "call_id": "call_new", **fn}], "usage": usage}
    return {"id": "chat-1", "model": "native", "choices": [{"message": {"role": "assistant", "content": "sun", "tool_calls": [
        {"type": "function", "id": "call_new", "function": fn}]}, "finish_reason": "tool_calls"}], "usage": usage}


def events(api):
    full = reply(api)
    if api == "chat":
        first = {"choices": [{"index": 0, "delta": {"content": "sun"}}]}
        tool = {"index": 0, **full["choices"][0]["message"]["tool_calls"][0]}
        return [first, {"choices": [{"index": 0, "delta": {"tool_calls": [tool]}, "finish_reason": "tool_calls"}]},
                {"choices": [], "usage": COUNTS[api]}, "[DONE]"]
    if api == "responses":
        return [{"type": "response.output_text.delta", "output_index": 0, "delta": "sun"},
                {"type": "response.completed", "response": full}]
    if api == "gemini":
        return [{"candidates": [{"content": {"parts": [{"text": "sun"}]}}]},
                {"candidates": [{"content": {"parts": [full["candidates"][0]["content"]["parts"][1]]}, "finishReason": "STOP"}]},
                {"usageMetadata": COUNTS[api]}]
    return [{"type": "message_start", "message": {"id": "msg-1", "model": "native", "usage": {**COUNTS[api], "output_tokens": 0}}},
            {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}},
            {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "sun"}},
            {"type": "content_block_stop", "index": 0},
            {"type": "content_block_start", "index": 1, "content_block": {"type": "tool_use", "name": "weather", "id": "call_new", "input": {}}},
            {"type": "content_block_delta", "index": 1, "delta": {"type": "input_json_delta", "partial_json": '{"city":"Tokyo"}'}},
            {"type": "content_block_stop", "index": 1},
            {"type": "message_delta", "delta": {"stop_reason": "tool_use"}, "usage": {"output_tokens": 2}}, {"type": "message_stop"}]


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        api = "gemini" if self.path.startswith("/v1beta/models/") else self.path.split("/")[-1]
        if api == "completions":
            api = "chat"
        body = json.loads(request_body(self))
        streaming = body.get("stream") or ":streamGenerateContent" in self.path
        self.server.calls.put((api, self.path, body))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream" if streaming else "application/json")
        self.end_headers()
        if not streaming:
            result = {"totalTokens": 9} if self.path.endswith(":countTokens") else reply(api)
            self.wfile.write(json.dumps(result).encode())
            return
        for i, event in enumerate(getattr(self.server, "events", events)(api)):
            raw = event if isinstance(event, str) else json.dumps(event)
            name = event.get("type") if isinstance(event, dict) else None
            prefix = f"event: {name}\n" if name else ""
            self.wfile.write(f"{prefix}data: {raw}\n\n".encode())
            self.wfile.flush()
            if i == 0 and self.server.gate is not None:
                self.server.gate.wait(8)


class ConversionSmoke(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        stack = ExitStack()
        cls.addClassCleanup(stack.close)
        cls.root = Path(stack.enter_context(service_directory()))
        cls.vendor = stack.enter_context(ThreadingHTTPServer((HOST, 0), Provider))
        cls.vendor.calls = Queue()
        cls.vendor.gate = None
        worker = threading.Thread(target=cls.vendor.serve_forever, daemon=True)
        worker.start()
        stack.callback(worker.join)
        stack.callback(cls.vendor.shutdown)
        def snapshot(env, settings):
            catalog = runtime_snapshot(env, settings)
            catalog["providers"] = [{"id": "mock", "baseUrl": f"http://{HOST}:{cls.vendor.server_port}", "apiKeyEnv": "MOCK_KEY"}]
            catalog["endpoints"] = []
            catalog["publications"] = []
            catalog["systemPromptPrefixes"] = [{"scope": "global", "target": "", "prefix": "operator instruction", "version": PROMPT_VERSION}]
            for native, wire in PROFILES.items():
                catalog["endpoints"].append({"id": native, "providerId": "mock", "modelId": "native", "upstreamModel": "native",
                    "protocols": [wire], "approvedProtocols": list(PROFILES.values()), "taskProtocols": [], "enabled": True,
                    "maxOutputTokens": 5120, "requestProfiles": {}, "validationStatus": "passed",
                    "protocolConversions": {v: wire for v in PROFILES.values() if v != wire}})
            messages = next(e for e in catalog["endpoints"] if e["id"] == "messages")
            catalog["endpoints"].append({**messages, "id": "missing-max", "maxOutputTokens": None})
            return catalog
        stack.enter_context(patch("runtime_catalog_fixture.runtime_snapshot", snapshot))
        cls.port = stack.enter_context(service("protocol", {"MOCK_KEY": "local-fixture-value"}, cls.root))

    def send(self, source, target, stream=False, body=None, request_id=None, grant=True, action=None, allow_conversion=True,
             prompt_version=None, input_attempt=None):
        rid = request_id or f"convert-{source}-{target}-{int(stream)}"
        headers = {"X-Request-Id": rid, "X-Attempt-Id": f"attempt-{rid}", "X-Gateway-Endpoint-Id": target,
                   "X-Gateway-Public-Model": "public", "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}
        if grant:
            headers["X-Gateway-Prepaid-Max-Output-Tokens"] = "11"
        if allow_conversion:
            headers["X-Gateway-Allow-Protocol-Conversion"] = "true"
        if prompt_version:
            headers["X-Gateway-System-Prompt-Versions"] = prompt_version
        if input_attempt:
            headers["X-Gateway-Inference-Input-Attempt"] = input_attempt
        if source == "gemini":
            headers["X-Gateway-Gemini-Action"] = action or ("streamGenerateContent" if stream else "generateContent")
        return post(self.port, "/internal/" + INTERNAL[source], inputs(source, stream) if body is None else body, headers)

    def test_catalog_mismatch_without_delegated_consent_stops_before_the_supplier(self):
        with self.send("messages", "chat", request_id="policy-mismatch", allow_conversion=False) as response:
            self.assertEqual(503, response.status, response.read())
        self.assertTrue(self.vendor.calls.empty())

    def test_native_instruction_edit_and_converted_wire_body_are_inspectable(self):
        for target in ("chat", "messages"):
            source = inputs("chat", False)
            source["messages"][0]["content"] = "operator sample" * 1500
            rid = "prompt-evidence-" + target
            with self.send("chat", target, body=source, request_id=rid, prompt_version=PROMPT_VERSION,
                           input_attempt="original") as response:
                self.assertEqual(200, response.status, response.read())
            wire = self.vendor.calls.get(timeout=2)[2]
            kind = "send_to_provider_delta"
            rows = wait_for(lambda: [r for r in jsonl_rows(self.root, "inference")
                                      if r["requestId"] == rid and r["event"] == kind], bool, "actual provider send")
            stored = base64.b64decode(rows[0]["body"])
            changes = json.loads(stored)
            self.assertNotIn(source["messages"][0]["content"].encode(), stored)
            if target == "chat":
                self.assertEqual(wire["messages"][0], changes["arrays"]["messages"]["items"][0])
            else:
                self.assertTrue(changes["refs"])
                self.assertIn("operator instruction", json.dumps(changes["template"]))
            encoded = json.dumps(wire, ensure_ascii=False, separators=(",", ":")).encode()
            self.assertEqual(hashlib.sha256(encoded).hexdigest(), changes["sha256"])

    def test_semantic_answers_native_detach_and_incomplete(self):
        def recorded(stream, request, kind):
            deadline = time.monotonic() + 6
            while time.monotonic() < deadline:
                rows = [e for e in jsonl_rows(self.root, stream) if e["requestId"] == request and e["event"] == kind]
                if rows:
                    return rows
                time.sleep(.04)
            self.fail(f"No {kind} for {request}")

        for api in PROFILES:
            for detached in (False, True):
                rid = f"semantic-{api}-{detached}"
                self.vendor.gate = threading.Event() if detached else None
                try:
                    with self.send(api, api, stream=True, request_id=rid, prompt_version=PROMPT_VERSION) as response:
                        self.assertEqual(200, response.status)
                        if detached:
                            self.assertTrue(read_sse_frame(response))
                        else:
                            self.assertTrue(response.read())
                    if detached:
                        recorded("trace", rid, "sse_downstream_detached")
                        self.vendor.gate.set()
                    rows = recorded("inference", rid, "sse_answer")
                    self.assertEqual(1, len(rows))
                    report = json.loads(base64.b64decode(rows[0]["body"]))
                    self.assertEqual(detached, report["downstreamDetached"])
                    self.assertFalse(report["interrupted"])
                    self.assertTrue(report["final"])
                    self.assertEqual(PROFILES[api], report["protocol"])
                    self.assertEqual(COUNTS[api], report["usage"])
                    self.assertIsInstance(report["ttftMs"], int)
                    self.assertEqual("sun", "".join(p["value"] for p in report["parts"] if p["type"] == "text"))
                    self.assertIn("Tokyo", json.dumps(report["parts"]))
                    self.assertEqual(api, self.vendor.calls.get(timeout=1)[0])
                finally:
                    if self.vendor.gate is not None:
                        self.vendor.gate.set()
                    self.vendor.gate = None

        rid = "semantic-provider-eof"
        self.vendor.events = lambda api: [events(api)[0]]
        try:
            with self.send("chat", "chat", stream=True, request_id=rid, prompt_version=PROMPT_VERSION) as response:
                self.assertEqual(200, response.status)
                self.assertTrue(response.read())
            self.vendor.calls.get(timeout=1)
            report = json.loads(base64.b64decode(recorded("inference", rid, "sse_answer")[0]["body"]))
            self.assertTrue(report["interrupted"])
            self.assertEqual("eof", report["reason"])
            self.assertEqual("sun", report["parts"][0]["value"])
            self.assertIsNone(report["usage"])
        finally:
            del self.vendor.events

        for tail, issue in (("{broken", "invalid_event"), ({"choices": [{"delta": {"content": "z" * (270 * 1024)}}]}, "event_too_large")):
            rid = "semantic-provider-" + issue
            self.vendor.events = lambda api: [events(api)[0], tail]
            try:
                with self.send("chat", "chat", stream=True, request_id=rid, prompt_version=PROMPT_VERSION) as response:
                    try:
                        response.read()
                    except IncompleteRead:
                        pass  # The valid first event can already have committed HTTP 200.
                self.vendor.calls.get(timeout=1)
                rows = recorded("inference", rid, "sse_answer")
                report = json.loads(base64.b64decode(rows[0]["body"]))
                self.assertTrue(report["interrupted"] and report["projectionIncomplete"])
                self.assertEqual(issue, report["lastIssue"])
                self.assertEqual("sun", report["parts"][0]["value"])
            finally:
                del self.vendor.events

    def test_twelve_directions_json_and_sse(self):
        for source, target in permutations(PROFILES, 2):
            for stream in (False, True):
                with self.subTest(source=source, target=target, stream=stream):
                    with self.send(source, target, stream, prompt_version=PROMPT_VERSION) as response:
                        if response.status != 200:
                            self.fail(f"{response.status}: {response.read()}")
                        actual, path, data = self.vendor.calls.get(timeout=1)
                        if stream:
                            rendered = list(sse_data(response))
                            self.assertTrue(rendered)
                            marker = {"messages": "message_stop", "responses": "response.completed", "chat": "[DONE]", "gemini": "finishReason"}[source]
                            self.assertIn(marker, rendered[-1])
                            envelopes = [json.loads(event) for event in rendered if event != "[DONE]"]
                            last = envelopes[-2] if source == "messages" else envelopes[-1]
                            final = last.get("response", last)
                            overall = "".join(rendered)
                        else:
                            result = json.load(response)
                            self.assertIn({"chat": "choices", "messages": "content", "responses": "output", "gemini": "candidates"}[source], result)
                            self.assertEqual(result.get("model", result.get("modelVersion")), "public")
                            final = result
                            overall = json.dumps(result)
                        self.check_usage(source, final)
                        for value in ("sun", "call_new", "Tokyo"):
                            self.assertIn(value, overall)
                    self.assertEqual(actual, target)
                    if target == "gemini":
                        self.assertEqual(data["generationConfig"]["maxOutputTokens"], 11)
                        self.assertNotIn("model", data)
                        self.assertEqual(":streamGenerateContent" in path, stream)
                    else:
                        self.assertEqual(data["model"], "native")
                        self.assertEqual(data["max_output_tokens" if target == "responses" else "max_tokens"], 11)
                    self.assertIn("call_old", json.dumps(data))
                    self.assertIn("sunny", json.dumps(data))
                    self.assertIn("weather", json.dumps(data["tools"]))
                    self.assertEqual(1, json.dumps(data).count("operator instruction"))
                    self.assertIn("operator instruction", str(self.system_value(target, data)))
        deadline = time.monotonic() + 4
        while True:
            log = [e for e in jsonl_rows(self.root, "billing") if e["event"] == "attempt_finished" and e["requestId"].startswith("convert-")]
            if len(log) >= 24 or time.monotonic() >= deadline:
                break
            time.sleep(.05)
        self.assertEqual(len(log), 24)
        self.assertTrue(self.vendor.calls.empty())
        for event in log:
            metered = event["reconciliation"]
            self.assertTrue(event["usageFinal"])
            self.assertEqual((metered["inputTokens"], metered["cacheHitTokens"], metered["outputTokens"]), (9, 3, 2))
            self.assertEqual(event["nativeProtocol"], PROFILES[event["endpointId"]])

    def check_usage(self, api, final):
        usage = final.get("usage", final.get("usageMetadata"))
        if api == "messages":
            actual = (usage["input_tokens"] + usage["cache_read_input_tokens"], usage["cache_read_input_tokens"], usage["output_tokens"])
        elif api == "gemini":
            actual = (usage["promptTokenCount"], usage["cachedContentTokenCount"], usage["candidatesTokenCount"])
        else:
            input_name, output_name = ("prompt_tokens", "completion_tokens") if api == "chat" else ("input_tokens", "output_tokens")
            actual = (usage[input_name], usage[input_name + "_details"]["cached_tokens"], usage[output_name])
        self.assertEqual(actual, (9, 3, 2))

    @staticmethod
    def system_value(api, body):
        if api == "chat":
            return body["messages"][0]["content"]
        if api == "gemini":
            return body["systemInstruction"]["parts"]
        return body["instructions" if api == "responses" else "system"]

    def test_native_system_prefix_preserves_history_and_cache_breakpoints(self):
        cached = {"type": "text", "text": "caller", "cache_control": {"type": "ephemeral"}}
        for api in PROFILES:
            for stream in (False, True):
                body = inputs(api, stream)
                if api == "messages":
                    body["system"] = [cached]
                elif api == "chat":
                    body["messages"].insert(0, {"role": "developer", "content": [{"type": "text", "text": "caller"}]})
                elif api == "responses":
                    body["instructions"] = "caller"
                else:
                    body["systemInstruction"] = {"parts": [{"text": "caller"}]}
                with self.send(api, api, stream, body, f"native-prompt-{api}-{stream}", grant=False,
                               prompt_version=PROMPT_VERSION) as response:
                    self.assertEqual(200, response.status, response.read())
                received = self.vendor.calls.get(timeout=1)[2]
                original = self.system_value(api, body)
                expected = ([{"text": "operator instruction"}] + original if api == "gemini"
                            else [{"type": "text", "text": "operator instruction"}] + original if isinstance(original, list)
                            else "operator instruction\n\ncaller")
                self.assertEqual(expected, self.system_value(api, received))
                self.assertIn("call_old", json.dumps(received))
        for nested in (False, True):
            contents = {"contents": [{"parts": [{"text": "count me"}]}]}
            body = {"generateContentRequest": contents} if nested else contents
            with self.send("gemini", "gemini", body=body, request_id="count-prompt-" + str(nested), grant=False,
                           action="countTokens", prompt_version=PROMPT_VERSION) as response:
                self.assertEqual(200, response.status, response.read())
            counted = self.vendor.calls.get(timeout=1)[2]["generateContentRequest"]
            self.assertEqual(contents["contents"], counted["contents"])
            self.assertEqual([{"text": "operator instruction"}], counted["systemInstruction"]["parts"])
        with self.send("chat", "chat", request_id="uninstalled-prompt", prompt_version="unknown") as response:
            self.assertEqual(503, response.status, response.read())
            self.assertEqual("not_dispatched", response.getheader("X-Gateway-Attempt-Result"))
        self.assertTrue(self.vendor.calls.empty())

    def test_converted_disconnect_drains_original_request(self):
        gate = threading.Event()
        self.vendor.gate = gate
        rid = "detached-conversion"
        try:
            with self.send("messages", "chat", True, request_id=rid) as response:
                self.assertEqual(response.status, 200)
                self.assertIn(b"message_start", read_sse_frame(response))
            gate.set()
            deadline = time.monotonic() + 6
            while time.monotonic() < deadline:
                rows = [r for r in jsonl_rows(self.root, "billing") if r["requestId"] == rid and r["event"] == "attempt_finished"]
                if rows:
                    break
                time.sleep(.05)
            self.assertEqual(len(rows), 1)
            self.assertEqual((rows[0]["attemptId"], rows[0]["reconciliation"]["outputTokens"]), (f"attempt-{rid}", 2))
            self.assertEqual(self.vendor.calls.get(timeout=1)[0], "chat")
            self.assertTrue(self.vendor.calls.empty())
        finally:
            gate.set()
            self.vendor.gate = None

    def test_nonportable_input_rejected_before_provider(self):
        request = inputs("messages", False)
        request["tools"] = [{"type": "web_search_20250305", "name": "web_search"}]
        with self.send("messages", "chat", body=request) as response:
            self.assertEqual(response.status, 400)
            self.assertEqual(response.getheader("X-Gateway-Attempt-Result"), "not_dispatched")
        signed = inputs("gemini", False)
        signed["contents"][1]["parts"][0]["thoughtSignature"] = "provider-bound"
        chat = inputs("chat", False)
        chat["messages"][1]["tool_calls"][0]["function"]["arguments"] = "{bad"
        for api, target, invalid in (("messages", "chat", request), ("gemini", "responses", signed), ("chat", "messages", chat)):
            with self.send(api, target, body=invalid, request_id="unsupported-input-" + api, grant=False) as response:
                self.assertEqual(response.status, 400, response.read())
        self.assertTrue(self.vendor.calls.empty())

    def test_native_provider_history_references_are_rejected_before_dispatch(self):
        def message(block):
            return {"model": "public", "messages": [{"role": "user", "content": [block]}]}
        def content(part):
            return {"contents": [{"parts": [part]}]}
        blocked = [
            ("responses", {"model": "public", "input": [{"id": "msg_previous"}]}, None),
            ("responses", {"model": "public", "prompt": {"id": "pmpt_fixture"}, "input": "hi"}, None),
            ("responses", {"model": "public", "input": [{"type": "function_call_output", "call_id": "c",
              "output": [{"type": "input_file", "file_id": "file-1"}]}]}, None),
            ("responses", {"model": "public", "input": "hi", "tools": [{"type": "file_search", "vector_store_ids": ["vs_1"]}]}, None),
            ("responses", {"model": "public", "input": "hi", "tools": [{"type": "namespace", "name": "analysis", "tools": [
                {"type": "code_interpreter", "container": {"type": "auto", "file_ids": ["file-1"]}}]}]}, None),
            ("chat", {"model": "public", "messages": [{"role": "assistant", "audio": {"id": "audio-1"}}]}, None),
            ("chat", message({"type": "file", "file": {"file_id": "file-1"}}), None),
            ("messages", message({"type": "tool_result", "tool_use_id": "t", "content": [
                {"type": "document", "source": {"type": "file", "file_id": "file-1"}}]}), None),
            ("messages", message({"type": "image", "source": {"type": "file", "file_id": "file-1"}}), None),
            ("gemini", {**content({"text": "hi"}), "cachedContent": "cachedContents/id"}, None),
            ("gemini", {"generateContentRequest": {**content({"text": "hi"}), "cached_content": "cachedContents/id"}}, "countTokens"),
            ("gemini", {"generate_content_request": {**content({"text": "hi"}), "cachedContent": "cachedContents/id"}}, "countTokens"),
            ("gemini", content({"file_data": {"file_uri": "https://generativelanguage.googleapis.com/v1beta/files/abc"}}), None),
            ("gemini", content({"functionResponse": {"name": "f", "response": {}, "parts": [{"fileData": {"fileUri": "files/stored"}}]}}), None),
        ]
        for i, (api, body, action) in enumerate(blocked):
            with self.subTest(index=i, api=api):
                with self.send(api, api, body=body, action=action, grant=False, request_id=f"stored-{i}") as response:
                    self.assertEqual(response.status, 400, response.read())
        self.assertTrue(self.vendor.calls.empty())
        self.assertFalse(any(r["requestId"].startswith("stored-") for r in jsonl_rows(self.root, "billing") if r.get("requestId")))
        replies = [
            ("responses", {"model": "public", "input": [{"role": "user", "content": "hi"}, {"type": "message",
                "role": "assistant", "status": "completed", "id": "msg_with_content", "content": [
                    {"type": "output_text", "text": "hello", "annotations": []}]}, {"role": "user", "content": [
                    {"type": "input_text", "text": "file_id"}, {"type": "input_file", "file_url": "https://cdn.example/a.pdf"}]}]}),
            ("chat", message({"type": "file", "file": {"filename": "a.pdf", "file_data": "data:application/pdf;base64,AA=="}})),
            ("chat", message({"type": "input_audio", "input_audio": {"data": "AA==", "format": "wav"}})),
            ("messages", message({"type": "document", "source": {"type": "url", "url": "https://cdn.example/a.pdf"}})),
            ("messages", {"model": "public", "max_tokens": 12, "messages": [{"role": "user", "content": "hi"}, {"role": "assistant", "content": [
                {"type": "thinking", "thinking": "self-contained", "signature": "signed"},
                {"type": "tool_use", "id": "c", "name": "f", "input": {"file_id": "opaque-argument"}}]}, {"role": "user",
                "content": [{"type": "tool_result", "tool_use_id": "c", "content": "done"}]}]}),
            ("gemini", content({"fileData": {"fileUri": "https://cdn.example/video.mp4", "mimeType": "video/mp4"}})),
            ("gemini", {"contents": [{"role": "user", "parts": [{"text": "hi"}]}, {"role": "model", "parts": [
                {"functionCall": {"name": "fn", "args": {"cached_content": "a parameter", "file_id": "opaque"}}, "thoughtSignature": "signed"}]},
                {"role": "user", "parts": [{"functionResponse": {"name": "fn", "response": {"file_id": "client result"}}}]}]}),
        ]
        for i, (api, body) in enumerate(replies):
            with self.subTest(index=i, api=api):
                with self.send(api, api, body=body, grant=False, request_id=f"self-contained-{i}") as response:
                    self.assertEqual(response.status, 200, response.read())
                self.assertEqual(self.vendor.calls.get(timeout=1)[0], api)
        inline_count = {"generate_content_request": {"model": "models/public", **content({"text": "how many?"})}}
        with self.send("gemini", "gemini", body=inline_count, grant=False, request_id="native-count", action="countTokens") as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(json.load(response), {"totalTokens": 9})
        api, path, wire = self.vendor.calls.get(timeout=1)
        self.assertEqual((api, path, wire["generate_content_request"]["model"]), ("gemini", "/v1beta/models/native:countTokens", "models/native"))

    def test_converting_to_messages_uses_requested_granted_or_catalogued_maximum(self):
        body = {"model": "public", "input": "hi"}
        for endpoint, grant, maximum in (("messages", False, 5120), ("missing-max", True, 11)):
            with self.send("responses", endpoint, body=body, request_id="model-limit-" + endpoint, grant=grant) as response:
                self.assertEqual(response.status, 200, response.read())
            self.assertEqual(self.vendor.calls.get(timeout=1)[2]["max_tokens"], maximum)
        with self.send("responses", "missing-max", body=body, request_id="no-limit", grant=False) as response:
            self.assertEqual(response.status, 503)
            self.assertIn("output limit", response.read().decode())
        self.assertTrue(self.vendor.calls.empty())


if __name__ == "__main__":
    unittest.main()
