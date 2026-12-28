"""Actual public API, two Gateway deployment modes, one catalog and no paid provider."""
import json
from decimal import Decimal
import secrets
import time
import unittest
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from queue import Queue
from threading import Thread

from accounts_smoke import prepare_fixture_diagnostics, call, confirmed_probe, history_url, issue_model_key, postgres, wait_for_model_key
from accounts_smoke import record_failure, start_class_cluster, wait_for_catalog_revision
from local_mode_smoke import wait_for
from chat_chain_smoke import HOST, ROOT, gateway_pair, jsonl_rows, start_node
from runtime_catalog_fixture import control_connection
from provider_proxy_smoke import model_proxy
from provider_rewrite import check_rewrites


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, content, media="application/json"):
        self.send_response(status)
        self.send_header("Content-Type", media)
        self.send_header("Content-Length", str(len(content)))
        self.send_header("X-Request-Id", "synthetic-provider-id")
        if self.headers.get("X-Stainless-Sdk-Version") == "client-sdk-v2":
            self.send_header("X-Ratelimit-Remaining-New-Units", "8")
            self.send_header("Anthropic-Ratelimit-Output-Tokens", "23")
            self.send_header("X-Ratelimit-Private", "hop-only")
            self.send_header("Connection", "X-Ratelimit-Private")
            self.send_header("X-Not-Listed", "upstream-only")
        self.end_headers()
        self.wfile.write(content)

    def search_response(self, body):
        # Intent counts and lifecycle events are deliberately larger than the number of completed results.
        def item(name, urls, status="completed"):
            return {"id": name, "type": "web_search_call", "status": status, "action": {
                "type": "search", "sources": [{"type": "url", "url": url} for url in urls]}}
        results = [item("empty", []), item("failed", ["https://example.org/"], "failed")]
        if body.get("input") == "search":
            results.extend([item("a", ["https://example.org/1", "https://example.org/2"]), item("b", ["https://example.org/3"])])
        reply = {"object": "response", "status": "completed", "output": results, "usage": {
            "input_tokens": 3, "input_tokens_details": {"cached_tokens": 0}, "output_tokens": 1, "total_tokens": 4,
            "x_tools": {"web_search": {"count": 9}}}}
        if not body.get("stream"):
            self.reply(200, json.dumps(reply).encode())
            return
        events = [{"type": "response.web_search_call.completed", "item_id": "empty"}]
        events.extend({"type": "response.output_item.done", "item": result} for result in results)
        # One SSE item appears again in the final response, another was only sent in an earlier frame.
        events.append({"type": "response.completed", "response": dict(reply, output=results[:-1])})
        self.reply(200, "".join("data: " + json.dumps(event) + "\n\n" for event in events).encode(), "text/event-stream")

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.put((self.path, body, {k.lower(): v for k, v in self.headers.items()}))
        if self.path.startswith("/v1beta/models/"):
            output = {"modelVersion": "wire-native", "responseId": "gem-r1",
                      "candidates": [{"content": {"parts": [{"text": "hello"}]}, "finishReason": "STOP"}]}
            counts = {"promptTokenCount": 12, "cachedContentTokenCount": 4, "toolUsePromptTokenCount": 2,
                      "candidatesTokenCount": 3, "thoughtsTokenCount": 5, "totalTokenCount": 22}
            if self.path.endswith(":countTokens"):
                self.reply(200, b'{"totalTokens":12}')
            elif self.path.endswith(":streamGenerateContent?alt=sse"):
                events = [output, {"modelVersion": "wire-native", "usageMetadata": counts}]
                self.reply(200, "".join("data: " + json.dumps(e) + "\n\n" for e in events).encode(), "text/event-stream")
            else:
                self.reply(200, json.dumps({**output, "usageMetadata": counts}).encode())
        elif self.path.endswith("/messages"):
            self.reply(200, b'{"type":"message","usage":{"input_tokens":3,"output_tokens":1}}')
        elif self.path.endswith("/responses"):
            if any(tool.get("type") == "web_search" for tool in body.get("tools", [])):
                return self.search_response(body)
            self.reply(200, b'{"object":"response","status":"completed","output":[],"usage":{"input_tokens":3,"output_tokens":1,"total_tokens":4}}')
        elif body.get("model") == "deepseek-flash" and body["messages"][0]["content"] == "retry at alternate":
            self.reply(429, b'{"error":{"message":"busy"}}')
        elif ("max_completion_tokens" in body and body.get("model") not in ("qwen3.8-flash", "deepseek-v4.1-flash")) or body.get("messages", [{}])[0]["role"] == "developer":
            self.reply(400, b'{"error":{"message":"private-relay.example/account/42 rejects this field"}}')
        else:
            response = {"model": "native", "choices": [{"message": {"content": json.dumps({"ok": True})}}],
                        "usage": {"prompt_tokens": 4, "completion_tokens": 2, "total_tokens": 6, "cached_tokens": 1}}
            if body.get("model") == "qwen3.8-flash" and isinstance(body["messages"][0]["content"], list):
                response["choices"][0]["message"]["content"] = "red"
            if body.get("stream"):
                self.reply(200, ("data: " + json.dumps(response) + "\n\ndata: [DONE]\n\n").encode(), "text/event-stream")
            else:
                self.reply(200, json.dumps(response).encode())


class ProviderRuntime(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.root = ROOT / "logs" / "provider-runtime" / uuid.uuid4().hex[:12]
        start_class_cluster(cls, cls.root, cls.start_services)

    @classmethod
    def start_services(cls, stack):
        db, _, _ = stack.enter_context(postgres(retain_on_failure=cls.root, disposable=True))
        cls.vendor = ThreadingHTTPServer((HOST, 0), Upstream)
        cls.vendor.calls = Queue()
        worker = Thread(target=cls.vendor.serve_forever, daemon=True)
        worker.start()
        stack.callback(cls.vendor.server_close)
        stack.callback(worker.join)
        stack.callback(cls.vendor.shutdown)
        cls.admin = secrets.token_urlsafe(32)
        service_key, report_key = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        cls.catalog_token = service_key
        cls.control = start_node(stack, cls.root, "control", "control", {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": cls.admin,
            "CONTROL_ACCOUNTS_SERVICE_TOKEN": service_key, "ZOOWAY_LOG_REPORT_TOKEN": report_key})
        def catalog(path, body):
            call(cls.control, "PUT", "/admin/catalog/" + path, cls.admin, body, expect=204)
        catalog("vendors/vendor", {"name": "Demo vendor"})
        catalog("models/native", {"vendorId": "vendor", "displayName": "Wire model", "category": "chat"})
        catalog("providers/fixture", {"name": "Fixture", "baseUrl": f"http://{HOST}:{cls.vendor.server_port}", "apiKeyEnv":"FIXTURE_VENDOR_KEY"})
        catalog("endpoints/physical", {"modelId": "native", "providerId": "fixture", "upstreamModel": "wire-native",
                                       "protocols": ["google-gemini", "openai-chat", "anthropic-messages"]})
        catalog("publications/public", {"modelId": "native", "endpoints": [{"endpointId": "physical"}]})
        factory_models = ("qwen3.8-flash", "deepseek-flash")
        for model in factory_models:
            catalog("models/" + model, {"contextWindow": 8192, "maxOutputTokens": 128})
        prepare_fixture_diagnostics(cls.control, cls.admin)
        call(cls.control, "POST", "/admin/pricing/cards?id=diagnostics", cls.admin,
             {"currency":"CNY", "rates":{"cacheHit":"0","cacheMiss":"0","output":"1000000",
                                         "native":{"searchCall":"0.004"}}}, expect=201)
        for model in ("public", *factory_models):
            call(cls.control, "POST", "/admin/pricing/models?id=" + model, cls.admin,
                 {"rules":[{"id":"diagnostics","mode":"FIXED_LIST","cardId":"diagnostics"}]}, expect=201)
        cls.key = issue_model_key(cls.control, cls.admin, ["public"], wait_for_gateway=False)
        env = {**control_connection(cls.control, service_key), "ZOOWAY_LOG_REPORT_TOKEN": report_key,
               "ZOOWAY_LOG_REPORT_INTERVAL": "150ms", "FIXTURE_VENDOR_KEY": "synthetic-in-memory",
               "BAILIAN_BASE_URL": f"http://{HOST}:{cls.vendor.server_port}", "DASHSCOPE_API_KEY": "fixture-diagnostic",
               "DEEPSEEK_BASE_URL": f"http://{HOST}:{cls.vendor.server_port}", "DEEPSEEK_API_KEY": "fixture-diagnostic",
               "PROTOCOL_ALLOWED_HEADER_ENV": "FIXTURE_HEADER", "FIXTURE_HEADER": "synthetic-header",
               "FIXTURE_PROXY_USER": "loopback", "FIXTURE_PROXY_PASS": "temporary",
               # The failover case swaps the published endpoints. Refresh both routing and team access with the catalog.
               "GATEWAY_ROUTING_REFRESH_INTERVAL": "150ms", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms",
               "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "30s", "GATEWAY_ACCOUNTS_TIMEOUT": "8s"}
        cls.embedded, cls.remote, _ = stack.enter_context(gateway_pair(cls.root, env, env, env))
        # The public socket may open before the first account, catalog and quota snapshots have arrived.
        for gateway in (cls.embedded, cls.remote):
            until = time.monotonic() + 45
            while True:
                try:
                    visible = call(gateway, "GET", "/gateway/v1/models", cls.key)
                    if any(model["id"] == "public" for model in visible["data"]):
                        call(gateway, "POST", "/gateway/v1beta/models/public:countTokens", cls.key, {"contents":[{"parts":[{"text":"ready"}]}]})
                        break
                except AssertionError as error:
                    if "got 503" not in str(error):
                        raise
                if time.monotonic() >= until:
                    raise AssertionError("Gateway did not publish the test team's model and reach its endpoint")
                time.sleep(.2)
            if not cls.vendor.calls.get(timeout=2)[0].endswith(":countTokens"):
                raise AssertionError("Gateway readiness did not reach the configured endpoint")

    def run(self, result=None):
        result = result or self.defaultTestResult()
        before = len(result.errors) + len(result.failures)
        super().run(result)
        if len(result.errors) + len(result.failures) > before:
            type(self).retain_scene = True
            record_failure(self.root, self, result)
        return result

    def sync_catalog(self):
        wait_for_catalog_revision(self.control, self.catalog_token, self.root / "protocol" / "protocol.log",
                                  self.root / "embedded" / "gateway.log", self.root / "remote" / "gateway.log")

    def setUp(self):
        self.sync_catalog()

    def test_catalog_checks_the_candidate_before_routing_and_isolates_invalid_drafts(self):
        path = "/admin/catalog/endpoints/review-candidate"
        candidate = {"modelId": "native", "providerId": "fixture", "upstreamModel": "wire-candidate",
                     "protocols": ["openai-chat"], "enabled": True, "requestProfiles": {}}
        publication = "/admin/catalog/publications/public"
        def order(*ids):
            call(self.control, "PUT", publication, self.admin,
                 {"modelId": "native", "endpoints": [{"endpointId": item} for item in ids]}, expect=204)
        def check_state(state):
            until = time.monotonic() + 10
            while time.monotonic() < until:
                row = call(self.control, "GET", path, self.admin)
                if row["validationStatus"] == state:
                    self.sync_catalog()
                    return row
                time.sleep(.05)
            self.fail("Endpoint did not reach " + state)
        def expect_wire(gateway, model):
            until = time.monotonic() + 12
            while time.monotonic() < until:
                call(gateway, "POST", "/gateway/v1/chat/completions", self.key,
                     {"model": "public", "messages": [{"role": "user", "content": "route"}]})
                if self.vendor.calls.get(timeout=2)[1]["model"] == model:
                    return
                time.sleep(.1)
            self.fail("Public route did not use " + model)
        bad = {**candidate, "requestProfiles": {"openai-chat": "profile-does-not-exist"}}
        call(self.control, "PUT", path, self.admin, {**bad, "enabled": False}, expect=204)
        self.assertIn("profile-does-not-exist", check_state("failed")["validationError"])
        try:
            call(self.control, "PUT", path, self.admin, bad, expect=204)
            order("review-candidate", "physical")
            check_state("failed")
            for gateway in (self.remote, self.embedded):
                call(gateway, "POST", "/admin/v1/api/diagnostics/playground/invoke", self.admin, {"endpointId": "review-candidate"}, expect=404)
                expect_wire(gateway, "wire-native")
            call(self.control, "PUT", path, self.admin, candidate, expect=204)
            self.assertIsNone(check_state("passed")["validationError"])
            for gateway in (self.remote, self.embedded):
                expect_wire(gateway, "wire-candidate")
            expanded = {**candidate, "protocols": ["openai-chat", "openai-responses"]}
            call(self.control, "PUT", path, self.admin, {**expanded, "requestProfiles": {"openai-responses": "missing-profile"}}, expect=204)
            self.assertEqual(["openai-chat"], check_state("failed")["approvedProtocols"])
            for gateway in (self.remote, self.embedded):
                expect_wire(gateway, "wire-candidate")
            call(self.control, "PUT", path, self.admin, expanded, expect=204)
            self.assertEqual(set(expanded["protocols"]), set(check_state("passed")["approvedProtocols"]))
        finally:
            order("physical")
            call(self.control, "DELETE", path, self.admin, expect=204)
            self.sync_catalog()
            for gateway in (self.remote, self.embedded):
                expect_wire(gateway, "wire-native")

    def test_factory_prepaid_and_postpaid_probe_profiles(self):
        operators = call(self.control, "GET", "/admin/v1/api/accounts/operators", self.admin)
        team = next(row["diagnosticTeamId"] for row in operators if row["login"] == "fixture-operator")
        wallet = f"/admin/billing/wallets/{team}"
        def mode(value):
            call(self.control, "PUT", wallet, self.admin, {"billingMode": value}, expect=204)
        def probe(gateway, endpoint, expect=200):
            self.sync_catalog()
            return confirmed_probe(gateway, self.admin, endpoint, "openai-chat", expect=expect)

        self.addCleanup(mode, "POSTPAID")
        mode("PREPAID")
        probe(self.embedded, "bl-qwen3.8-flash", expect=402)
        self.assertTrue(self.vendor.calls.empty())
        call(self.control, "PUT", f"{wallet}/entries/{uuid.uuid4()}", self.admin,
             {"amount": "10000", "currency": "CNY", "reason": "Factory diagnostic probes"}, expect=204)
        for gateway, endpoint, prepaid in ((self.embedded, "bl-qwen3.8-flash", True),
                                          (self.remote, "ds-flash", True), (self.embedded, "ds-flash", False)):
            if not prepaid:
                mode("POSTPAID")
            with self.subTest(endpoint=endpoint, prepaid=prepaid):
                report = probe(gateway, endpoint)
                cases = {row["field"]: row for row in report["cases"]}
                count = 10 if endpoint == "ds-flash" else 9
                self.assertEqual(count, len(cases))
                self.assertEqual(count, len({row["requestId"] for row in cases.values()}))
                self.assertEqual("pass", cases["base_liveness"]["status"])
                image = cases["image_url"]
                self.assertNotIn("localProfile", image)
                self.assertEqual(200, image["httpStatus"])
                if endpoint == "ds-flash":
                    self.assertEqual("ignored", image["status"])
                    self.assertNotIn("supported", image)
                else:
                    self.assertEqual(("pass", True), (image["status"], image["supported"]))
                expected = {}
                if endpoint == "ds-flash":
                    expected["response_format.json_schema"] = "deepseek-chat"
                    for field in ("tools", "tool_choice.function"):
                        self.assertNotIn("localProfile", cases[field])
                    self.assertNotIn("capability", cases["tool_choice.function"])
                for field, profile in expected.items():
                    row = cases[field]
                    self.assertEqual((profile, "blocked", None),
                                     (row["localProfile"], row["status"], row["providerRequestId"]))
                    self.assertNotIn("supported", row)
                    self.assertTrue(row["detail"])
                sent = sum("localProfile" not in row for row in cases.values())
                bodies = [self.vendor.calls.get(timeout=2)[1] for _ in range(sent)]
                images = [part["image_url"]["url"] for body in bodies for msg in body["messages"]
                          if isinstance(msg["content"], list) for part in msg["content"] if part["type"] == "image_url"]
                self.assertEqual(1, len(images))
                self.assertTrue(images[0].startswith("data:image/png;base64,"))
                self.assertTrue(self.vendor.calls.empty())
                if prepaid:
                    unsent = {row["requestId"] for row in cases.values() if "localProfile" in row}
                    history = history_url(wallet + "/reservations?state=released")
                    wait_for(lambda: call(self.control, "GET", history, self.admin),
                             lambda rows: unsent <= {row["request_id"] for row in rows},
                             "release of every locally rejected prepaid probe")
                saved = call(self.control, "GET", f"/admin/catalog/endpoints/{endpoint}/probe", self.admin)
                self.assertEqual(report["cases"], saved["cases"])
                runtime = call(self.control, "GET", "/internal/catalog/snapshot", self.catalog_token)
                route = next(item for item in runtime["endpoints"] if item["id"] == endpoint)
                unsupported = route["unsupportedCapabilities"].get("openai-chat", [])
                for field in expected:
                    self.assertNotIn(cases[field]["capability"], unsupported)

    def test_prepaid_search_and_deepseek_rewrites(self):
        operators = call(self.control, "GET", "/admin/v1/api/accounts/operators", self.admin)
        team = next(row["diagnosticTeamId"] for row in operators if row["login"] == "fixture-operator")
        wallet = f"/admin/billing/wallets/{team}"
        def mode(value):
            call(self.control, "PUT", wallet, self.admin, {"billingMode": value}, expect=204)
        self.addCleanup(mode, "POSTPAID")
        mode("PREPAID")
        call(self.control, "PUT", f"{wallet}/entries/{uuid.uuid4()}", self.admin,
             {"amount": "10000", "currency": "CNY", "reason": "Mock tools and rewrites"}, expect=204)
        invoke = "/admin/v1/api/diagnostics/playground/invoke"
        tools = [{"type": "namespace", "name": "local", "tools": [{"type": "function", "name": "ping"}]},
                 {"type": "web_search", "external_web_access": False}]
        for gateway in (self.embedded, self.remote):
            for stream, prompt, quantity in ((False, "no results", 0), (False, "search", 2), (True, "search", 2)):
                body = {"input": prompt, "tools": tools, "tool_choice": "auto", "max_output_tokens": 64,
                        "client_metadata": {"turn_id": "demo"}, "include": ["reasoning.encrypted_content"]}
                result = call(gateway, "POST", invoke, self.admin, {"endpointId": "bl-qwen3.8-flash",
                              "protocol": "openai-responses", "stream": stream, "body": body})
                self.assertTrue(result["ok"])
                wire = self.vendor.calls.get(timeout=2)[1]
                self.assertEqual(tools, wire["tools"])
                self.assertEqual(64, wire["max_output_tokens"])
                request_id = result["requestId"]
                reservations = history_url(wallet + "/reservations?state=settled")
                rows = wait_for(lambda: call(self.control, "GET", reservations, self.admin),
                                lambda items: any(row["request_id"] == request_id for row in items), "settled search")
                hold = next(row for row in rows if row["request_id"] == request_id)
                self.assertEqual(Decimal("64.004"), Decimal(str(hold["amount"])))
                bill = call(self.control, "GET", "/admin/billing/requests/" + request_id, self.admin)
                self.assertEqual(Decimal(1) + quantity * Decimal("0.004"), Decimal(str(bill["sale_amount"])))
                self.assertEqual(quantity, int(bill["sale_quote"]["lines"]["searchCall"]["quantity"]))

        path = "/admin/catalog/endpoints/ds-flash/compat-transform"
        self.addCleanup(call, self.control, "PUT", path, self.admin, {"stripFields": [], "rewriteRules": []}, expect=204)
        call(self.control, "PUT", path, self.admin, {"stripFields": [],
             "rewriteRules": ["role: developer -> system", "response_format"]}, expect=204)
        self.sync_catalog()
        for gateway in (self.embedded, self.remote):
            target = {"endpointId": "ds-flash", "protocol": "openai-chat", "features": ["role: developer", "response_format.json_schema"]}
            def invoke_after_refresh():
                try:
                    return call(gateway, "POST", invoke, self.admin, target)
                except AssertionError as error:
                    if "400" not in str(error):
                        raise
                    return {}
            result = wait_for(invoke_after_refresh, lambda reply: reply.get("ok"), "DeepSeek compatibility refresh")
            wire = self.vendor.calls.get(timeout=2)[1]
            self.assertEqual(wire, result["outboundBody"])
            self.assertEqual({"type": "json_object"}, wire["response_format"])
            self.assertEqual(["system", "system", "user"], [row["role"] for row in wire["messages"]])
            self.assertIn("marker", wire["messages"][0]["content"])
            self.assertTrue(self.vendor.calls.empty())

    def test_flash_prepaid_wire_and_code_clients(self):
        models = {"qwen3.8-flash": (131072, 16384), "deepseek-flash": (393216, 8192)}
        def limits(model, context, output):
            call(self.control, "PUT", "/admin/catalog/models/" + model, self.admin,
                 {"contextWindow": context, "maxOutputTokens": output}, expect=204)
        for model, (maximum, _) in models.items():
            self.addCleanup(limits, model, 8192, 128)
            limits(model, 1000000, maximum)
        def put(path, body):
            call(self.control, "PUT", "/admin/catalog/" + path, self.admin, body, expect=204)
        # Only this route should cool down after the synthetic 429. Other diagnostics use the factory endpoint.
        primary = "endpoints/ds-flash-test"
        template = call(self.control, "GET", "/admin/catalog/endpoints/ds-flash", self.admin)
        put(primary, {k: template[k] for k in ("modelId", "providerId", "upstreamModel", "profile", "protocols", "requestProfiles")
                      if template.get(k)})
        self.addCleanup(call, self.control, "DELETE", "/admin/catalog/" + primary, self.admin, expect=204)
        alternate = "endpoints/bl-flash-test"
        put(alternate, {"modelId": "deepseek-flash", "providerId": "bailian-beijing", "profile": "standard",
                        "upstreamModel": "deepseek-v4.1-flash", "protocols": ["openai-chat"],
                        "requestProfiles": {"openai-chat": "bailian-chat"}})
        self.addCleanup(call, self.control, "DELETE", "/admin/catalog/" + alternate, self.admin, expect=204)
        publication = "publications/deepseek-flash"
        original = {"modelId": "deepseek-flash", "endpoints": [{"endpointId": "ds-flash"}]}
        self.addCleanup(put, publication, original)
        put(publication, dict(original, endpoints=[{"endpointId": "ds-flash-test"}, {"endpointId": "bl-flash-test"}]))
        self.addCleanup(put, "chat-failover", call(self.control, "GET", "/admin/catalog/chat-failover", self.admin))
        put("chat-failover", {"defaultStatuses": [], "endpointStatuses": {"ds-flash-test": [429]}})
        for endpoint in (primary, alternate):
            wait_for(lambda: call(self.control, "GET", "/admin/catalog/" + endpoint, self.admin),
                     lambda row: row["validationStatus"] == "passed", "Flash approval for " + endpoint)
        self.sync_catalog()
        name, password = secrets.token_hex(8), secrets.token_urlsafe(24)
        user = call(self.control, "POST", "/admin/accounts/users", self.admin,
                    {"login": name, "password": password}, expect=201)["id"]
        team = call(self.control, "POST", "/admin/accounts/teams", self.admin,
                    {"name": name, "billingMode": "PREPAID", "currency": "CNY"}, expect=201)["id"]
        call(self.control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", self.admin, expect=204)
        call(self.control, "PUT", f"/admin/accounts/teams/{team}/models", self.admin, {"models": list(models)}, expect=204)
        # Fixture price is 1 per output token. Even an oversized request must reach the local cap check.
        call(self.control, "PUT", f"/admin/billing/wallets/{team}/entries/{uuid.uuid4()}", self.admin,
             {"amount": "1000000", "currency": "CNY", "reason": "Mock output caps"}, expect=204)
        session = call(self.control, "POST", "/portal/v1/api/account/login",
                       body={"login": name, "password": password})["sessionToken"]
        key = call(self.control, "POST", "/portal/v1/api/account/keys", session,
                   {"teamId": team, "name": "fixture", "retryEnabled": True}, expect=201)["apiKey"]
        turns = [{"role": "user", "content": "hi"}]
        for gateway in (self.embedded, self.remote):
            wait_for_model_key(gateway, key, models)
            for model, (maximum, default) in models.items():
                body = {"model": model, "messages": turns}
                for limit in (None, 32000):
                    call(gateway, "POST", "/gateway/v1/chat/completions", key,
                         body if limit is None else dict(body, max_tokens=limit))
                    _, wire, _ = self.vendor.calls.get(timeout=2)
                    field = "max_tokens" if model == "deepseek-flash" else "max_completion_tokens"
                    self.assertEqual({k: wire[k] for k in ("max_tokens", "max_completion_tokens") if k in wire},
                                     {field: limit or default})
                call(gateway, "POST", "/gateway/v1/chat/completions", key, dict(body, max_tokens=maximum + 1), expect=400)
                self.assertTrue(self.vendor.calls.empty())
            claude = {"model": "qwen3.8-flash", "max_tokens": 32000, "messages": turns,
                      "thinking": {"type": "adaptive", "display": "omitted"}, "output_config": {"effort": "high"},
                      "context_management": {"edits": [{"type": "clear_thinking_20251015", "keep": "all"}]}}
            beta = "claude-code-20250219,context-management-2025-06-27"
            call(gateway, "POST", "/gateway/v1/messages", key, claude, headers={"anthropic-beta": beta})
            _, wire, headers = self.vendor.calls.get(timeout=2)
            self.assertEqual(claude, wire)
            self.assertEqual(beta, headers["anthropic-beta"])
            function = {"type": "function", "name": "ping", "parameters": {"type": "object"}}
            codex = {"model": "qwen3.8-flash", "input": [{"type": "message", "role": "developer", "content": "hi"}],
                     "client_metadata": {"turn_id": "demo"}, "include": ["reasoning.encrypted_content"],
                     "reasoning": {"summary": "auto"}, "prompt_cache_key": "demo", "store": False,
                     "tools": [{"type": "namespace", "name": "local", "tools": [function]}]}
            call(gateway, "POST", "/gateway/v1/responses", key, codex)
            self.assertEqual(dict(codex, max_output_tokens=16384), self.vendor.calls.get(timeout=2)[1])
            codex["tools"].append({"type": "web_search", "external_web_access": False})
            call(gateway, "POST", "/gateway/v1/responses", key, codex)
            self.assertEqual(dict(codex, max_output_tokens=16384), self.vendor.calls.get(timeout=2)[1])
        retry = {"model": "deepseek-flash", "messages": [{"role": "user", "content": "retry at alternate"}]}
        call(self.embedded, "POST", "/gateway/v1/chat/completions", key, retry)
        first, alternate = (self.vendor.calls.get(timeout=2)[1] for _ in range(2))
        self.assertEqual(("deepseek-flash", 8192), (first["model"], first["max_tokens"]))
        self.assertEqual(("deepseek-v4.1-flash", 8192), (alternate["model"], alternate["max_completion_tokens"]))
        self.assertTrue(self.vendor.calls.empty())

    def test_long_playground_request_returns_the_same_diagnostic_in_both_modes(self):
        content = "x" * (300 * 1024)
        body = {"messages": [{"role": "user", "content": content}]}
        for gateway in (self.embedded, self.remote):
            result = call(gateway, "POST", "/admin/v1/api/diagnostics/playground/invoke", self.admin,
                          {"endpointId": "physical", "protocol": "openai-chat", "body": body})
            _, outgoing, _ = self.vendor.calls.get(timeout=2)
            self.assertTrue(result["ok"])
            self.assertEqual(content, outgoing["messages"][0]["content"])
            self.assertEqual(outgoing, result["outboundBody"])

    def test_gemini(self):
        body = {"contents": [{"parts": [{"text": "hello"}]}]}
        for gateway in (self.embedded, self.remote):
            prefix = "/gateway/v1beta/models/public:"
            call(gateway, "POST", prefix + "generateContent", body=body, expect=401)
            first = call(gateway, "POST", prefix + "generateContent", body=body, headers={"x-goog-api-key": self.key})
            self.assertEqual(first["modelVersion"], "public")
            path, wire, headers = self.vendor.calls.get(timeout=2)
            self.assertEqual(path, "/v1beta/models/wire-native:generateContent")
            self.assertEqual(wire, body)
            self.assertEqual(headers.get("x-goog-api-key"), "synthetic-in-memory")
            self.assertNotIn("authorization", headers)
            stream = call(gateway, "POST", prefix + "streamGenerateContent?alt=sse", self.key, body)
            self.assertIn(b'"modelVersion":"public"', stream)
            self.assertNotIn(b"wire-native", stream)
            self.assertEqual(self.vendor.calls.get(timeout=2)[0], "/v1beta/models/wire-native:streamGenerateContent?alt=sse")
            result = call(gateway, "POST", prefix + "countTokens", self.key, {"generateContentRequest": {"model":"models/public", **body}})
            self.assertEqual(result, {"totalTokens":12})
            path, wire, _ = self.vendor.calls.get(timeout=2)
            self.assertEqual((path, wire["generateContentRequest"]["model"]), ("/v1beta/models/wire-native:countTokens", "models/wire-native"))
        for process in ("embedded", "protocol"):
            records = jsonl_rows(self.root / process / "logs", "billing")
            completed = [r for r in records if r.get("event") == "attempt_finished" and r.get("providerId") == "fixture"]
            gemini = [r for r in completed if r.get("api") == "gemini"]
            self.assertEqual(len(gemini), 2)
            for event in gemini:
                counts = event["reconciliation"]
                self.assertEqual([counts[k] for k in ("inputTokens","cacheHitTokens","cacheMissTokens","outputTokens","totalTokens","reasoningTokens")],
                                 [14,4,10,8,22,5])
                self.assertTrue(event["usageFinal"])

    def test_proxy_hot_refresh(self):
        with model_proxy(self.vendor.server_port, self.vendor.server_port, "http", "loopback", "temporary") as (port, tunnels):
            call(self.embedded, "PUT", "/admin/outbound/providers/fixture", self.admin,
                 {"proxy":{"type":"http","host":HOST,"port":port,"usernameEnv":"FIXTURE_PROXY_USER","passwordEnv":"FIXTURE_PROXY_PASS"}}, expect=204)
            for gateway in (self.embedded, self.remote):
                previous = len(tunnels)
                until = time.monotonic() + 10
                while len(tunnels) == previous and time.monotonic() < until:
                    call(gateway, "POST", "/gateway/v1/chat/completions", self.key, {"model":"public","messages":[{"role":"user","content":"hi"}]})
                    self.vendor.calls.get(timeout=2)
                    if len(tunnels) == previous:
                        time.sleep(.1)
                self.assertTrue(tunnels[previous:])
                self.assertTrue(all(tunnels[previous:]))
            call(self.remote, "PUT", "/admin/outbound/providers/fixture", self.admin, {"proxy":{"type":"direct"}}, expect=204)

    def test_rewrite_failover_rebuilds_from_the_original_and_debits_once(self):
        from chat_chain_smoke import post

        def admin(method, path, body=None):
            status = {"GET": 200, "PUT": 204, "DELETE": 204, "POST": 201}[method]
            return call(self.control, method, "/admin/" + path, self.admin, body, expect=status)

        def create(path, value):
            admin("PUT", "catalog/" + path, value)
            self.addCleanup(admin, "DELETE", "catalog/" + path)

        model, first, backup = "rw-retry", "rw-retry-a", "rw-retry-b"
        create("models/" + model, {"vendorId": "vendor", "displayName": model, "category": "chat",
                                   "contextWindow": 8192, "maxOutputTokens": 128})
        admin("POST", "pricing/cards?id=" + model, {"currency": "CNY",
              "rates": {"cacheHit": "100000", "cacheMiss": "200000", "output": "300000"}})
        trace = "${request_id}.${attempt_id}.${uuid_v4}.${unix_millis}"
        for endpoint, upstream, cap in ((first, "deepseek-flash", 4), (backup, "deepseek-v4.1-flash", 12)):
            create("providers/" + endpoint, {"name": endpoint, "baseUrl": f"http://{HOST}:{self.vendor.server_port}",
                                              "apiKeyEnv": "FIXTURE_VENDOR_KEY"})
            edits = [{"op": "set", "path": "user", "template": trace},
                     {"op": "capOutput", "path": "max_tokens", "value": cap}]
            if endpoint == first:
                edits.append({"op": "set", "path": "temperature", "value": 0})
            rules = {"body": {"openai-chat": edits},
                     "requestHeaders": [{"name": "X-Rw-Client", "from": "X-Client-Trace"},
                                        {"name": "X-Rw-Trace", "template": trace},
                                        {"name": "X-" + endpoint, "value": "active"}],
                     "responseHeaders": [{"name": "X-" + endpoint, "from": "X-Request-Id"},
                                         {"name": "X-Rw-Winner", "generator": "uuid-v4"}]}
            admin("PUT", "outbound/providers/" + endpoint, {"rewrite": rules})
            create("endpoints/" + endpoint, {"modelId": model, "providerId": endpoint, "upstreamModel": upstream,
                                             "protocols": ["openai-chat"]})
            admin("POST", "pricing/endpoints?id=" + endpoint + "&purpose=PURCHASE", {"mode": "CARD", "cardId": model})
        create("publications/" + model, {"modelId": model, "endpoints": [{"endpointId": first}, {"endpointId": backup}]})
        admin("POST", "pricing/models?id=" + model,
              {"rules": [{"id": "rw-retry-sale", "mode": "FIXED_LIST", "cardId": "diagnostics"}]})
        policy = admin("GET", "catalog/chat-failover")
        self.addCleanup(admin, "PUT", "catalog/chat-failover", policy)
        admin("PUT", "catalog/chat-failover", dict(policy, endpointStatuses={**policy["endpointStatuses"], first: [429]}))
        for endpoint in (first, backup):
            wait_for(lambda: admin("GET", "catalog/endpoints/" + endpoint),
                     lambda row: row["validationStatus"] == "passed", "approved " + endpoint)
        self.sync_catalog()

        password = secrets.token_urlsafe(24)
        user = admin("POST", "accounts/users", {"login": model, "password": password})["id"]
        team = admin("POST", "accounts/teams", {"name": model, "billingMode": "PREPAID", "currency": "CNY"})["id"]
        admin("PUT", f"accounts/teams/{team}/members/{user}")
        admin("PUT", f"accounts/teams/{team}/models", {"models": [model]})
        wallet = "billing/wallets/" + team
        # Exactly one 16-token reservation fits. A second hold or an unreleased rejection would prevent delivery.
        admin("PUT", f"{wallet}/entries/{uuid.uuid4()}", {"amount": "16", "currency": "CNY", "reason": model})
        session = call(self.control, "POST", "/portal/v1/api/account/login",
                       body={"login": model, "password": password})["sessionToken"]
        key = call(self.control, "POST", "/portal/v1/api/account/keys", session,
                   {"teamId": team, "name": model, "retryEnabled": True, "affinityEnabled": False}, expect=201)["apiKey"]
        wait_for_model_key(self.remote, key, [model])
        path = "/gateway/v1/chat/completions"
        body = {"model": model, "max_tokens": 16, "temperature": 0.5,
                "messages": [{"role": "user", "content": "retry at alternate"}]}
        client = {"Authorization": "Bearer " + key, "X-Client-Trace": "original", "X-Unlisted": "skip",
                  "X-Gateway-Rewrite-In-0": "forged"}
        with post(self.remote, path, body, {**client, "X-Client-Trace": "a" * 2049}) as response:
            self.assertEqual(400, response.status)
            self.assertEqual("Invalid request header for forwarding", json.load(response)["error"]["message"])
            rejected = response.headers["X-Request-Id"]
        self.assertTrue(self.vendor.calls.empty())
        self.assertEqual([(rejected, "released")], [(row["request_id"], row["state"])
                         for row in admin("GET", history_url(wallet + "/reservations"))])
        with post(self.remote, path, body, client) as response:
            self.assertEqual(200, response.status)
            self.assertEqual(6, json.load(response)["usage"]["total_tokens"])
            request = response.headers["X-Request-Id"]
            self.assertNotIn("X-" + first, response.headers)
            self.assertEqual("synthetic-provider-id", response.headers["X-" + backup])
            self.assertFalse(any(name.lower().startswith("x-gateway-rewrite-") for name in response.headers))
            winner = response.headers["X-Rw-Winner"]
        attempts, nonces = {}, []
        for endpoint, other, cap, temperature in ((first, backup, 4, 0), (backup, first, 12, 0.5)):
            _, sent, headers = self.vendor.calls.get(timeout=2)
            self.assertEqual((cap, temperature), (sent["max_tokens"], sent["temperature"]))
            self.assertEqual(sent["user"], headers["x-rw-trace"])
            rid, attempt, nonce, sampled = sent["user"].split(".")
            self.assertEqual(request, rid)
            self.assertEqual(4, uuid.UUID(nonce).version)
            self.assertTrue(sampled.isdecimal())
            attempts[endpoint] = attempt
            nonces.append(nonce)
            self.assertEqual(("active", "original"), (headers["x-" + endpoint], headers["x-rw-client"]))
            self.assertNotIn("x-" + other, headers)
            self.assertNotIn("x-unlisted", headers)
            self.assertFalse(any(name.startswith("x-gateway-") for name in headers))
        self.assertTrue(self.vendor.calls.empty())
        self.assertNotEqual(attempts[first], attempts[backup])
        self.assertNotEqual(*nonces)
        self.assertEqual(nonces[1], winner)

        bill = wait_for(lambda: admin("GET", "billing/requests/" + request),
                        lambda row: row["hold_state"] == "settled" and len(row["attempts"]) == 2 and
                        all(a["purchase_status"] == "priced" for a in row["attempts"]), "one settled retry")
        self.assertEqual((attempts[backup], "priced", Decimal("2")),
                         (bill["delivered_attempt_id"], bill["sale_status"], Decimal(bill["sale_amount"])))
        self.assertEqual(attempts, {a["endpoint_id"]: a["attempt_id"] for a in bill["attempts"]})
        bought = {a["endpoint_id"]: a for a in bill["attempts"]}
        self.assertEqual(0, Decimal(bought[first]["purchase_amount"]))
        self.assertEqual((1, 3, 2, Decimal("1.3")), (int(bought[backup]["cache_hit"]), int(bought[backup]["cache_miss"]),
                         int(bought[backup]["output_tokens"]), Decimal(bought[backup]["purchase_amount"])))
        settled = admin("GET", history_url(wallet + "/reservations?state=settled"))
        self.assertEqual([(request, Decimal("16"))], [(row["request_id"], Decimal(row["amount"])) for row in settled])
        entries = admin("GET", history_url(wallet + "/entries"))
        self.assertEqual([(request, Decimal("-2"))], [(e["request_id"], Decimal(e["amount"])) for e in entries if e["kind"] == "sale"])
        funds = admin("GET", wallet)
        self.assertEqual((14, 0), (Decimal(funds["balance"]), Decimal(funds["reserved"])))

    def test_runtime_policy_and_operator_calls(self):
        def configure(path, value):
            call(self.remote, "PUT", path, self.admin, value, expect=204)
        conflict = call(self.remote, "PUT", "/admin/catalog/endpoints/physical", self.admin,
                        {"modelId": "another-model"}, expect=409)
        self.assertIn("新接入点 ID", conflict["message"])
        english = call(self.remote, "PUT", "/admin/catalog/endpoints/physical", self.admin,
                       {"modelId": "another-model"}, headers={"Accept-Language": "en"}, expect=409)
        self.assertIn("new endpoint ID", english["message"])
        configure("/admin/outbound/providers/fixture", {"upstreamHeaders": {"X-Probe": "provider","X-Custom-Secret":"${FIXTURE_HEADER}"},
                  "upstreamHeaderGenerators": {"X-Time":"unix-millis"}})
        configure("/admin/outbound/endpoints/physical", {"upstreamHeaders":{"x-probe":"endpoint","X-Private":"drop"}, "proxy":{"type":"direct"}})
        configure("/admin/outbound/security", {"defaultUserAgent":"operator-test","hideProviderInErrors":True,
                  "passthroughAnthropicBeta":False, "extraBlockedUpstreamHeaders":["X-Private"]})
        # Allow the independent catalog refreshes on both running protocol instances to see the new revision.
        self.sync_catalog()
        self.wait_configured()
        for gateway in (self.embedded, self.remote):
            reply = call(gateway, "POST", "/gateway/v1/messages", self.key, {"model":"public","max_tokens":4,"messages":[{"role":"user","content":"hi"}]},
                         headers={"anthropic-beta":"no-forward","X-Caller":"no-forward"})
            _, _, headers = self.vendor.calls.get(timeout=2)
            self.assertEqual((headers["x-probe"],headers["x-custom-secret"],headers["user-agent"]), ("endpoint","synthetic-header","operator-test"))
            self.assertTrue(headers["x-time"].isdigit())
            self.assertFalse(any(h in headers for h in ("x-private","anthropic-beta","x-caller","x-gateway-endpoint-id","x-request-id")))
            self.assertEqual(reply["type"], "message")
        self.assertEqual({}, call(self.embedded,"GET","/admin/catalog/endpoints/physical/probe",self.admin))
        target = {"endpointId":"physical","protocol":"openai-chat","features":["role: developer"]}
        call(self.remote, "POST", "/admin/v1/api/diagnostics/playground/invoke", self.key, target, expect=401)
        call(self.remote, "POST", "/admin/playground/invoke", self.admin, target, expect=404)
        call(self.remote, "POST", "/admin/catalog/endpoints/physical/probe", self.admin, {}, expect=405)
        self.assertTrue(self.vendor.calls.empty())
        denied = call(self.remote, "POST", "/admin/v1/api/diagnostics/playground/invoke", self.admin, {**target,"applyCompatTransform":False})
        self.assertEqual(denied["httpStatus"],400)
        self.assertNotIn("private-relay", denied["bodyText"])
        self.assertEqual({k.lower(): v for k, v in denied["outboundHeaders"].items()}["x-custom-secret"],"[redacted]")
        self.vendor.calls.get(timeout=2)
        probe = confirmed_probe(self.remote, self.admin, "physical", "openai-chat")
        self.assertEqual(len(probe["cases"]),9)
        self.assertEqual(len({case["requestId"] for case in probe["cases"]}),9)
        verdicts = {case["field"]:case["status"] for case in probe["cases"]}
        self.assertEqual((verdicts["base_liveness"],verdicts["max_completion_tokens"],verdicts["stream_options.include_usage"]), ("pass","fail","pass"))
        while not self.vendor.calls.empty():
            self.vendor.calls.get()
        self.assertEqual(call(self.embedded,"GET","/admin/catalog/endpoints/physical/probe",self.admin)["requestId"],probe["requestId"])
        compat = {"stripFields":["reasoning_effort"], "rewriteRules":["role: developer -> system","max_completion_tokens -> max_tokens"]}
        configure("/admin/catalog/endpoints/physical/compat-transform", compat)
        self.sync_catalog()
        for gateway in (self.embedded, self.remote):
            end = time.monotonic() + 10
            while time.monotonic() < end:
                result = call(gateway,"POST","/admin/v1/api/diagnostics/playground/invoke",self.admin,{**target,"features":["role: developer","reasoning_effort","max_completion_tokens"]})
                wire = self.vendor.calls.get(timeout=2)[1]
                if result["ok"]:
                    break
                time.sleep(.1)
            self.assertTrue(result["ok"])
            self.assertEqual(wire["messages"][0]["role"], "system")
            self.assertNotIn("reasoning_effort",wire)
            self.assertNotIn("max_completion_tokens",wire)
            self.assertEqual(result["outboundBody"],wire)
            self.assertEqual(result["usage"]["completionTokens"],2)
            self.assertEqual(-1, result["ttftMs"])
        end = time.monotonic() + 15
        while time.monotonic() < end:
            try:
                bill = call(self.remote, "GET", "/admin/billing/requests/" + result["requestId"], self.admin)
                audit = call(self.embedded, "GET", "/admin/observability/requests/" + denied["requestId"] + "/inference", self.admin)
                by_kind = {row["event"]: row.get("logText", "") for row in audit["events"]}
                if (bill["sale_status"] == "priced" and Decimal(bill["sale_amount"]) == 2 and len(bill["attempts"]) == 1
                        and "chat_requesting" in by_kind and "send_to_provider" in by_kind
                        and "private-relay" in by_kind.get("received_no_stream_info", "")):
                    break
            except AssertionError:
                pass
            time.sleep(.15)
        else:
            self.fail("Control did not receive the charged diagnostic, original call and original provider error")

    def test_rewrites_across_all_four_wire_protocols(self):
        check_rewrites(self)

    def wait_configured(self):
        for gateway in (self.embedded,self.remote):
            end = time.monotonic() + 12
            while time.monotonic() < end:
                call(gateway,"POST","/gateway/v1/chat/completions",self.key,{"model":"public","messages":[{"role":"user","content":"hi"}]})
                if self.vendor.calls.get(timeout=2)[2].get("user-agent") == "operator-test":
                    break
                time.sleep(.1)
            else:
                self.fail("Protocol did not apply the new outbound snapshot")


if __name__ == "__main__":
    unittest.main()
