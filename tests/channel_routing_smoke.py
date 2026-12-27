"""Two independent Gateway JVMs, one Control/PostgreSQL and a loopback supplier. No external model calls."""
import argparse
import http.client
import json
import os
import secrets
import threading
import time
import traceback
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from accounts_smoke import call, issue_model_key, postgres, wait_for_model_key
from chat_chain_smoke import HOST, ROOT, native_reply, post, service, sse_frame
from local_mode_smoke import wait_for
from operations_checks import business_metrics, check_import, scrape
from operator_access_checks import operator_access_checks
from route_capabilities_checks import routing_capabilities, team_account, wait_catalog
from runtime_catalog_fixture import control_connection, request_body


def supplier_prompt(path, body):
    if "/models/" in path:
        model, action = path.rsplit("/", 1)[1].split(":", 1)
        return ("google-gemini", body["contents"][0]["parts"][0]["text"], model,
                body.get("generationConfig", {}).get("maxOutputTokens"), action == "streamGenerateContent?alt=sse")
    if path.endswith("/responses"):
        return "openai-responses", body["input"], body["model"], body.get("max_output_tokens"), body.get("stream")
    api = "anthropic-messages" if path.endswith("/messages") else "openai-chat"
    return api, body["messages"][0]["content"], body.get("model"), body.get("max_tokens"), body.get("stream")


def mixed_reply(api, model, endpoint):
    # All four dialects report the same two input tokens (one cached) and one generated token.
    if api == "google-gemini":
        return {"modelVersion": model, "responseId": endpoint, "candidates": [
            {"content": {"parts": [{"text": endpoint}]}, "finishReason": "STOP"}],
            "usageMetadata": {"promptTokenCount": 2, "cachedContentTokenCount": 1,
                              "candidatesTokenCount": 1, "totalTokenCount": 3}}
    dialect = "responses" if api == "openai-responses" else "messages"
    reply = native_reply(dialect, endpoint)
    reply.pop("metadata")
    reply["model"] = model
    reply["usage"] = ({"input_tokens": 2, "input_tokens_details": {"cached_tokens": 1}, "output_tokens": 1, "total_tokens": 3}
                      if dialect == "responses" else {"input_tokens": 1, "cache_read_input_tokens": 1,
                                                      "cache_creation_input_tokens": 0, "output_tokens": 1})
    return reply


def mixed_frames(api, model, endpoint):
    reply = mixed_reply(api, model, endpoint)
    if api == "google-gemini":
        usage = reply.pop("usageMetadata")
        return b"".join(b"data: " + json.dumps(frame).encode() + b"\n\n"
                        for frame in [reply, {"modelVersion": model, "usageMetadata": usage}])
    if api == "openai-responses":
        start = {"model": model, "id": reply["id"], "object": "response", "status": "in_progress"}
        return (sse_frame("response.created", sequence_number=0, response=start)
                + sse_frame("response.output_text.delta", sequence_number=1, delta=endpoint)
                + sse_frame("response.completed", sequence_number=2, response=reply))
    start = {**reply, "stop_reason": None, "content": [], "usage": {**reply["usage"], "output_tokens": 0}}
    return (sse_frame("message_start", message=start)
            + sse_frame("content_block_delta", index=0, delta={"type": "text_delta", "text": endpoint})
            + sse_frame("message_delta", delta={"stop_reason": "end_turn"}, usage={"output_tokens": 1})
            + sse_frame("message_stop"))


class Supplier(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        body = json.loads(request_body(self))
        if self.path == "/alert-webhook":
            self.server.alerts.append(body)
            self.send_response(204)
            self.end_headers()
            return
        endpoint = self.path.split("/")[1]
        api, tag, model, limit, stream = supplier_prompt(self.path, body)
        server = self.server
        with server.guard:
            server.calls.append((tag, endpoint))
            if isinstance(tag, str) and tag.startswith("mixed-"):
                server.mixed_calls.setdefault(tag, []).append((endpoint, model, limit, api))
            with server.log.open("a", encoding="utf-8") as out:
                print(json.dumps({"time": time.time(), "endpoint": endpoint, "tag": tag}), file=out)
        if any(self.headers.get(h) for h in ("X-Gateway-Probe-Id", "X-Gateway-Channel-Outcome", "X-Gateway-Mixed-Catalog-Revision")):
            server.leaked.set()
        gate = server.gates.get(tag)
        if gate and not gate.wait(15):
            return
        status, code, retry = server.errors.get(endpoint, (200, "", None))
        if not isinstance(tag, str) or not tag.startswith("mixed-"):
            model = "native"
        if status == 200 and stream:
            return self.sse(endpoint, tag, model, api)
        if status != 200:
            reply = {"error": {"code": code, "message": "fixture refusal"}}
        elif api != "openai-chat":
            reply = mixed_reply(api, model, endpoint)
        else:
            reply = {"id": endpoint, "model": model, "choices": [{"message": {"role": "assistant", "content": endpoint}}],
                     "usage": {"prompt_tokens": 2, "prompt_tokens_details":{"cached_tokens":1}, "completion_tokens": 1, "total_tokens": 3}}
        data = json.dumps(reply).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        if retry:
            self.send_header("Retry-After", retry)
        self.end_headers()
        try:
            self.wfile.write(data)
        except ConnectionError:
            pass

    def sse(self, endpoint, tag, model, api):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        self.wfile.flush()
        time.sleep(self.server.delays.get(endpoint, 0))
        if api != "openai-chat":
            self.wfile.write(mixed_frames(api, model, endpoint))
            return
        if tag != "metrics-usage-only":
            chunk = {"id": endpoint, "model": model, "choices": [{"delta": {"content": endpoint}}]}
            self.wfile.write(b"data: " + json.dumps(chunk).encode() + b"\n\n")
            self.wfile.flush()
        gate = self.server.tails.get(tag)
        if gate:
            gate.wait(15)
        if tag == "incomplete-affinity":
            return
        if isinstance(tag, str) and tag.startswith("mixed-") and tag != "mixed-incomplete":
            self.wfile.write(b'data: {"choices":[],"usage":{"prompt_tokens":2,"prompt_tokens_details":{"cached_tokens":1},'
                             b'"completion_tokens":1,"total_tokens":3}}\n\ndata: [DONE]\n\n')
            return
        self.wfile.write(b'data: {"choices":[],"usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}\n\ndata: [DONE]\n\n')


class SupplierServer(ThreadingHTTPServer):
    # The burst holds 32 simultaneous POSTs. Windows otherwise refuses connections once Python's small listen queue fills.
    request_queue_size = 128


@contextmanager
def supplier(root):
    with SupplierServer((HOST, 0), Supplier) as server:
        server.guard, server.leaked = threading.Lock(), threading.Event()
        server.calls, server.errors, server.gates, server.tails, server.delays = [], {}, {}, {}, {}
        server.mixed_calls = {}
        server.alerts = []
        server.log = root / "supplier.jsonl"
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield server
        finally:
            for gate in [*server.gates.values(), *server.tails.values()]:
                gate.set()
            server.shutdown()
            worker.join()


class Cluster:
    # Alias is the same provider credential on a second endpoint. All other endpoints have independent providers.
    endpoints = ("invalid", "alias", "debt", "denied", "limit", "sick", "storm", "crash", "fast", "slow", "reserve")

    def __init__(self, root, stack, db, query, mock, *, remote_gateway=None):
        self.root, self.query, self.mock = root, query, mock
        self.admin, self.token = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
        self.stats = {}
        self.metrics_token = secrets.token_urlsafe(32)
        control_env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": self.token,
                       "CONTROL_CATALOG_SERVICE_TOKEN": self.token, "ZOOWAY_LOG_REPORT_TOKEN": self.token,
                       "CONTROL_ROUTING_SERVER_WINDOW": "12s", "CONTROL_ROUTING_SERVER_COOLDOWN": "3s",
                       "CONTROL_ROUTING_RATE_COOLDOWN": "3s", "CONTROL_ROUTING_PERMISSION_COOLDOWN": "3s",
                       "CONTROL_ROUTING_PROBE_TTL": "6s", "CONTROL_ROUTING_SNAPSHOT_GRACE": "1500ms"}
        self.control = self.launch(stack, "control", "control", control_env)
        self.setup_catalog()
        env = {**control_connection(self.control, self.token), "ZOOWAY_LOG_REPORT_TOKEN": self.token,
               "ZOOWAY_LOG_REPORT_INTERVAL": "100ms", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms",
               "GATEWAY_ROUTING_METRIC_INTERVAL": "400ms", "GATEWAY_ROUTING_REFRESH_INTERVAL": "200ms",
               "GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL": "300ms",
               "MOCK_ROUTING_KEY": secrets.token_urlsafe(24)}
        self.protocol = self.launch(stack, "protocol", "protocol", env)
        self.a = self.launch(stack, "gateway", "gateway-a", env)
        self.b, self.b_process = self.launch(stack, "gateway", "gateway-b", {**env, "GATEWAY_PROTOCOL_MODE": "remote",
            "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{self.protocol}", **(remote_gateway or {})}, controlled=True)
        self.models = ["route-" + ep for ep in self.endpoints] + ["rank", "alternate"]
        self.key = issue_model_key(self.control, self.admin, self.models, wait_for_gateway=False)
        for gateway in (self.a, self.b):
            wait_for_model_key(gateway, self.key)
        self.view = call(self.control, "GET", "/internal/routing/view", self.token)["targets"]

    def launch(self, stack, module, name, env, controlled=False):
        path = self.root / name
        path.mkdir()
        return stack.enter_context(service(module, {**env, "ZOOWAY_INSTANCE_ID": name,
            "ZOOWAY_METRICS_TOKEN": self.metrics_token, "ZOOWAY_NODE_SAMPLE_INTERVAL": "1s",
            "ZOOWAY_LOG_DIR": str(path / "jsonl")}, path, real_catalog=True, controlled_shutdown=controlled))

    def put(self, path, body):
        return call(self.control, "PUT", "/admin/" + path, self.admin, body, expect=204)

    def setup_catalog(self):
        self.put("catalog/vendors/test", {"name": "Fixture"})
        self.put("catalog/models/native", {"vendorId": "test", "displayName": "Fixture", "category": "chat"})
        for ep in self.endpoints:
            provider = "invalid" if ep == "alias" else ep
            if ep != "alias":
                self.put("catalog/providers/" + provider, {"name": provider, "apiKeyEnv": "MOCK_ROUTING_KEY",
                         "baseUrl": f"http://{HOST}:{self.mock.server_port}/{provider}"})
            self.put("catalog/endpoints/" + ep, {"modelId": "native", "providerId": provider, "protocols": ["openai-chat"]})
            self.publish("route-" + ep, [ep])
        self.publish("rank", ["reserve", "fast", "slow"])
        self.publish("alternate", ["invalid", "reserve"])
        self.put("outbound/providers/denied", {"forbiddenRules": [
            {"cause": "PERMISSION", "code": "MODEL_ENTITLEMENT_SUSPENDED", "messagePrefix": "fixture refusal"}]})

    def publish(self, name, endpoints):
        self.put("catalog/publications/" + name, {"modelId": "native", "endpoints": [{"endpointId": ep} for ep in endpoints]})

    def send(self, port, model, tag, expected=200, stream=False):
        body = {"model": model, "stream": stream, "messages": [{"role": "user", "content": tag}]}
        with post(port, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + self.key}) as res:
            data = res.read()
            assert res.status == expected, (model, tag, res.status, data[:400])
            assert not res.getheader("X-Gateway-Channel-Outcome") and not res.getheader("X-Gateway-Probe-Id")
            return data if stream else json.loads(data)

    def state(self, endpoint, credential=False):
        scope = self.view[endpoint]["credentialScope" if credential else "endpointScope"]
        return self.query("SELECT json_build_object('reason',reason,'epoch',epoch,'token',probe_token,"
                          "'until',extract(epoch FROM cooldown_until),'lease',extract(epoch FROM lease_until),"
                          "'samples',server_samples,'stamp',last_update_time) FROM routing_channel_health "
                          f"WHERE scope='{scope}' AND NOT deleted")

    def row(self, ep, credential=False):
        return json.loads(self.state(ep, credential) or "{}")

    def cooling(self, ep, reason, credential=False):
        return wait_for(lambda: self.row(ep, credential), lambda s: s.get("reason") == reason, reason)

    def seen(self, tag):
        return [ep for message, ep in self.mock.calls if message == tag]

    def wait_calls(self, tag, count=1):
        return wait_for(lambda: self.seen(tag), lambda result: len(result) >= count, tag)

    def endpoint_connections(self):
        resource = "provider-concurrency/chat-connections"
        self.put(resource, {"total": 1, "basePercent": 0, "endpoints": ["reserve"]})
        cutoff = self.query("SELECT extract(epoch FROM clock_timestamp())")
        wait_for(lambda: self.query("SELECT count(DISTINCT pod_id) FROM provider_concurrency_pod WHERE NOT deleted AND "
                                    f"extract(epoch FROM last_update_time)>{cutoff}+0.6"),
                 lambda count: count == "2", "both gateways see the endpoint limit")

        def check_full(tag):
            self.send(self.b, "route-reserve", tag, expected=503)
            assert self.seen(tag) == [], "a full endpoint received another POST"
            backup = self.send(self.b, "rank", tag + "-backup")
            assert backup["id"] == "fast" and self.seen(tag + "-backup") == ["fast"]

        # A non-streaming POST occupies the endpoint while it is still waiting for response headers.
        gate = self.mock.gates["pending-json"] = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as worker:
            pending = worker.submit(self.send, self.a, "route-reserve", "pending-json")
            try:
                assert self.wait_calls("pending-json") == ["reserve"]
                check_full("during-json")
            finally:
                gate.set()
            assert pending.result()["id"] == "reserve"
        in_flight = "zooway_gateway_provider_in_flight"
        wait_for(lambda: scrape(self, self.a)[in_flight], lambda active: active == 0,
                 "Gateway finishes the JSON execution and returns its slot")

        # Disconnect after the first event. The original provider request still owns its slot.
        tail = self.mock.tails["pending-sse"] = threading.Event()
        body = {"model": "route-reserve", "stream": True, "messages": [{"role": "user", "content": "pending-sse"}]}
        try:
            with post(self.a, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + self.key}) as response:
                assert response.status == 200, (response.status, response.getheader("X-Request-Id"), response.read())
                first = response.readline()
                assert first.startswith(b"data:"), first
                check_full("during-sse")
            assert scrape(self, self.a)[in_flight] == 1
            check_full("after-client-close")
        finally:
            tail.set()
        wait_for(lambda: self.raw_chat(self.b, "route-reserve", "after-provider-end"),
                 lambda status: status == 200, "the other Gateway can reclaim the completed request's slot")
        assert self.seen("pending-sse") == ["reserve"] and self.seen("after-provider-end") == ["reserve"]
        call(self.control, "DELETE", "/admin/" + resource, self.admin, expect=204)
        self.stats["endpointConnections"] = {"limit": 1, "fullStatus": 503, "backup": "fast", "releasedAfterProviderEnd": True}

    def classifications(self):
        call(self.b, "PUT", "/admin/alerts/channels", self.admin,
             {"id": "oncall", "kind": "webhook", "name": "On call", "target": f"http://{HOST}:{self.mock.server_port}/alert-webhook"})
        for reason in ("credential", "billing", "permission"):
            self.put("alerts/rules/rule-provider-" + reason, {"enabled": True, "channelIds": ["oncall"], "severity": "danger"})
        tag = "neutral"
        for status, code in [(400, "bad_parameter"), (422, "invalid_request"), (403, "content_policy_violation"), (403, "unspecified")]:
            self.mock.errors["denied"] = status, code, None
            for port in (self.a, self.b):
                self.send(port, "route-denied", tag, status)
        assert self.seen(tag) == ["denied"] * 8
        assert not self.row("denied").get("reason")
        for ep, status, code, reason, shared in [
            ("invalid", 401, "invalid_api_key", "CREDENTIAL", True), ("debt", 402, "balance", "BILLING", True),
            ("denied", 403, "model_entitlement_suspended", "PERMISSION", False), ("limit", 429, "too_many_requests", "RATE_LIMIT", False)]:
            self.mock.errors[ep] = status, code, "9" if ep == "limit" else None
            at = time.time()
            self.send(self.a, "route-" + ep, ep, status)
            state = self.cooling(ep, reason, shared)
            if ep == "limit":
                wait_for(lambda: scrape(self,self.b)["zooway_gateway_channel_cooling"], lambda n:n>=1, "peer cooling gauge")
                assert state["until"] >= at + 8.5, state
            time.sleep(.45)
            self.send(self.b, "route-" + ep, "blocked-" + ep, 503)
            assert not self.seen("blocked-" + ep)
        self.send(self.b, "route-alias", "shared-credential", 503)
        assert not self.seen("shared-credential")
        assert self.send(self.b, "alternate", "other-provider")["id"] == "reserve"
        self.stats["neutralForwarded"] = len(self.seen(tag))
        self.stats["classified"] = ["CREDENTIAL", "BILLING", "PERMISSION", "RATE_LIMIT"]
        wait_for(lambda: len(self.mock.alerts), lambda n: n >= 3, "three categorized on-call notifications")
        messages = [alert["summary"] for alert in self.mock.alerts]
        assert len(messages) == 3 and all(any(ep in msg for msg in messages) for ep in ("invalid", "debt", "denied")), messages
        assert self.query("SELECT count(*) FROM alert_delivery WHERE rule_id LIKE 'rule-provider-%' AND NOT deleted") == "3"
        self.stats["channelAlerts"] = {"delivered": 3, "custom403": "PERMISSION"}

    def rotate_credential(self):
        path = "/admin/catalog/channel-health/invalid/credential-rotated"
        call(self.control, "POST", path, self.admin, {"expectedEpoch": 0}, expect=204)
        call(self.control, "POST", path, self.admin, {"expectedEpoch": 0}, expect=409)
        old = {"scope": self.view["alias"]["credentialScope"], "epoch": 0, "cause": "CREDENTIAL",
               "sample": str(uuid.uuid4()), "atMs": int(1000*time.time()), "retryAtMs": 0}
        call(self.control, "POST", "/internal/routing/faults", self.token, [old])
        new = self.row("alias", True)
        assert new["epoch"] == 1 and new["reason"] == "CREDENTIAL_ROTATED", new
        del self.mock.errors["invalid"]
        time.sleep(max(0, new["until"] - time.time() + .15))
        assert self.send(self.b, "route-alias", "validate-new-key")["id"] == "invalid"
        wait_for(lambda: self.row("invalid", True), lambda r: r.get("epoch") == 2 and r["reason"] == "", "new credential confirmed")
        self.stats["rotatedCredential"] = "old epoch ignored; alias probe restored shared key"

    def server_window(self):
        self.mock.errors["sick"] = 503, "overloaded", None
        self.send(self.a, "route-sick", "first-503", 503)
        wait_for(lambda: self.row("sick"), lambda r: len(r.get("samples", {})) == 1, "first 503 sample")
        self.send(self.b, "route-sick", "second-503", 503)
        wait_for(lambda: self.row("sick"), lambda r: len(r.get("samples", {})) == 2 and r["reason"] == "", "two samples across nodes")
        self.send(self.a, "route-sick", "third-503", 503)
        self.cooling("sick", "SERVER")
        self.stats["serverWindow"] = "2 nodes, 3 distinct attempts"

    def storm(self):
        self.mock.errors["storm"] = 429, "overloaded", "12"
        tag = "in-flight-burst"
        gate = self.mock.gates[tag] = threading.Event()
        since = time.time()
        # All these calls passed a healthy snapshot before the first provider error. Give
        # both nodes an opportunity to report and measure committed PG transitions, not HTTP count.
        def committed_changes():
            return int(self.query("SELECT n_tup_upd FROM pg_stat_user_tables WHERE relname='routing_channel_health'"))
        time.sleep(1.2)  # PostgreSQL publishes cumulative stats asynchronously.
        before = committed_changes()
        with ThreadPoolExecutor(max_workers=32) as workers:
            futures = [workers.submit(self.raw_chat, (self.a,self.b)[i % 2], "route-storm", tag) for i in range(32)]
            try:
                self.wait_calls(tag, 32)
            finally:
                gate.set()
            assert [f.result() for f in futures] == [429] * 32
        state = self.cooling("storm", "RATE_LIMIT")
        time.sleep(1.3)
        state = self.row("storm")
        updates = committed_changes() - before
        assert 1 <= updates < 8 and state["until"] >= since + 12, (updates, state)
        scope = self.view["storm"]["endpointScope"]
        def report(until):
            fault = {"scope": scope, "epoch": 0, "cause": "RATE_LIMIT", "sample": str(uuid.uuid4()),
                     "atMs": int(1000*since), "retryAtMs": until}
            call(self.control, "POST", "/internal/routing/faults", self.token, [fault])
        longer = int(state["until"] * 1000) + 4000
        report(longer)
        extended = self.row("storm")
        report(longer)
        report(0)
        final = self.row("storm")
        assert final["until"] * 1000 >= longer and final["stamp"] == extended["stamp"], (state,extended,final)
        self.stats["storm"] = {"upstreamFaults": len(self.seen(tag)), "databaseUpdates": updates, "duplicateOrShorterUpdates": 0}

    def probe_race(self):
        state = self.cooling("sick", "SERVER")
        self.mock.errors.pop("sick")
        time.sleep(max(0, state["until"] - time.time() + .15))
        tag = "half-open"
        gate = self.mock.gates[tag] = threading.Event()
        wait_for(lambda: scrape(self,self.b)["zooway_gateway_channel_half_open"], lambda n:n>=1, "peer half-open gauge")
        with ThreadPoolExecutor(max_workers=24) as workers:
            body = lambda i: self.raw_chat((self.a, self.b)[i % 2], "route-sick", tag)
            futures = [workers.submit(body, i) for i in range(24)]
            try:
                self.wait_calls(tag)
                wait_for(lambda: sum(f.done() for f in futures), lambda done: done == 23, "23 rejected competitors", 4)
                assert self.seen(tag) == ["sick"]
                for port in (self.a,self.b):
                    wait_for(lambda: scrape(self,port)["zooway_gateway_channel_probing"], lambda n:n==1, "shared probe gauge")
            finally:
                gate.set()
            statuses = Counter(f.result() for f in futures)
        assert statuses == {200: 1, 503: 23}, statuses
        wait_for(lambda: self.row("sick"), lambda s: s.get("epoch") == 1 and not s["reason"], "confirmed probe")
        self.stats["halfOpen"] = dict(statuses)
        for port in (self.a, self.b):
            wait_for(lambda: self.raw_chat(port, "route-sick", "healthy"), lambda s: s == 200, "healthy view")

    def raw_chat(self, port, model, tag, stream=False):
        with post(port, "/gateway/v1/chat/completions", {"model": model, "stream": stream,
                  "messages": [{"role": "user", "content": tag}]}, {"Authorization": "Bearer " + self.key}) as res:
            res.read()
            return res.status

    def weighted(self):
        for ep, delay in [("fast", .005), ("slow", .2)]:
            self.mock.delays[ep] = delay
            for i in range(4):
                self.send(self.a, "route-" + ep, "measure", stream=True)
        team = self.query("SELECT id FROM account_team WHERE NOT deleted ORDER BY create_time DESC LIMIT 1")
        path = "accounts/business-pools/" + str(uuid.uuid4())
        members = {"fast": {"priority": 0, "weight": 1}, "slow": {"priority": 0, "weight": 1},
                   "reserve": {"priority": 5, "weight": 100}}
        self.put(path, {"publicModel": "rank", "api": "openai-chat", "endpoints": list(members),
                        "routing": {"members": members, "ttft": 3, "price": 0, "busy": 0}})
        # The existing management form submits only its displayed fields. Saving it must preserve the ranking policy.
        self.put(path, {"publicModel": "rank", "api": "openai-chat", "endpoints": list(members)})
        def measurements():
            return call(self.control, "POST", "/internal/routing/metrics", self.token,
                        {"teamId": team, "model": "rank", "api": "chat/completions", "endpoints": ["fast", "slow"], "price": False, "ttft": True, "busy": False})["endpoints"]
        values = wait_for(measurements, lambda v: all(v[ep]["ttft"] is not None for ep in ("fast","slow")), "real SSE TTFT")
        assert values["fast"]["ttft"] + 80 < values["slow"]["ttft"], values
        time.sleep(.7)
        with ThreadPoolExecutor(max_workers=6) as workers:
            list(workers.map(lambda i: self.send((self.a,self.b)[i % 2], "rank", "ranked", stream=True), range(60)))
        distribution = Counter(self.seen("ranked"))
        assert distribution["reserve"] == 0 and distribution["fast"] >= 40, distribution
        self.stats["ttftMs"] = {ep: m["ttft"] for ep,m in values.items()}
        self.stats["weighted"] = dict(distribution)
        self.mock.delays.update(fast=.23, slow=.005)
        with ThreadPoolExecutor(max_workers=4) as workers:
            list(workers.map(lambda i: self.send((self.a,self.b)[i % 2], "route-" + ("slow","fast")[i % 2],
                                                 "changed-latency", stream=True), range(32)))
        wait_for(measurements, lambda r: r["slow"]["ttft"] + 80 < r["fast"]["ttft"], "reversed TTFT")
        time.sleep(.6)
        with ThreadPoolExecutor(max_workers=6) as workers:
            list(workers.map(lambda i: self.send((self.a,self.b)[i % 2], "rank", "reranked", stream=True), range(48)))
        after = Counter(self.seen("reranked"))
        assert after["reserve"] == 0 and after["slow"] >= 32, after
        self.stats["afterLatencyReversal"] = dict(after)
        self.put(path, {"publicModel": "rank", "api": "openai-chat", "endpoints": ["slow", "reserve"]})
        saved = next(row for row in call(self.a, "GET", "/admin/accounts/business-pools", self.admin) if row["publicModel"] == "rank")
        assert set(saved["routing"]["members"]) == {"slow", "reserve"}
        call(self.a, "DELETE", "/admin/" + path + "/routing", self.admin, expect=204)
        saved = next(row for row in call(self.a, "GET", "/admin/accounts/business-pools", self.admin) if row["publicModel"] == "rank")
        assert not saved.get("routing")

    def price_and_load(self):
        team = self.query("SELECT id FROM account_team WHERE NOT deleted ORDER BY create_time DESC LIMIT 1")
        def pricing(path, payload):
            call(self.control, "POST", "/admin/pricing/" + path, self.admin, payload, expect=201)
        for ep, scale in [("fast", 1), ("slow", 4)]:
            pricing("cards?id=" + ep, {"currency": "CNY", "multiplier": "2", "rates": {"cacheMiss": str(2*scale), "output": str(3*scale)}})
            pricing("endpoints?id=" + ep + "&purpose=SALE", {"mode": "CARD", "cardId": ep})
            self.put("provider-concurrency/" + ep, {"total": 4, "endpoints": [ep], "basePercent": 100})
        pricing("groups?id=signed", {"discount": "0.2"})
        pricing("teams?id=" + team, {"groupId": "signed"})
        pricing("models?id=rank", {"rules": [{"id": "sale", "mode": "ENDPOINT_LIST"}]})
        def metrics():
            return call(self.control, "POST", "/internal/routing/metrics", self.token,
                {"teamId": team, "model": "rank", "api": "chat/completions", "endpoints": ["fast","slow"],
                 "ttft": False, "price": True, "busy": True})["endpoints"]
        values = wait_for(metrics, lambda r: r["slow"]["busy"] is not None, "reported provider occupancy")
        assert [values[ep]["price"] for ep in ("fast","slow")] == [2,8], values
        for ep, card in [("fast", "slow"), ("slow", "fast")]:
            pricing("endpoints?id=" + ep + "&purpose=PURCHASE", {"mode": "CARD", "cardId": card})
        costs = call(self.control, "POST", "/internal/routing/metrics", self.token, {"teamId": team, "model": "rank",
                     "api": "chat/completions", "endpoints": ["fast", "slow"], "price": True, "ttft": False,
                     "busy": False, "priceBasis": "PURCHASE"})["endpoints"]
        assert [costs[ep]["price"] for ep in ("fast", "slow")] == [40, 10], costs
        # The Control price read sees a newly saved limit immediately; the holders acquire from
        # asynchronously refreshed Gateway shares. Wait for both Pods to fetch this allocation first.
        cutoff = self.query("SELECT extract(epoch FROM clock_timestamp())")
        def refreshed():
            return self.query("SELECT count(DISTINCT pod_id) FROM provider_concurrency_pod WHERE NOT deleted AND "
                              f"extract(epoch FROM last_update_time) > {cutoff} + 0.6")
        wait_for(refreshed, lambda n: n == "2", "both Gateway share refreshes")
        tag = "held-for-occupancy"
        gate = self.mock.tails[tag] = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as worker:
            held = worker.submit(self.send, self.b, "route-slow", tag, 200, True)
            try:
                self.wait_calls(tag)
                values = wait_for(metrics, lambda r: r["slow"]["busy"] == .25, "other node's live slot")
                assert values["fast"]["busy"] == 0, values
            finally:
                gate.set()
            held.result()
        self.stats["teamPrices"] = {ep:m["price"] for ep,m in values.items()}
        self.stats["globalOccupancy"] = {ep:m["busy"] for ep,m in values.items()}

    def crashed_lease(self):
        self.mock.errors["crash"] = 403, "permission_denied", None
        self.send(self.a, "route-crash", "isolate", 403)
        state = self.cooling("crash", "PERMISSION")
        del self.mock.errors["crash"]
        time.sleep(max(0, state["until"] - time.time() + .2))
        tag = "lost-owner"
        tail = self.mock.tails[tag] = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as workers:
            old = workers.submit(self.raw_chat, self.b, "route-crash", tag, True)
            try:
                self.wait_calls(tag)
                owner = self.row("crash")
                assert owner["token"] and owner["lease"] > time.time()
                self.b_process.kill()
                self.b_process.wait(5)
                self.send(self.a, "route-crash", "before-ttl", 503)
                assert not self.seen("before-ttl")
                time.sleep(max(0, owner["lease"] - time.time() + .25))
                gate = self.mock.tails["replacement"] = threading.Event()
                # A late owner cannot close the replacement token. Hold the new SSE open through this check.
                with ThreadPoolExecutor(max_workers=1) as replacement:
                    future = replacement.submit(self.raw_chat, self.a, "route-crash", "replacement", True)
                    try:
                        self.wait_calls("replacement")
                        new = self.row("crash")
                        assert new["token"] and new["token"] != owner["token"]
                        call(self.control, "POST", "/internal/routing/complete/" + owner["token"], self.token)
                        assert self.row("crash")["token"] == new["token"]
                    finally:
                        gate.set()
                    assert future.result() == 200
            finally:
                tail.set()
                try:
                    old.result()
                except (http.client.HTTPException, OSError):
                    pass
        wait_for(lambda: self.row("crash"), lambda r: r.get("epoch") == 1 and r["reason"] == "", "SSE terminal receipt")
        token = uuid.UUID(new["token"])
        confirmed = self.query(f"""SELECT count(*) FROM billing_evidence WHERE event='attempt_finished'
            AND payload->>'channelProbeId'='{token}' AND payload->>'channelCompleted'='true'""")
        assert confirmed == "1", (token, confirmed)
        self.stats["ownerCrash"] = "single replacement after expiry; stale completion rejected"


def mixed_request(api, public, tag, stream):
    if api == "google-gemini":
        action = "streamGenerateContent?alt=sse" if stream else "generateContent"
        body = {"contents": [{"role": "user", "parts": [{"text": tag}]}]}
        return f"/gateway/v1beta/models/{public}:{action}", body, {"generationConfig": {"maxOutputTokens": 4097}}
    if api == "openai-responses":
        body = {"model": public, "input": tag, "store": False, "stream": stream}
        return "/gateway/v1/responses", body, {"max_output_tokens": 4097}
    body = {"model": public, "stream": stream, "messages": [{"role": "user", "content": tag}]}
    if api == "anthropic-messages":
        return "/gateway/v1/messages", {**body, "max_tokens": 4096}, {"max_tokens": 4097}
    return "/gateway/v1/chat/completions", body, {"max_tokens": 4097}


def check_mixed_reply(api, raw, public, backup, stream):
    assert backup.encode() in raw and b"mixed-small" not in raw and b"mixed-large" not in raw, raw[:300]
    if not stream:
        assert json.loads(raw)["modelVersion" if api == "google-gemini" else "model"] == public, raw[:300]
        return
    frames = [json.loads(line[5:]) for line in raw.splitlines() if line.startswith(b"data:") and b"[DONE]" not in line]
    if api == "google-gemini":
        assert frames[-1]["usageMetadata"]["totalTokenCount"] == 3 and all(row["modelVersion"] == public for row in frames)
    elif api == "openai-responses":
        assert frames[0]["type"] == "response.created" and frames[-1]["type"] == "response.completed"
        assert frames[0]["response"]["model"] == frames[-1]["response"]["model"] == public
    elif api == "anthropic-messages":
        assert frames[0]["type"] == "message_start" and frames[-1]["type"] == "message_stop"
        assert frames[0]["message"]["model"] == public
    else:
        assert b"[DONE]" in raw and frames[0]["model"] == public, raw[:300]


def mixed_call(cluster, port, key, api, public, primary, backup, stream):
    tag = primary + "-text"
    path, body, oversize = mixed_request(api, public, tag, stream)
    call(port, "POST", path, key, {**body, **oversize}, expect=400)
    assert not cluster.seen(tag)
    cluster.mock.errors[primary] = 429, "rate_limit", None
    try:
        with post(port, path, body, {"Authorization": "Bearer " + key}) as reply:
            raw = reply.read()
            assert reply.status == 200, (api, reply.status, raw[:300])
            request = str(uuid.UUID(reply.getheader("X-Request-Id")))
    finally:
        cluster.mock.errors.pop(primary, None)
    check_mixed_reply(api, raw, public, backup, stream)
    observed = cluster.mock.mixed_calls[tag]
    assert observed == [(primary, "mixed-large", 4096, api), (backup, "mixed-small", 4096, api)], observed
    return request


def mixed_models(cluster):
    """Separate primary credentials keep one protocol's 429 cooldown from skipping another protocol's first attempt."""
    public, backup = "mixed-alias", "mixed-backup"
    apis = ("openai-chat", "openai-responses", "anthropic-messages", "google-gemini")
    routes = {}
    for mode, port in [("embedded", cluster.a), ("remote", cluster.b)]:
        for stream, encoding in [(False, "json"), (True, "sse")]:
            routes[mode, port, stream] = {api: f"mixed-{mode}-{encoding}-{api}" for api in apis}
    primaries = {primary: [api] for route in routes.values() for api, primary in route.items()}
    department_primary = "mixed-department-openai-chat"
    primaries[department_primary] = ["openai-chat"]
    endpoints = {**primaries, backup: list(apis)}
    for model, context, output in [("mixed-large", 131072, 8192), ("mixed-small", 32768, 4096)]:
        cluster.put("catalog/models/" + model, {"vendorId": "test", "displayName": model, "category": "chat",
                    "contextWindow": context, "maxOutputTokens": output, "inputModalities": ["text"], "outputModalities": ["text"]})
    for ep, protocols in endpoints.items():
        cluster.put("catalog/providers/" + ep, {"name": ep, "apiKeyEnv": "MOCK_ROUTING_KEY",
                    "baseUrl": f"http://{HOST}:{cluster.mock.server_port}/{ep}"})
        cluster.put("catalog/endpoints/" + ep, {"modelId": "mixed-small" if ep == backup else "mixed-large",
                    "providerId": ep, "protocols": protocols, "requestStreamUsage": True})
    for ep, protocols in endpoints.items():
        wait_for(lambda: call(cluster.control, "GET", "/admin/catalog/endpoints/" + ep, cluster.admin),
                 lambda row: set(row["approvedProtocols"]) == set(protocols), "native approval for " + ep)
    previous = call(cluster.control, "GET", "/admin/catalog/chat-failover", cluster.admin)
    cluster.put("catalog/chat-failover", {"defaultStatuses": previous["defaultStatuses"],
                "endpointStatuses": {**previous["endpointStatuses"], **{ep: [429] for ep in primaries}}})

    def publish(route, foreign_first=False):
        ordered = [*route.values(), backup]
        draft = {"modelId": "mixed-large", "allowMixedModels": True,
                 "endpoints": [{"endpointId": ep} for ep in ordered],
                 "apiEndpoints": {api: [backup, primary] if foreign_first else [primary, backup] for api, primary in route.items()}}
        url = "/admin/v1/api/catalog/"
        preview = call(cluster.a, "POST", url + "publication-preview/" + public, cluster.admin, draft)
        assert set(preview["mixedRoutes"]) == set(apis)
        for common in preview["mixedRoutes"].values():
            assert (common["contextWindow"], common["maxOutputTokens"]) == (32768, 4096)
        assert [row["modelId"] for row in preview["endpoints"]] == ["mixed-large"] * len(route) + ["mixed-small"]
        assert not any(row["publicQuote"] for row in preview["endpoints"])
        target = url + "publications/" + public + "?expectedRevision=" + str(preview["catalogRevision"])
        call(cluster.b, "PUT", target, cluster.admin, draft, expect=204)
        call(cluster.a, "PUT", target, cluster.admin, draft, expect=409)
        return wait_catalog(cluster)["revision"]

    def price(resource, body):
        call(cluster.control, "POST", "/admin/pricing/" + resource, cluster.admin, body, expect=201)

    initial = routes["embedded", cluster.a, False]
    publish(initial, foreign_first=True)
    team, session, _ = team_account(cluster, public)
    for card, unit, output in [("mixed-low", "1", "2"), ("mixed-cost", "2", "3"), ("mixed-sale", "4", "8")]:
        price("cards?id=" + card, {"currency": "CNY", "rates": {"cacheHit": unit, "cacheMiss": unit, "output": output}})
    for ep in endpoints:
        for purpose, card in [("PURCHASE", "mixed-cost"), ("SALE", "mixed-sale")]:
            price(f"endpoints?id={ep}&purpose={purpose}", {"mode": "CARD", "cardId": card if ep == backup else "mixed-low"})
    price("models?id=" + public, {"rules": [{"id": "mixed", "mode": "ENDPOINT_LIST"}]})
    wallet = "billing/wallets/" + team
    cluster.put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
    cluster.put(wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": "2", "reason": "fixture"})
    path = "/gateway/v1/chat/completions"
    call(cluster.a, "POST", path, cluster.key,
         {"model": public, "messages": [{"role": "user", "content": "mixed-unauthorized"}]}, expect=403)
    assert not cluster.seen("mixed-unauthorized")
    # A newly issued key fences independent account refreshes after each wallet or publication edit.
    def current_key(port, name):
        key = call(cluster.control, "POST", "/portal/v1/api/account/keys", session,
                   {"teamId": team, "name": name, "retryEnabled": True}, expect=201)["apiKey"]
        wait_for_model_key(port, key, [public])
        return key

    # The alternate model is first. A tool declaration must keep the entire request on the primary model.
    tool = {"type": "function", "function": {"name": "ping", "parameters": {"type": "object"}}}
    call(cluster.a, "POST", path, current_key(cluster.a, "mixed-tool"), {"model": public, "max_tokens": 32, "tools": [tool],
         "messages": [{"role": "user", "content": "mixed-tool"}]})
    anchor = initial["openai-chat"]
    assert cluster.mock.mixed_calls["mixed-tool"] == [(anchor, "mixed-large", 32, "openai-chat")]
    reports = []
    for (mode, port, stream), route in routes.items():
        version = publish(route)
        key = current_key(port, route["openai-chat"])
        for api, primary in route.items():
            request = mixed_call(cluster, port, key, api, public, primary, backup, stream)
            mixed_settlement(cluster, request, version, primary, backup, team, public, api)
            reports.append({"mode": mode, "api": api, "stream": stream, "requestId": request,
                            "attempts": 2, "debited": "0.000016", "currency": "CNY"})
    incomplete = {"model": public, "stream": True, "messages": [{"role": "user", "content": "mixed-incomplete"}]}
    with post(cluster.b, path, incomplete, {"Authorization": "Bearer " + current_key(cluster.b, "mixed-incomplete")}) as reply:
        assert reply.status == 200 and b"[DONE]" in reply.read()
        request = str(uuid.UUID(reply.getheader("X-Request-Id")))
    wait_for(lambda: cluster.query(f"SELECT sale_status FROM billing_request WHERE request_id='{request}'"),
             lambda state: state == "missing_usage", "incomplete cache usage must remain unpriced")
    assert cluster.query(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}' AND kind='sale'") == "0"
    # Retain the commercial sale rule. The same employee and alias now use a department key.
    publish({**initial, "openai-chat": department_primary})
    mixed_department(cluster, session, public, department_primary, backup)
    cluster.put("catalog/publications/" + public, {"endpoints": [{"endpointId": anchor}],
                "apiEndpoints": {"openai-chat": [anchor]}, "allowMixedModels": False})
    reverted = next(row for row in wait_catalog(cluster)["publications"] if row["publicModel"] == public)
    assert not reverted.get("mixedRoutes") and reverted["endpointIds"] == [anchor]
    cluster.put("catalog/chat-failover", previous)
    cluster.stats["mixedModels"] = reports
    cluster.stats["mixedSafety"] = {"tools": "primary only", "incompleteUsage": "unpriced", "rollback": "primary only"}


def mixed_department(cluster, session, public, primary, backup):
    portal = "/portal/v1/api/account"
    preset = "/admin/v1/api/settings/site/preset"
    teams = "/admin/v1/api/accounts/teams"
    previous = call(cluster.a, "GET", preset, cluster.admin)
    try:
        call(cluster.a, "PUT", preset, cluster.admin, {"sitePreset": "internal"})
        team = call(cluster.b, "POST", teams, cluster.admin, {"name": "R&D", "internalUse": True})["id"]
    finally:
        call(cluster.a, "PUT", preset, cluster.admin, previous)
    user = call(cluster.b, "GET", portal + "/me", session)["id"]
    call(cluster.a, "PUT", f"{teams}/{team}/members/{user}", cluster.admin)
    call(cluster.a, "PUT", f"{teams}/{team}/models", cluster.admin, {"models": [public]})
    key = call(cluster.b, "POST", portal + "/keys", session, {
        "teamId": team, "name": "department", "retryEnabled": True,
    }, expect=201)["apiKey"]
    wait_for_model_key(cluster.b, key, [public])
    request = mixed_call(cluster, cluster.b, key, "openai-chat", public, primary, backup, True)
    path = f"{portal}/teams/{team}/billing/requests/{request}"
    bill = wait_for(lambda: call(cluster.a, "GET", path, session),
                    lambda row: row.get("ready") and row.get("saleStatus") == "not_billable", "mixed department usage")
    assert bill["delivered"] and bill["publicModel"] == public and int(bill["outputTokens"]) == 1
    assert bill["holdState"] == "none" and bill["saleAmount"] == "-1" and "purchaseAmount" not in bill
    assert cluster.query(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}'") == "0"
    mixed_purchases(cluster, request, primary, backup, public)
    cluster.stats["mixedDepartment"] = {"attempts": 2, "purchase": "0.000007", "currency": "CNY", "debited": False}


def mixed_settlement(cluster, request, version, primary, backup, team, public, api):
    # Compare NUMERIC in PostgreSQL. The explicit 429 has no usage, the delivered attempt has 2 input + 1 output.
    row = f"FROM billing_request WHERE request_id='{request}'"
    wait_for(lambda: cluster.query("SELECT hold_state " + row), lambda state: state == "settled", "one mixed-model debit")
    assert cluster.query(f"""SELECT count(*) {row} AND hold_catalog_revision={version} AND hold_max_output_tokens=4096
        AND hold_amount*1000000=hold_max_input_tokens*4+4096*8 AND hold_team_id='{team}' AND public_model='{public}'
        AND hold_api='{api}' AND sale_status='priced' AND sale_currency='CNY' AND sale_amount=0.000016
        AND hold_endpoints=ARRAY['{primary}','{backup}']""") == "1"
    mixed_purchases(cluster, request, primary, backup, public)
    assert cluster.query(f"""SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}' AND team_id='{team}'
        AND kind='sale' AND amount=-0.000016""") == "1"


def mixed_purchases(cluster, request, primary, backup, public):
    assert cluster.query(f"""SELECT count(*) FROM billing_attempt a JOIN billing_request r ON r.request_id=a.request_id
        WHERE a.request_id='{request}' AND a.public_model='{public}' AND a.purchase_status='priced' AND (
            (a.endpoint_id='{primary}' AND a.purchase_amount=0 AND a.attempt_id<>r.delivered_attempt_id)
            OR (a.endpoint_id='{backup}' AND a.purchase_currency='CNY' AND a.purchase_amount=0.000007
                AND a.cache_hit=1 AND a.cache_miss=1 AND a.output_tokens=1 AND a.attempt_id=r.delivered_attempt_id))""") == "2"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--verify-retention", action="store_true")
    parser.add_argument("--capabilities-only", action="store_true", help="Exercise native probes, tenant routes and stream affinity")
    parser.add_argument("--endpoint-connections-only", action="store_true", help="Exercise the per-endpoint chat limit across two gateways")
    parser.add_argument("--operator-access-only", action="store_true", help="Exercise named operator provisioning, cross-use and diagnostic billing")
    parser.add_argument("--ttft-only", action="store_true", help="Reverse the two suppliers' measured SSE latency and check both Gateways' selections")
    parser.add_argument("--mixed-models-only", action="store_true", help="Exercise cross-model JSON and SSE failover for prepaid teams and internal departments")
    args = parser.parse_args()
    root = ROOT / "logs" / "channel-routing" / (time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6])
    root.mkdir(parents=True)
    print("Artifacts:", root, flush=True)
    try:
        with postgres(retain_on_failure=root) as (db, container, docker), supplier(root) as mock, ExitStack() as services:
            def query(sql):
                return docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)
            cluster = Cluster(root, services, db, query, mock)
            cluster.stats["flyway"] = query("SELECT version||':'||checksum FROM flyway_schema_history WHERE success ORDER BY installed_rank")
            if args.verify_retention:
                cluster.send(cluster.a, "route-fast", "retention-proof")
                cluster.send(cluster.b, "route-slow", "retention-proof")
                raise AssertionError("intentional failure to verify artifact retention")
            if args.capabilities_only or args.endpoint_connections_only or args.operator_access_only or args.ttft_only or args.mixed_models_only:
                if args.mixed_models_only:
                    mixed_models(cluster)
                if args.operator_access_only:
                    operator_access_checks(cluster, db)
                if args.endpoint_connections_only:
                    cluster.endpoint_connections()
                if args.capabilities_only:
                    routing_capabilities(cluster)
                if args.ttft_only:
                    cluster.weighted()
                (root / "result.json").write_text(json.dumps(cluster.stats, indent=2), encoding="utf-8")
                assert not mock.leaked.is_set()
                return
            check_import(cluster)
            business_metrics(cluster)
            for step in (cluster.endpoint_connections, cluster.classifications, cluster.rotate_credential, cluster.server_window, cluster.probe_race, cluster.storm, cluster.weighted, cluster.price_and_load):
                step()
                print(step.__name__, "passed", flush=True)
                (root / "result.json").write_text(json.dumps(cluster.stats, indent=2), encoding="utf-8")
            routing_capabilities(cluster)
            mixed_models(cluster)
            cluster.crashed_lease()
            (root / "result.json").write_text(json.dumps(cluster.stats, indent=2), encoding="utf-8")
            assert not mock.leaked.is_set()
    except BaseException:
        (root / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
        raise


if __name__ == "__main__":
    main()
