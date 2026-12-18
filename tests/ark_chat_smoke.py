"""Check every Ark text route, including System One, against real local services."""
import hashlib
import json
import secrets
import tempfile
import unittest
import uuid
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

from accounts_smoke import wait_for_model_key
from ark_images_smoke import Ark, FLASH, LAYER, supplier
from chat_chain_smoke import HOST, jsonl_rows, native_reply, post, service, sse_data, sse_frame
from local_mode_smoke import get_json, wait_for
from runtime_catalog_fixture import CatalogHandler


LITE = "doubao-seed-2-1-lite-260915"
FIXED = ("deepseek-v4-1-flash-261017", "deepseek-v4-1-flash-economy-261017")
MODELS = ("glm-5-2-260617", "deepseek-v4-pro-ga-260813", "deepseek-v4-flash-ga-260731",
          LITE, "doubao-seed-2-1-pro-260915", "deepseek-v4-1-flash-260910", "glm-5-3-flash-260828",
          "kimi-k3-1-pro-261024", *FIXED, "doubao-seed-evolving")
ENDPOINT = "ep-fixture-seed-lite"
SYSTEM = "systemone"
PUBLIC = {"chat": "/gateway/v1/chat/completions", "responses": "/gateway/v1/responses", "messages": "/gateway/v1/messages", SYSTEM: "/gateway/api/v1/systemone"}
VENDOR = {"chat": "/api/v3/chat/completions", "responses": "/api/v3/responses", "messages": "/api/compatible/v1/messages", SYSTEM: "/api/v1/systemone"}
USAGE = {"chat": {"prompt_tokens": 100, "completion_tokens": 9, "total_tokens": 109, "prompt_tokens_details": {"cached_tokens": 40}},
         "responses": {"input_tokens": 100, "output_tokens": 9, "total_tokens": 109, "input_tokens_details": {"cached_tokens": 40}},
         "messages": {"input_tokens": 60, "cache_read_input_tokens": 40, "cache_creation_input_tokens": 0, "output_tokens": 9},
         SYSTEM: {"input_tokens": 76, "output_tokens": 0}}
QUESTIONS = {"do_refund": {"type": "noul", "instructions": "Is a refund requested?"}}
ANSWERS = {"do_refund": {"type": "noul", "noul": .96}}


def request(api, model, stream=False):
    if api == SYSTEM:
        return {"model": model, "state": "refund please", "questions": QUESTIONS}
    if api == "responses":
        return {"model": model, "input": "hello", "stream": stream, "store": False}
    body = {"model": model, "messages": [{"role": "user", "content": "hello"}], "stream": stream}
    if api == "messages":
        body["max_tokens"] = 16
    return body


def as_stream(api, answer):
    if api == "responses":
        beginning = {"id": answer["id"], "model": answer["model"], "status": "in_progress", "object": "response"}
        return sse_frame("response.created", response=beginning) + sse_frame("response.completed", response=answer)
    if api == "messages":
        return (sse_frame("message_start", message={**answer, "usage": {**answer["usage"], "output_tokens": 0}})
                + sse_frame("message_delta", delta={"stop_reason": "end_turn"}, usage={"output_tokens": 9}) + sse_frame("message_stop"))
    def data(fields):
        return b"data: " + json.dumps(fields).encode() + b"\n\n"
    chunk = {"object": "chat.completion.chunk", "id": answer["id"], "model": answer["model"]}
    first = data({**chunk, "choices": [{"index": 0, "delta": {"content": "hello"}, "finish_reason": None}]})
    final = {"index": 0, "delta": {}, "finish_reason": "stop"}
    if answer["model"] in FIXED:
        final_chunk = {**chunk, "choices": [final], "usage": USAGE["chat"]}
        if "service_tier" in answer:
            final_chunk["service_tier"] = answer["service_tier"]
        return first + data(final_chunk) + b"data: [DONE]\n\n"
    return first + data({**chunk, "choices": [final]}) + data({**chunk, "choices": [], "usage": USAGE["chat"]}) + b"data: [DONE]\n\n"


class ChatSupplier(Ark):
    def do_POST(self):
        body = json.loads(self.read_body() or b"null")
        self.server.calls.append((self.path, body, self.headers))
        api = next((name for name, path in VENDOR.items() if path == self.path), None)
        if api is None:
            return self.send_json(404, {"error": {"message": "wrong supplier path"}})
        ref = "ark-" + str(len(self.server.calls))
        model = LITE if body["model"] == ENDPOINT else body["model"]
        if api == SYSTEM:
            answer = {"model": model, "answers": ANSWERS}
        elif api == "chat":
            answer = {"model": model, "id": ref, "object": "chat.completion",
                      "choices": [{"index": 0, "message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}]}
        else:
            answer = {**native_reply(api), "id": ref, "model": model}
        if body.get("service_tier") is not None:
            answer["service_tier"] = "default" if api == "responses" else "flex"
        answer["usage"] = USAGE[api]
        streaming = body.get("stream", False)
        payload = as_stream(api, answer) if streaming else json.dumps(answer).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream" if streaming else "application/json")
        self.send_header("X-Request-Id", ref + "-http")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)


def team_access(peer, other_key, managed):
    # Both modes authenticate. Use the shared Control's real seed routes, including single-endpoint aliases.
    original = CatalogHandler.control_fixture
    primary = hashlib.sha256(peer.user_key.encode()).hexdigest()
    secondary = hashlib.sha256(other_key.encode()).hexdigest()
    other_team = str(uuid.uuid4())

    def control_fixture(handler):
        access = handler.server.access
        if handler.path == "/internal/accounts/access" and primary not in access["keys"]:
            client = next(iter(access["keys"].values()))
            role = {**client, **peer.access["keys"][primary]}
            access["keys"] = {primary: role, secondary: dict(role, teamId=other_team,
                                                           userId=str(uuid.uuid4()), keyId=str(uuid.uuid4()))}
            visible = list(MODELS) if managed else list(access["publicationEndpoints"])
            access["teamModels"] = {peer.team: visible, other_team: list(MODELS)}
        return original(handler)

    return patch.object(CatalogHandler, "control_fixture", control_fixture)


class ArkChat(unittest.TestCase):
    def exercise(self, managed):
        with ExitStack() as stack:
            folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            peer = stack.enter_context(supplier(ChatSupplier))
            origin = f"http://{HOST}:{peer.server_port}"
            other_key = "sk-" + secrets.token_urlsafe(32)
            stack.enter_context(team_access(peer, other_key, managed))
            config = {"ZOOWAY_LOG_DIR": str(folder / "logs"), "ARK_BASE_URL": origin, "ARK_API_KEY": peer.vendor_key,
                      "SMOKE_CATALOG_ENDPOINT_IDS": json.dumps({"ark-" + LITE: ENDPOINT})}
            if managed:
                port = stack.enter_context(service("protocol", config, folder, wait_ready=True))
                config = {"GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{port}",
                          "ZOOWAY_LOG_DIR": str(folder / "logs")}
            gateway = stack.enter_context(service("gateway", config, folder, wait_ready=True))
            wait_for_model_key(gateway, peer.user_key, MODELS)
            status, listing = get_json(gateway, "/gateway/v1/models", {"Authorization": "Bearer " + peer.user_key})
            self.assertEqual(status, 200)
            visible = {item["id"] for item in listing["data"]}
            if managed:
                self.assertEqual(visible, set(MODELS))
            else:
                self.assertTrue((set(MODELS) | {FLASH, LAYER, "doubao-seedance-2-5-flash-261115"}) <= visible)
                self.assertTrue(visible.isdisjoint({"doubao-seedream-5-0-pro-260628", "doubao-seedance-2-5-260628"}))
            expected = {}
            for model in MODELS:
                for api in ("chat", "responses", "messages"):
                    with self.subTest(model=model, api=api):
                        stream = api == "chat" or model == LITE or (model == FIXED[0] and api == "responses")
                        self.check_call(gateway, peer, expected, model, api, stream)
            self.check_call(gateway, peer, expected, LITE, "chat", False)
            self.check_call(gateway, peer, expected, LITE, SYSTEM, False)
            self.check_denials(gateway, peer, expected, other_key)
            self.check_receipts(folder / "logs", expected, peer.team)

    def check_call(self, gateway, peer, expected, model, api, stream):
        before = len(peer.calls)
        body = request(api, model, stream)
        if model == FIXED[0] and api in ("chat", "responses"):
            body["service_tier"] = "flex" if api == "chat" else "fast"
        headers = {"Cookie": "private=client", "ark-beta-systemone-api": "spoofed", "X-Request-Id": "spoofed",
                   "anthropic-version": "2023-06-01", "anthropic-beta": "fixture-beta"}
        if api == "messages":
            headers["x-api-key"] = peer.user_key
        else:
            headers["Authorization"] = "Bearer " + peer.user_key
        with post(gateway, PUBLIC[api], body, headers) as reply:
            self.assertEqual(reply.status, 200, (model, api, reply.status, reply.read()[:240] if reply.status != 200 else b""))
            request_id = reply.getheader("X-Request-Id")
            self.assertTrue(request_id and request_id != "spoofed")
            if stream:
                self.assertEqual(reply.headers.get_content_type(), "text/event-stream")
                frames = list(sse_data(reply))
                if api == "chat":
                    self.assertEqual(frames.pop(), "[DONE]")
                    answer = json.loads(frames[-1])
                    self.assertEqual(bool(answer["choices"]), model in FIXED)
                elif api == "responses":
                    answer = json.loads(frames[-1])["response"]
                else:
                    answer = json.loads(frames[0])["message"]
                    self.assertEqual((json.loads(frames[-2])["usage"]["output_tokens"], json.loads(frames[-1])["type"]), (9, "message_stop"))
            else:
                answer = json.load(reply)
            self.assertEqual(answer["model"], model)
            if "service_tier" in body:
                self.assertEqual(answer["service_tier"], "flex" if api == "chat" else "default")
            if api == SYSTEM:
                self.assertEqual(answer["answers"], ANSWERS)
                self.assertNotIn("id", answer)
            wire_usage = {**USAGE[api], "output_tokens": 0} if api == "messages" and stream else USAGE[api]
            self.assertEqual(answer["usage"], wire_usage)
        self.assertEqual(len(peer.calls), before + 1)
        path, sent, outgoing = peer.calls[-1]
        wire_model = ENDPOINT if model == LITE else model
        wire = {**body, "model": wire_model}
        if stream and api == "chat" and model not in FIXED:
            wire["stream_options"] = {"include_usage": True}
        self.assertEqual((path, sent), (VENDOR[api], wire))
        self.assertEqual(outgoing.get("ark-beta-systemone-api"), "true" if api == SYSTEM else None)
        self.assertTrue(outgoing.get("x-api-key") == (peer.vendor_key if api == "messages" else None), "x-api-key mismatch")
        self.assertTrue(outgoing.get("authorization") == (None if api == "messages" else "Bearer " + peer.vendor_key),
                        "Authorization mismatch")
        self.assertEqual(outgoing.get("anthropic-version"), headers["anthropic-version"] if api == "messages" else None)
        self.assertEqual(outgoing.get("anthropic-beta"), headers["anthropic-beta"] if api == "messages" else None)
        for name in ("Cookie", "X-Request-Id", "X-Attempt-Id", "X-Request-Deadline-Ms"):
            self.assertIsNone(outgoing.get(name))
        expected[request_id] = (model, api, stream, "ark-" + str(before + 1))

    def check_denials(self, gateway, peer, expected, other_key):
        before = len(peer.calls)
        first_response = next(ref for _, api, _, ref in expected.values() if api == "responses")
        rejected = [("responses", {**request("responses", LITE), "previous_response_id": first_response}, 400),
                    ("responses", {**request("responses", LITE), "input": [{"role": "user", "content": [{"type": "input_file", "file_id": "foreign-file"}]}]}, 400),
                    ("chat", {**request("chat", LITE), "context_id": "foreign-workspace-context"}, 400),
                    ("chat", {**request("chat", "kimi-k3-1-pro-261024"), "temperature": .5}, 400),
                    ("messages", {**request("messages", LITE), "messages": [{"role": "user", "content": [
                        {"type": "document", "source": {"type": "file", "file_id": "foreign-file"}}]}]}, 400),
                    (SYSTEM, {**request(SYSTEM, LITE), "stream": True}, 400), (SYSTEM, request(SYSTEM, MODELS[0]), 404)]
        for api, body, status in rejected:
            with post(gateway, PUBLIC[api], body, {"Authorization": "Bearer " + other_key}) as reply:
                self.assertEqual(reply.status, status, (api, body, reply.read()))
        self.assertEqual(len(peer.calls), before)

    def check_receipts(self, logs, expected, team):
        def rows(stream, kind):
            return [r for r in jsonl_rows(logs, stream) if r["event"] == kind and r["requestId"] in expected]
        billed = wait_for(lambda: rows("billing", "attempt_finished"), lambda rs: len(rs) >= len(expected), "all Ark attempts settled")
        self.assertCountEqual([r["requestId"] for r in billed], expected)
        traced = wait_for(lambda: rows("trace", "upstream_attempt_finished"), lambda rs: len(rs) >= len(expected), "all Ark raw receipts")
        raw = {(r["requestId"], r["attemptId"]): r["usage"] for r in traced}
        gateway = wait_for(lambda: rows("billing", "request_outcome"), lambda rs: len(rs) >= len(expected), "Ark gateway deliveries")
        deliveries = {r["requestId"]: r for r in gateway}
        for r in billed:
            model, api, streaming, ref = expected[r["requestId"]]
            self.assertEqual((r["providerId"], r["endpointId"], r["outboundModel"], r["publicModel"], r["reportedModel"]),
                             ("volcengine-ark-beijing", "ark-" + model, ENDPOINT if model == LITE else model, model, model))
            self.assertEqual((r["providerResponseId"], r["providerRequestId"], r["reason"], r["usageFinal"]),
                             (None if api == SYSTEM else ref, ref + "-http", "done" if streaming else "complete", True))
            self.assertEqual(raw[r["requestId"], r["attemptId"]], USAGE[api])
            counts = r["reconciliation"]
            if model == FIXED[0] and api in ("chat", "responses"):
                self.assertEqual(counts.get("serviceTier"), "flex" if api == "chat" else "default")
            fields = ("inputTokens", "cacheHitTokens", "cacheMissTokens", "outputTokens", "totalTokens")
            self.assertEqual((counts["status"], [counts[k] for k in fields]), ("consistent", [76, 0, 76, 0, 76] if api == SYSTEM else [100, 40, 60, 9, 109]))
            if api in ("messages", SYSTEM):
                self.assertEqual(counts["cacheWriteTokens"], 0)
            if api == SYSTEM:
                self.assertIn("cacheMissTokens", counts["derived"])
            delivery = deliveries[r["requestId"]]
            self.assertEqual((delivery.get("teamId"), delivery["deliveredAttemptId"]), (team, r["attemptId"]))

    def test_embedded(self):
        self.exercise(managed=False)

    def test_remote_teams(self):
        self.exercise(managed=True)


if __name__ == "__main__":
    unittest.main()
