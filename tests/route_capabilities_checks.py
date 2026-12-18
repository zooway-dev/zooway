"""Two Gateway checks called with the existing channel-routing fixture and its retained PostgreSQL database."""
import json
import secrets
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from accounts_smoke import authorize_fixture_diagnostics, call, confirmed_probe, issue_model_key, wait_for_model_key
from chat_chain_smoke import HOST, post
from local_mode_smoke import wait_for
from runtime_catalog_fixture import request_body


def team_account(cluster, model):
    login = {"login": secrets.token_hex(8), "password": secrets.token_urlsafe(24)}
    user = call(cluster.control, "POST", "/admin/accounts/users", cluster.admin, login, expect=201)["id"]
    team = call(cluster.control, "POST", "/admin/accounts/teams", cluster.admin,
                {"name": login["login"], "billingMode": "POSTPAID"}, expect=201)["id"]
    call(cluster.control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", cluster.admin, {"teamAdmin": True}, expect=204)
    call(cluster.control, "PUT", f"/admin/accounts/teams/{team}/models", cluster.admin, {"models": [model]}, expect=204)
    session = call(cluster.control, "POST", "/portal/v1/api/account/login", body=login)["sessionToken"]
    key = call(cluster.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "routing",
               "retryEnabled": True, "affinityEnabled": True}, expect=201)
    return team, session, key


def wait_catalog(cluster):
    snapshot = call(cluster.control, "GET", "/internal/catalog/snapshot", cluster.token)
    revision = snapshot["revision"]
    paths = (("gateway-a", "gateway"), ("gateway-b", "gateway"), ("protocol", "protocol"))
    def installed(node, app):
        log = (cluster.root / node / (app + ".log")).read_text(encoding="utf-8", errors="replace")
        _, marker, tail = log.rpartition("Loaded Control catalog revision=")
        return bool(marker and tail.split()[0].isdigit() and int(tail.split()[0]) >= revision)
    wait_for(lambda: all(installed(*p) for p in paths), bool, "three services loaded catalog revision " + str(revision))
    return snapshot


def routing_capabilities(cluster):
    native_probes(cluster)
    model, api, business = "feature-route", "openai-chat", "feature-probe"
    for endpoint, provider, support in [("feature-A", "fast", {"tools": False}), ("feature-B", "slow", {})]:
        cluster.put("catalog/endpoints/" + endpoint, {"providerId": provider, "modelId": "native", "protocols": [api],
                    "capabilitySupport": {api: support}})
    cluster.publish(model, ["feature-A", "feature-B"])
    def validated():
        return call(cluster.control, "GET", "/admin/catalog/endpoints/feature-B", cluster.admin)["validationStatus"]
    wait_for(validated, lambda status: status == "passed", "feature endpoint publication")
    pool = str(uuid.uuid4())
    cluster.put("accounts/business-pools/" + pool, {"publicModel": model, "api": api, "businessId": business,
                "endpoints": ["feature-A", "feature-B"]})
    team, session, key = team_account(cluster, model)
    other, other_session, other_key = team_account(cluster, model)
    path = f"/portal/v1/api/account/teams/{team}/business-pools"
    for port in (cluster.a, cluster.b):
        wait_for_model_key(port, key["apiKey"])
    view, = call(cluster.a, "GET", path, session)
    assert view["id"] == pool and view["cacheAffinityRisk"] and set(view["members"]) == {"feature-A", "feature-B"}, view
    call(cluster.b, "GET", path, other_session, expect=403)
    edit = path + "/" + pool + "/members"
    call(cluster.a, "PUT", edit, session, {"members": {"ungranted": {"weight": 1, "priority": 0}}}, expect=400)
    call(cluster.b, "PUT", edit, session, {"members": {"feature-A": {"weight": 1, "priority": 1}}}, expect=204)
    peer_pool, = call(cluster.a, "GET", f"/portal/v1/api/account/teams/{other}/business-pools", other_session)
    assert peer_pool["members"]["feature-A"]["priority"] == 0

    def send(port, auth, tag, tools=False, stream=False):
        body = {"model": model, "stream": stream, "messages": [{"role": "user", "content": tag}]}
        if tools:
            body["tools"] = [{"type": "function", "function": {"name": "ping", "parameters": {"type": "object"}}}]
        return call(port, "POST", "/gateway/v1/chat/completions", auth, body, headers={"X-Business-Id": business})

    for port in (cluster.a, cluster.b):
        wait_for(lambda: send(port, key["apiKey"], "team-pool")["id"], lambda row: row == "slow", "team priority refresh")
        assert send(port, other_key["apiKey"], "tool-filter", tools=True)["id"] == "slow"
    assert "fast" not in cluster.seen("tool-filter")
    # A new affinity key has no previous preference. A receives a retryable refusal and B completes its SSE.
    retry = call(cluster.control, "GET", "/admin/catalog/chat-failover", cluster.admin)
    cluster.put("catalog/chat-failover", {"defaultStatuses": retry["defaultStatuses"],
                "endpointStatuses": {**retry["endpointStatuses"], "feature-A": [503]}})
    wait_catalog(cluster)
    cluster.mock.errors["fast"] = 503, "upstream_down", None
    try:
        assert b"[DONE]" in send(cluster.a, other_key["apiKey"], "sse-learn", stream=True)
    finally:
        cluster.mock.errors.pop("fast", None)
    assert cluster.seen("sse-learn") == ["fast", "slow"], cluster.seen("sse-learn")
    preference = f"/internal/accounts/keys/{other_key['id']}/affinity?model={model}&api={api}&revision=1&businessId={business}"
    winner = wait_for(lambda: call(cluster.control, "GET", preference, cluster.token)["endpointId"],
                      lambda ep: ep == "feature-B", "confirmed upstream and delivered SSE")
    assert send(cluster.b, other_key["apiKey"], "stream-winner")["id"] == "slow"
    incomplete = incomplete_affinity(cluster, other, other_session, model, api, business)
    writers = complete_affinity(cluster, other, other_session, model, api, business)
    cluster.stats["capabilityRouting"] = {"filteredProviders": cluster.seen("tool-filter"), "sseConfirmed": winner,
                                          "streamWriters": writers, "incompleteStreams": incomplete, "teamOverridesIsolated": True}


def complete_affinity(cluster, team, session, model, api, business):
    observed = {}
    for mode, port in (("embedded", cluster.a), ("remote", cluster.b)):
        key = call(cluster.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "completed-" + mode,
                   "retryEnabled": True, "affinityEnabled": True}, expect=201)
        wait_for_model_key(port, key["apiKey"])
        headers = {"Authorization": "Bearer " + key["apiKey"], "X-Business-Id": business}
        body = {"model": model, "stream": True, "messages": [{"role": "user", "content": "completed-" + mode}]}
        with post(port, "/gateway/v1/chat/completions", body, headers) as reply:
            assert reply.status == 200 and b"[DONE]" in reply.read()
            request = str(uuid.UUID(reply.getheader("X-Request-Id")))
        row = wait_for(lambda: cluster.query("SELECT json_build_object('written',g.payload->'streamBodyWritten',"
                        "'finished',p.payload->'channelCompleted','endpoint',p.payload->'endpointId',"
                        "'winner',a.endpoint) FROM billing_evidence g JOIN billing_evidence p ON p.request_id=g.request_id "
                        "AND p.attempt_key=g.payload->>'attemptId' JOIN account_affinity a ON a.key_id=(g.payload->>'keyId')::uuid "
                        f"AND NOT a.deleted WHERE g.request_id='{request}' AND g.event='request_outcome' AND p.event='attempt_finished'"),
                        bool, mode + " network writer and Protocol confirmation")
        fact = json.loads(row)
        assert fact["written"] is True and fact["finished"] is True and fact["endpoint"] == fact["winner"], fact
        observed[mode] = {"requestId": request, **fact}
    return observed


def incomplete_affinity(cluster, team, session, model, api, business):
    key = call(cluster.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "incomplete",
               "retryEnabled": True, "affinityEnabled": True}, expect=201)
    headers = {"Authorization": "Bearer " + key["apiKey"], "X-Business-Id": business}
    preference = f"/internal/accounts/keys/{key['id']}/affinity?model={model}&api={api}&revision=1&businessId={business}"
    observed = []
    for port, tag in [(cluster.a, "incomplete-affinity"), (cluster.b, "cancelled-affinity"), (cluster.a, "cancelled-affinity")]:
        wait_for_model_key(port, key["apiKey"])
        gate = cluster.mock.tails[tag] = threading.Event()
        if tag == "incomplete-affinity":
            gate.set()
        body = {"model": model, "stream": True, "messages": [{"role": "user", "content": tag}]}
        try:
            with post(port, "/gateway/v1/chat/completions", body, headers) as reply:
                assert reply.status == 200 and reply.readline().startswith(b"data: ")
                request = str(uuid.UUID(reply.getheader("X-Request-Id")))
                if tag == "incomplete-affinity":
                    assert b"[DONE]" not in reply.read()
            if tag == "cancelled-affinity":
                # A Netty exchange can end with onComplete when its public body subscription was cancelled.
                # Require the public writer to record the incomplete body while the provider is still held.
                wait_for(lambda: cluster.query(f"SELECT payload->>'streamBodyWritten' FROM billing_evidence WHERE request_id='{request}' "
                         "AND event='request_outcome' AND (payload->'affinity') IS NULL"), lambda written: written == "false",
                         "detached public SSE writer")
        finally:
            gate.set()
        finished = wait_for(lambda: cluster.query(f"SELECT payload->>'channelCompleted' FROM billing_evidence WHERE request_id='{request}' "
                            "AND event='attempt_finished'"), bool, "provider terminal signal")
        assert finished == ("false" if tag == "incomplete-affinity" else "true"), (tag, request, finished)
        wait_for(lambda: cluster.query(f"SELECT count(*) FROM billing_evidence WHERE request_id='{request}' AND event='request_outcome'"),
                 lambda n: n == "1", "Gateway outcome for incomplete customer delivery")
        assert call(cluster.control, "GET", preference, cluster.token)["endpointId"] is None
        writer = cluster.query(f"SELECT json_build_object('signal',payload->>'signal','written',payload->'streamBodyWritten') "
                               f"FROM billing_evidence WHERE request_id='{request}' AND event='request_outcome'")
        observed.append({"requestId": request, "mode": "embedded" if port == cluster.a else "remote", "case": tag,
                         "providerCompleted": finished == "true", "winner": None, **json.loads(writer)})
    return observed


class NativeProbeVendor(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        body = json.loads(request_body(self))
        status = 200
        if ":generateContent" in self.path:
            config = body.get("generationConfig", {})
            parts = [{"text": "hello"}]
            self.server.customer_calls.extend(p["text"] for c in body["contents"] for p in c["parts"]
                                            if p.get("text", "").startswith("route-check-"))
            if body.get("tools"):
                assert body["tools"][0]["functionDeclarations"][0]["name"] == "ping"
                parts = [{"functionCall": {"name": "ping", "args": {}}}]
            elif body.get("systemInstruction"):
                parts = [{"text": body["systemInstruction"]["parts"][0]["text"].split()[-1]}]
            elif config.get("responseSchema"):
                marker = config["responseSchema"]["properties"]["marker"]["enum"][0]
                parts = [{"text": json.dumps({"marker": marker})}]
            reply = {"candidates": [{"content": {"parts": parts}, "finishReason": "STOP"}], "usageMetadata": {
                "promptTokenCount": 1, "candidatesTokenCount": 1, "totalTokenCount": 2}}
            if config.get("thinkingConfig"):
                reply["candidates"][0]["content"]["parts"].insert(0, {"thought": True, "text": "observe"})
            if any("inlineData" in p for p in body["contents"][0]["parts"]):
                status, reply = 400, {"error": {"code": "unsupported_modality", "param": "inlineData", "message": "Image input unavailable"}}
        elif self.path.endswith("/messages"):
            content = [{"type": "text", "text": "hello"}]
            if body.get("tools"):
                assert "input_schema" in body["tools"][0]
                content = [{"type": "tool_use", "id": "tool", "name": "ping", "input": {}}]
            reply = {"id": "msg-1", "type": "message", "model": "native", "role": "assistant", "content": content,
                     "stop_reason": "end_turn", "usage": {"input_tokens": 1, "output_tokens": 1}}
        else:
            assert self.path.endswith("/responses"), self.path
            item = {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "hello"}]}
            if body.get("tools"):
                assert body["tool_choice"]["name"] == "ping"
                item = {"type": "function_call", "name": "ping", "arguments": "{}", "call_id": "fn"}
            reply = {"id": "resp-1", "object": "response", "model": "native", "status": "completed", "output": [item],
                     "usage": {"input_tokens": 1, "output_tokens": 1, "total_tokens": 2}}
        raw = json.dumps(reply).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def native_probes(cluster):
    apis = ("google-gemini", "anthropic-messages", "openai-responses")
    with ThreadingHTTPServer((HOST, 0), NativeProbeVendor) as upstream:
        upstream.customer_calls = []
        worker = threading.Thread(target=upstream.serve_forever, daemon=True)
        worker.start()
        try:
            cluster.put("catalog/providers/field-check", {"name": "Field fixture", "baseUrl": f"http://{HOST}:{upstream.server_port}",
                        "apiKeyEnv": "MOCK_ROUTING_KEY"})
            cluster.put("catalog/endpoints/field-check", {"providerId": "field-check", "modelId": "native", "protocols": list(apis)})
            cluster.publish("field-model", ["field-check"])
            authorize_fixture_diagnostics(cluster.control, cluster.admin, ["field-model"])
            path = "/admin/catalog/endpoints/field-check"
            wait_for(lambda: call(cluster.control, "GET", path, cluster.admin)["validationStatus"], lambda x: x == "passed", "published probe endpoint")
            reports = {}
            for i, api in enumerate(apis):
                wait_catalog(cluster)
                def probe():
                    try:
                        return confirmed_probe((cluster.a, cluster.b)[i % 2], cluster.admin, "field-check", api)
                    except AssertionError as error:
                        if not any("got " + status in str(error) for status in ("404", "409")):
                            raise
                        return None
                report = wait_for(probe, bool, "native probe on current catalog revision")
                cases = {x.get("capability"): x for x in report["cases"]}
                assert cases["tools"].get("supported") is True, report
                if api == "google-gemini":
                    assert cases["vision"].get("supported") is False and cases["structuredOutput"]["status"] == "pass", report
                reports[api] = len(report["cases"])
            snapshot = wait_catalog(cluster)
            endpoint = next(row for row in snapshot["endpoints"] if row["id"] == "field-check")
            assert endpoint["unsupportedCapabilities"] == {"google-gemini": ["vision"]}, endpoint
            key = issue_model_key(cluster.control, cluster.admin, ["field-model"], wait_for_gateway=False)
            for port in (cluster.a, cluster.b):
                wait_for_model_key(port, key)
                route = "/gateway/v1beta/models/field-model:generateContent"
                call(port, "POST", route, key, {"contents": [{"parts": [{"text": "route-check-text"}]}]})
                call(port, "POST", route, key, {"contents": [{"parts": [{"text": "route-check-image"},
                     {"inlineData": {"mimeType": "image/png", "data": "AQ=="}}]}]}, expect=503)
            assert upstream.customer_calls == ["route-check-text"] * 2, upstream.customer_calls
            cluster.stats["fieldProbes"] = reports
        finally:
            upstream.shutdown()
            worker.join()
