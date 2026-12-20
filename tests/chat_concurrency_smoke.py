"""Kubernetes regression for two independently addressed Gateways, one Protocol and a controllable supplier."""
import collections
import base64
import concurrent.futures
import http.client
import json
from decimal import Decimal
import os
import secrets
import sys
import threading
import time
import unittest
import uuid
from contextlib import ExitStack, closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from page_api import bootstrap_session, page_path, page_reply


class Supplier(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        if code == 429:
            self.send_header("Retry-After", "7")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.reply(200, list(self.server.calls))

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/release":
            self.server.gates.setdefault(body["tag"], threading.Event()).set()
            return self.reply(200, {})
        endpoint = self.path.split("/")[1]
        tag = body["messages"][0]["content"]
        self.server.calls.append((tag, endpoint))
        if tag.startswith("retry-hold/wallet-") and (body.get("max_tokens") != 2 or
                body.get("stream_options", {}).get("include_usage") is not True or
                self.headers.get("X-Gateway-Prepaid-Max-Output-Tokens") is not None):
            return self.reply(400, {"error": {"message": "supplier received an incorrect prepaid request"}})
        action = tag.split("/", 1)[0]
        if action == "retry-hold" and endpoint == "a":
            return self.reply(429, {"error": {"message": tag}})
        if (action.startswith("status-") and endpoint == "a") or (action.startswith("bstatus-") and endpoint == "b"):
            return self.reply(int(action.split("-")[1]), {"error": {"message": tag, "origin": endpoint}})
        if not body.get("stream"):
            return self.reply(200, {"id": endpoint, "model": "native", "choices": [{"message": {"content": endpoint}}],
                                   "usage": {"prompt_tokens": 3, "completion_tokens": 1, "total_tokens": 4,
                                             "prompt_tokens_details": {"cached_tokens": 0}}})
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        chunk = {"id": endpoint, "model": "native", "choices": [{"delta": {"content": endpoint}}]}
        self.wfile.write(b"data: " + json.dumps(chunk).encode() + b"\n\n")
        self.wfile.flush()
        if action in {"hold", "broken", "retry-hold"}:
            self.server.gates.setdefault(tag, threading.Event()).wait(250)
        if action == "broken":
            self.wfile.write(b"data: invalid-json\n\n")
        else:
            self.wfile.write(b'data: {"id":"end","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4,'
                             b'"prompt_tokens_details":{"cached_tokens":0}}}\n\ndata: [DONE]\n\n')


def open_request(base, method, path, token=None, body=None, extra_headers=None):
    url = urlsplit(base)
    conn = http.client.HTTPConnection(url.hostname, url.port, timeout=15)
    headers = {"Content-Type": "application/json", **(extra_headers or {})}
    if token:
        headers["Authorization"] = "Bearer " + token
    try:
        conn.request(method, path, json.dumps(body).encode() if body is not None else None, headers)
        return conn, conn.getresponse()
    except BaseException:
        conn.close()
        raise


def json_call(base, method, path, token=None, body=None, status=200):
    conn, res = open_request(base, method, path, token, body)
    try:
        data = res.read()
        if page_path(path):
            result = page_reply(res, data)
            code = 200 if status in (201, 204) else status
            assert result["code"] == code, (method, path, code, result["code"], result["message"])
            return result["data"]
        if res.status != status:
            raise AssertionError((path, res.status, data[:400]))
        return json.loads(data) if data else None
    finally:
        conn.close()


def wait_for_published_model(gateway, key, model):
    # K8s Service routing and the newly issued Key must both be ready before the first measured call.
    deadline = time.monotonic() + 30
    last = None
    while time.monotonic() < deadline:
        try:
            conn, response = open_request(gateway, "GET", "/gateway/v1/models", key)
            with closing(conn), response:
                body = response.read()
                last = response.status
                if last == 200 and any(m["id"] == model for m in json.loads(body)["data"]):
                    return
                if last not in (200, 401, 503):
                    raise AssertionError((gateway, last, body[:200]))
        except (ConnectionError, TimeoutError) as error:
            last = type(error).__name__
        time.sleep(.2)
    raise AssertionError(f"{gateway} did not publish {model} for the new Key, last result {last}")


class TwoGateways(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.control = os.environ["CHAT_TEST_CONTROL"]
        cls.gateways = os.environ["CHAT_TEST_GATEWAYS"].split(",")
        assert len(set(cls.gateways)) == 2
        cls.mock = os.environ["CHAT_TEST_MOCK"]
        control = urlsplit(cls.control)
        cls.admin = bootstrap_session(control.hostname, control.port, os.environ["CONTROL_ACCOUNTS_ADMIN_TOKEN"])
        def put(path, body):
            json_call(cls.control, "PUT", path, cls.admin, body, 204)
        put("/admin/catalog/vendors/fixture", {"name": "Fixture"})
        put("/admin/catalog/models/native", {"vendorId": "fixture", "displayName": "Native", "category": "chat"})
        for ep in ("a", "b"):
            put("/admin/catalog/providers/" + ep, {"name": ep, "baseUrl": cls.mock + "/" + ep, "apiKeyEnv": "MOCK_MODEL_KEY"})
            for endpoint_id in (ep, ep + "-shared"):
                put("/admin/catalog/endpoints/" + endpoint_id, {"providerId": ep, "modelId": "native", "protocols": ["openai-chat"]})
        put("/admin/catalog/endpoints/native-media", {"providerId": "b", "modelId": "native",
                                                     "protocols": ["openai-images", "dashscope-video", "dashscope-realtime"]})
        publications = {"two": ["a", "b"], "one": ["a"], "one-b": ["b"], "reverse": ["b", "a"],
                        "shared": ["a-shared", "b-shared"], "media": ["native-media"]}
        for alias, endpoints in publications.items():
            put("/admin/catalog/publications/" + alias, {"modelId": "native", "endpoints": [{"endpointId": ep} for ep in endpoints]})
        login, password = secrets.token_hex(8), secrets.token_urlsafe(24)
        user = json_call(cls.control, "POST", "/admin/accounts/users", cls.admin, {"login": login, "password": password}, 201)["id"]
        team = json_call(cls.control, "POST", "/admin/accounts/teams", cls.admin, {"name": login, "billingMode": "POSTPAID"}, 201)["id"]
        put(f"/admin/accounts/teams/{team}/members/{user}", {"teamAdmin": False})
        put(f"/admin/accounts/teams/{team}/models", {"models": list(publications)})
        session = json_call(cls.control, "POST", "/portal/v1/api/account/login", body={"login": login, "password": password})["sessionToken"]
        cls.team = team
        keys = [json_call(cls.control, "POST", "/portal/v1/api/account/keys", session,
                          {"teamId": team, "name": str(retry), "retryEnabled": retry}, 201) for retry in (False, True)]
        cls.other_team = json_call(cls.control, "POST", "/admin/accounts/teams", cls.admin, {"name": login + "-other", "billingMode": "POSTPAID"}, 201)["id"]
        put(f"/admin/accounts/teams/{cls.other_team}/members/{user}", {"teamAdmin": False})
        put(f"/admin/accounts/teams/{cls.other_team}/models", {"models": list(publications)})
        keys.append(json_call(cls.control, "POST", "/portal/v1/api/account/keys", session,
                              {"teamId": cls.other_team, "name": "other team"}, 201))
        cls.keys = [entry["apiKey"] for entry in keys]
        cls.key_ids = [entry["id"] for entry in keys]
        for gateway in cls.gateways:
            wait_for_published_model(gateway, cls.keys[1], "two")
        provider_limits = "/admin/provider-concurrency"
        json_call(cls.gateways[0], "PUT", provider_limits + "/upstream-a", cls.admin, {"total": 100, "endpoints": ["a"]}, 204)
        json_call(cls.gateways[1], "PUT", provider_limits + "/shared-account", cls.admin,
                  {"total": 1, "basePercent": 0, "endpoints": publications["shared"]}, 204)
        put("/admin/catalog/chat-failover", {"defaultStatuses": [429, 503], "endpointStatuses": {"b": [429]}})
        time.sleep(2.5)  # The test deployment refreshes both catalog and quota each second.

    def healthy(self):
        # These independent failover cases share real providers. Let a previous cooldown recover through a
        # successful public probe before deliberately breaking that provider again in the next case.
        time.sleep(.55)
        limit = time.monotonic() + 40
        while time.monotonic() < limit:
            states = json_call(self.control, "GET", "/admin/catalog/channel-health", self.admin)
            active = {ep: state for ep,state in states.items() if ep in ("a","b") and any(s["untilMs"] for s in state.values())}
            due = max((max(s["untilMs"], s["leaseUntilMs"]) for state in active.values() for s in state.values()), default=0)
            if due <= time.time() * 1000:
                # Control may already have accepted the probe while a Gateway still has the old view.
                # Each test that asserts A then B starts only after both public ports actually reach both sites.
                results = [self.health_request(gateway, model) for gateway in self.gateways for model in ("one", "one-b")]
                if all(status == 200 for status in results):
                    return
            time.sleep(.25)
        self.fail("Previous fixture fault did not recover: " + str(active))

    def health_request(self, gateway, model):
        conn, response = open_request(gateway, "POST", "/gateway/v1/chat/completions", self.keys[2],
                                      self.body(model, "health-" + model, False))
        with closing(conn), response:
            data = response.read()
            self.assertIn(response.status, (200, 503), data[:200])
            return response.status

    def setUp(self):
        self.healthy()

    @staticmethod
    def body(model, tag, stream):
        return {"model": model, "messages": [{"role": "user", "content": tag}], "stream": stream}

    def chat(self, pod, tag, key=1, model="two", expected=200):
        return json_call(self.gateways[pod], "POST", "/gateway/v1/chat/completions", self.keys[key],
                         self.body(model, tag, False), expected)

    def stream(self, pod, tag, model="two"):
        conn, res = open_request(self.gateways[pod], "POST", "/gateway/v1/chat/completions", self.keys[1], self.body(model, tag, True))
        self.addCleanup(conn.close)
        self.addCleanup(res.close)
        self.assertEqual(200, res.status, tag)
        line = res.readline()
        self.assertTrue(line.startswith(b"data: "), (tag, line[:180]))
        self.assertEqual(b"\n", res.readline())
        return conn, res, json.loads(line[6:])["id"]

    def release(self, tag):
        json_call(self.mock, "POST", "/release", body={"tag": tag})

    def seen(self, tag):
        return [ep for message, ep in json_call(self.mock, "GET", "/calls") if message == tag]

    def customer_limit(self, scope, target=None, limit=1, team_id=None, **policy):
        team_id = team_id or self.team
        rule_id = str(uuid.uuid5(uuid.UUID(team_id), scope + "/" + (target or "")))
        path = "/admin/accounts/customer-concurrency-limits/" + rule_id
        body = {"teamId": team_id, "scope": scope, "target": target, "limit": limit, **policy}
        json_call(self.gateways[0], "PUT", path, self.admin, body, 204)
        self.addCleanup(json_call, self.gateways[0], "DELETE", path, self.admin, None, 204)
        time.sleep(.35)  # Both gateways use a 250 ms authorization snapshot.
        return rule_id

    def denied_to_customer(self, pod, tag, scope, key=1, model="two"):
        result = self.chat(pod, tag, key=key, model=model, expected=429)
        self.assertEqual("rate_limit_error", result["error"]["type"])
        self.assertIn("scope=" + scope, result["error"]["message"])
        self.assertEqual([], self.seen(tag))

    def test_1_shared_capacity_and_detached_sse(self):
        with ExitStack() as held:
            for i, pod in enumerate([0] * 40 + [1] * 40 + [0] * 20):
                tag = "hold/" + str(i)
                conn, res, origin = self.stream(pod, tag, "one")
                held.callback(conn.close)
                held.callback(res.close)
                held.callback(self.release, tag)
                self.assertEqual("a", origin, f"A rejected active request {i+1}")
                if i == 99:
                    # Drop the external connection; A retains the original POST until explicitly released.
                    request_id = res.getheader("X-Request-Id")
                    self.assertTrue(request_id)
                    res.close()
                    conn.close()
            for pod in (0, 1):
                tag = "overflow/" + str(pod)
                self.assertEqual("b", self.chat(pod, tag, key=0)["id"])
                self.assertEqual(["b"], self.seen(tag))
                full = "full/" + str(pod)
                self.chat(pod, full, model="one", expected=503)
                self.assertEqual([], self.seen(full))
            self.chat(1, "same-provider-other-contract", key=2, model="one", expected=503)
            self.assertEqual([], self.seen("same-provider-other-contract"))
            self.assertEqual("b", self.chat(1, "other-contract-can-use-b", key=2)["id"])
            self.customer_limit("endpoint", "b", limit=0, team_id=self.other_team)
            self.chat(1, "other-contract-only-eligible-provider-full", key=2, model="reverse", expected=503)
            self.assertEqual([], self.seen("other-contract-only-eligible-provider-full"))
            # B rejected the request and the only remaining endpoint is full. Preserve B's public response.
            tag = "bstatus-429/no-alternative"
            conn, failure = open_request(self.gateways[1], "POST", "/gateway/v1/chat/completions", self.keys[1], self.body("reverse", tag, False))
            try:
                self.assertEqual(429, failure.status)
                self.assertEqual("7", failure.getheader("Retry-After"))
                self.assertEqual(tag, json.loads(failure.read())["error"]["message"])
            finally:
                conn.close()
            self.assertEqual(["b"], self.seen(tag))
            self.release("hold/99")
            for i in range(30):
                if self.chat(0, "returned/" + str(i), key=0)["id"] == "a":
                    break
                time.sleep(.15)
            else:
                self.fail("Gateway did not release the detached attempt when Protocol finished")
            self.assertEqual(["a"], self.seen("hold/99"))
            print(json.dumps({"detachedRequestId": request_id}), flush=True)

    def test_2_key_status_and_sse_commit(self):
        for pod in (0, 1):
            for status, enabled, expected in ((429, True, 200), (503, True, 200), (502, True, 502), (429, False, 429)):
                self.healthy()
                tag = f"status-{status}/{int(enabled)}/{pod}"
                result = self.chat(pod, tag, key=int(enabled), expected=expected)
                if expected == 200:
                    self.assertEqual("b", result["id"])
                    self.assertEqual(["a", "b"], self.seen(tag))
                else:
                    self.assertEqual(tag, result["error"]["message"])
                    self.assertEqual(["a"], self.seen(tag))
            self.healthy()
            tag = "bstatus-503/override/" + str(pod)
            self.chat(pod, tag, model="reverse", expected=503)
            self.assertEqual(["b"], self.seen(tag))
            tag = "status-503/stream/" + str(pod)
            _, res, origin = self.stream(pod, tag)
            self.assertEqual("b", origin)
            self.assertIn(b"[DONE]", res.read())
            self.assertEqual(["a", "b"], self.seen(tag))
            self.healthy()
            broken = "broken/" + str(pod)
            _, res, origin = self.stream(pod, broken)
            self.assertEqual("a", origin)
            self.release(broken)
            try:
                tail = res.read()
            except http.client.IncompleteRead as error:
                tail = error.partial
            self.assertNotIn(b"[DONE]", tail)
            self.assertEqual(["a"], self.seen(broken))

    def test_3_retry_reuses_single_shared_slot(self):
        tag = "status-429/single-slot"
        self.assertEqual("b", self.chat(0, tag, model="shared")["id"])
        self.assertEqual(["a", "b"], self.seen(tag))

    def test_4_cold_key_survives_disconnect_and_moves_to_another_pod(self):
        self.customer_limit("api_key", self.key_ids[1])
        tag = "hold/customer-key"
        conn, response, origin = self.stream(0, tag, "one-b")
        self.addCleanup(self.release, tag)
        self.assertEqual("b", origin)
        response.close()
        conn.close()
        self.denied_to_customer(1, "customer-key-still-running", "api_key", model="one-b")
        self.assertEqual("b", self.chat(1, "same-team-other-key", key=0, model="one-b")["id"])
        self.release(tag)
        # The original Protocol call can still be reading its final bytes when the supplier opens the gate.
        for i in range(30):
            conn, result = open_request(self.gateways[1], "POST", "/gateway/v1/chat/completions", self.keys[1],
                                        self.body("one-b", "after-customer-key-" + str(i), False))
            with closing(conn), result:
                if result.status == 200:
                    self.assertEqual("b", json.loads(result.read())["id"])
                    break
                self.assertEqual(429, result.status)
            time.sleep(.1)
        else:
            self.fail("The ended cold Key could not move to the other Gateway Pod")
        self.assertEqual(["b"], self.seen(tag))

    def test_5_customer_request_slots_survive_a_switch(self):
        self.customer_limit("team")
        self.customer_limit("api_key", self.key_ids[1])
        self.customer_limit("public_model", "two")
        self.customer_limit("endpoint", "a")
        self.customer_limit("endpoint", "b")
        tag = "retry-hold/customer-scopes"
        _, res, origin = self.stream(1, tag)
        self.addCleanup(self.release, tag)
        self.assertEqual("b", origin)
        self.assertEqual(["a", "b"], self.seen(tag))
        self.denied_to_customer(0, "other-key-and-model-same-account", "team", key=0, model="reverse")
        # While Pod B streams B's response, Pod A must see the same team slot on all three native execution paths.
        base = self.gateways[0]
        json_call(base, "POST", "/gateway/v1/images/generations", self.keys[0], {"model": "media", "prompt": "held by chat"}, 429)
        json_call(base, "POST", "/gateway/api/v1/services/aigc/video-generation/video-synthesis", self.keys[0],
                  {"model": "media", "input": {"prompt": "held by chat"}}, 429)
        headers = {"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                   "Sec-WebSocket-Key": base64.b64encode(os.urandom(16)).decode()}
        conn, denied = open_request(base, "GET", "/gateway/v1/realtime?model=media", self.keys[0], extra_headers=headers)
        with closing(conn), denied:
            self.assertEqual(429, denied.status)
        self.assertEqual("b", self.chat(0, "other-contract-team", key=2, model="one-b")["id"])
        self.release(tag)
        self.assertIn(b"[DONE]", res.read())

    def test_6_customer_endpoint_can_skip_to_another_provider(self):
        self.customer_limit("endpoint", "b")
        tag = "hold/customer-endpoint"
        _, res, origin = self.stream(0, tag, "one-b")
        self.addCleanup(self.release, tag)
        self.assertEqual("b", origin)
        self.denied_to_customer(1, "customer-endpoint-only-b", "endpoint", key=0, model="one-b")
        self.assertEqual("a", self.chat(1, "customer-endpoint-skip-b", key=0, model="reverse")["id"])
        self.assertEqual(["a"], self.seen("customer-endpoint-skip-b"))
        self.assertEqual("b", self.chat(1, "customer-endpoint-other-team", key=2, model="one-b")["id"])
        self.release(tag)
        self.assertIn(b"[DONE]", res.read())

    def test_7_public_model_limit_and_hot_key(self):
        self.customer_limit("public_model", "reverse")
        hot_key_rule = self.customer_limit("api_key", self.key_ids[1], limit=4, preallocatePercent=50, batchSize=2)
        with ExitStack() as open_streams:
            for i, (pod, model) in enumerate([(0, "reverse"), (0, "one-b"), (1, "one-b"), (1, "one-b")]):
                tag = "hold/hot-key-" + str(i)
                _, _, origin = self.stream(pod, tag, model)
                open_streams.callback(self.release, tag)
                self.assertEqual("b", origin)
                if i == 0:
                    self.denied_to_customer(1, "same-model-other-key", "public_model", key=0, model="reverse")
                    self.assertEqual("b", self.chat(1, "other-model-same-endpoint", key=0, model="one-b")["id"])
            self.denied_to_customer(0, "hot-key-at-global-limit", "api_key", model="one-b")
            self.assertEqual("b", self.chat(1, "hot-key-unrelated-key", key=0, model="one-b")["id"])
        print(json.dumps({"hotKeyRuleId": hot_key_rule}), flush=True)

    def test_8_business_pool_constrains_every_attempt(self):
        base = self.gateways[0]
        for business, endpoints in [(None, ["a", "b"]), ("support", ["b", "a"]), ("offline", ["a"])]:
            rule = "/admin/accounts/business-pools/" + str(uuid.uuid4())
            payload = {"teamId": self.team, "publicModel": "two", "api": "openai-chat", "endpoints": endpoints}
            if business:
                payload["businessId"] = business
            json_call(base, "PUT", rule, self.admin, payload, 204)
            self.addCleanup(json_call, base, "DELETE", rule, self.admin, None, 204)
        time.sleep(.4)
        for pod, business, status, expected in [(0, "support", 200, ["b"]), (1, "offline", 429, ["a"]),
                                                 (0, "unknown", 404, [])]:
            tag = "status-429/business-" + business
            conn, response = open_request(self.gateways[pod], "POST", "/gateway/v1/chat/completions", self.keys[1],
                                          self.body("two", tag, False), {"X-Business-Id": business})
            with closing(conn), response:
                self.assertEqual(status, response.status, response.read()[:200])
            self.assertEqual(expected, self.seen(tag))

    def wallet_state(self, balance, reserved):
        path = "/admin/billing/wallets/" + self.team
        for _ in range(120):
            row = json_call(self.gateways[1], "GET", path, self.admin)
            if (Decimal(row["balance"]), Decimal(row["reserved"]), Decimal(row["available"])) == (balance, reserved, balance - reserved):
                return
            time.sleep(.2)
        self.fail(f"Expected balance {balance}, reserved {reserved}; observed {row}")

    def test_9_prepaid_burst_holds_until_final_usage(self):
        base = self.gateways[0]
        wallet_path = "/admin/billing/wallets/" + self.team
        json_call(base, "PUT", "/admin/catalog/models/native", self.admin,
                  {"vendorId": "fixture", "displayName": "Native", "category": "chat", "contextWindow": 8, "maxOutputTokens": 2}, 204)
        json_call(base, "POST", "/admin/pricing/cards?id=wallet-card", self.admin,
                  {"currency": "CNY", "rates": {"cacheHit": "1000000", "cacheMiss": "1000000", "output": "1000000"}}, 201)
        json_call(base, "POST", "/admin/pricing/models?id=two", self.admin,
                  {"rules": [{"id": "default", "mode": "FIXED_LIST", "cardId": "wallet-card"}]}, 201)
        json_call(base, "PUT", wallet_path, self.admin, {"billingMode": "PREPAID", "currency": "CNY"}, 204)
        self.customer_limit("api_key", self.key_ids[0], limit=0)
        self.denied_to_customer(0, "blocked-key-before-wallet", "api_key", key=0)
        self.wallet_state(0, 0)
        entry = wallet_path + "/entries/" + str(uuid.uuid4())
        for _ in range(2):
            json_call(base, "PUT", entry, self.admin, {"currency": "CNY", "amount": "10", "reason": "test credit"}, 204)
        self.wallet_state(10, 0)
        # This fixture has no published media price or prepaid ceiling.
        json_call(base, "POST", "/gateway/v1/images/generations", self.keys[1], {"model": "media", "prompt": "prepaid image"}, 503)
        ws_headers = {"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                      "Sec-WebSocket-Key": base64.b64encode(os.urandom(16)).decode()}
        conn, response = open_request(self.gateways[1], "GET", "/gateway/v1/realtime?model=media", self.keys[1], extra_headers=ws_headers)
        with closing(conn), response:
            self.assertEqual(403, response.status)
        invalid = self.body("two", "invalid-prepaid", False) | {"n": 2}
        json_call(base, "POST", "/gateway/v1/chat/completions", self.keys[1], invalid, 400)
        self.assertEqual([], self.seen("invalid-prepaid"))
        self.wallet_state(10, 0)

        tags = ["retry-hold/wallet-" + str(i) for i in range(12)]
        start = threading.Barrier(len(tags))
        def call(i):
            start.wait(timeout=10)
            connection, response = open_request(self.gateways[i % 2], "POST", "/gateway/v1/chat/completions", self.keys[1],
                                                self.body("two", tags[i], True), {"X-Gateway-Prepaid-Max-Output-Tokens": "999999"})
            with closing(connection), response:
                if response.status == 200:
                    first = response.readline()
                    self.assertEqual("b", json.loads(first.removeprefix(b"data: "))["id"])
                    return response.status, response.getheader("X-Request-Id")
                self.assertEqual(402, response.status, response.read()[:250])
                return response.status, None
        with ExitStack() as held:
            for tag in tags:
                held.callback(self.release, tag)
            with concurrent.futures.ThreadPoolExecutor(max_workers=len(tags)) as workers:
                results = list(workers.map(call, range(len(tags))))
            self.assertEqual(1, sum(status == 200 for status, _ in results), results)
            for tag, (status, _) in zip(tags, results):
                self.assertEqual(["a", "b"] if status == 200 else [], self.seen(tag))
            self.wallet_state(10, 10)
            self.chat(1, "disconnected-wallet-still-held", expected=402)
            self.assertEqual([], self.seen("disconnected-wallet-still-held"))
        self.wallet_state(6, 0)
        winner = next(request_id for status, request_id in results if status == 200)
        json_call(base, "POST", "/admin/billing/requests/" + winner + "/recheck", self.admin, status=204)
        self.wallet_state(6, 0)
        print(json.dumps({"prepaidRequestId": winner}), flush=True)


    def test_z_only_one_half_open_sse_reaches_the_supplier(self):
        self.chat(0, "status-429/isolate-probe", key=2, model="one", expected=429)
        for _ in range(30):
            state = json_call(self.control, "GET", "/admin/catalog/channel-health", self.admin).get("a", {}).get("endpoint", {})
            if state.get("reason") == "RATE_LIMIT":
                break
            time.sleep(.1)
        self.assertEqual("RATE_LIMIT", state.get("reason"))
        time.sleep(.6)
        for pod in (0,1):
            self.chat(pod, "before-probe", key=2, model="one", expected=503)
        self.assertEqual([], self.seen("before-probe"))
        time.sleep(max(0, state["untilMs"] / 1000 - time.time() + .15))
        tag = "hold/k8s-probe"
        def race(i):
            conn,res = open_request(self.gateways[i % 2], "POST", "/gateway/v1/chat/completions", self.keys[2], self.body("one",tag,True))
            try:
                if res.status == 200:
                    self.assertEqual("a", json.loads(res.readline().removeprefix(b"data: "))["id"])
                    return 200, conn, res
                res.read()
                return res.status, None, None
            finally:
                if res.status != 200:
                    conn.close()
        with ExitStack() as active:
            active.callback(self.release, tag)
            with concurrent.futures.ThreadPoolExecutor(max_workers=24) as workers:
                results = list(workers.map(race, range(24)))
            for status,conn,res in results:
                if conn:
                    active.callback(conn.close)
                    active.callback(res.close)
            outcomes = collections.Counter(status for status,_,_ in results)
            self.assertEqual({200:1,503:23}, outcomes)
            self.assertEqual(["a"], self.seen(tag))
            self.release(tag)
            self.assertIn(b"[DONE]", next(res for _,_,res in results if res).read())
        print(json.dumps({"halfOpenRequests": 24, "halfOpenProviderPosts": 1}), flush=True)


if __name__ == "__main__":
    if sys.argv[1:] == ["--mock"]:
        server = ThreadingHTTPServer(("0.0.0.0", 8084), Supplier)
        server.calls, server.gates = collections.deque(), {}
        server.serve_forever()
    else:
        unittest.main()
