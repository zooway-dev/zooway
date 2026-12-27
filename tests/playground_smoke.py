"""First paid message on two cold snapshots. Only the local model simulators see a request."""
import json
import secrets
import unittest
import uuid
from decimal import Decimal

from accounts_smoke import AccountsFixture, WalletRecord, call, history_url
from chat_chain_smoke import post, read_sse_frame


class PlaygroundSmoke(AccountsFixture):
    # Both Gateways load their first snapshot before the user exists. Neither can rely on a timer
    # to discover the new key. Web sessions stay cached past a deliberate membership revocation.
    account_settings = {**AccountsFixture.account_settings, "refresh-interval": "2m", "snapshot-ttl": "5m",
                        "web-session-ttl": "1m"}
    route = "/gateway/v1/chat/completions"
    keys = "/portal/v1/api/account/keys"

    def setUp(self):
        super().setUp()
        self.account = f"/portal/v1/api/account/teams/{self.team}"
        self.playground = self.account + "/playground/v1/chat/completions"
        self.body = {"model": "chat", "max_tokens": 16, "messages": [{"role": "user", "content": "test"}]}

    def prepare_retail(self):
        def put(path, body):
            call(self.control, "PUT", "/admin/" + path, self.admin, body, expect=204)

        put("catalog/models/native", {"vendorId": "fixture", "displayName": "Native", "category": "chat",
                                      "contextWindow": 128, "maxOutputTokens": 64})
        call(self.control, "POST", "/admin/pricing/cards?id=experience", self.admin, {"currency": "CNY",
             "rates": {"cacheHit": "5", "cacheMiss": "5", "output": "0"}}, expect=201)
        call(self.control, "POST", "/admin/pricing/models?id=chat", self.admin,
             {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": "experience"}]}, expect=201)
        wallet = "billing/wallets/" + self.team
        put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        put(wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": "1", "reason": "fixture"})
        self.wait_for_published_catalog()

    def active_keys(self):
        return self.query_db(f"""SELECT id FROM account_api_key WHERE user_id='{uuid.UUID(self.user)}'
            AND team_id='{uuid.UUID(self.team)}' AND playground AND NOT diagnostic AND NOT deleted""").splitlines()

    def receipt(self, gateway, rid, session=None):
        return call(gateway, "GET", self.account + "/billing/requests/" + rid, session or self.session)

    def first_message(self):
        gate = self.upstreams["A"].stream.allow_usage
        gate.clear()
        try:
            payload = {**self.body, "stream": True, "stream_options": {"include_usage": True}}
            with post(self.embedded, self.playground, payload, {"Authorization": "Bearer " + self.session}) as response:
                self.assertEqual(200, response.status)
                self.assertEqual("text/event-stream", response.headers.get_content_type())
                rid = str(uuid.UUID(response.getheader("X-Request-Id")))
                self.assertIn(b"first token", read_sse_frame(response))
                self.assertFalse(gate.is_set())
                self.seen("A")
                initial = self.receipt(self.remote, rid)
                self.assertTrue(initial["ready"])
                self.assertFalse(initial["delivered"])
                self.assertEqual("playground", initial["credentialKind"])
                self.assertNotIn("keyId", initial)
                self.assertEqual("held", initial["holdState"])
                self.assertEqual("CNY", initial["holdCurrency"])
                self.assertEqual(Decimal("0.00064"), Decimal(initial["holdAmount"]))
                self.assertEqual("-1", initial["saleAmount"])
                gate.set()
                tail = response.read()
                self.assertIn(b'"usage"', tail)
                self.assertIn(b"[DONE]", tail)
                return rid
        finally:
            gate.set()

    def assert_paid(self, rid):
        cost = Decimal("0.0005")
        self.assert_wallet_records({rid: WalletRecord(16, Decimal("0.00064"), "settled", "priced", cost, 1, -cost)})
        receipt = self.receipt(self.embedded, rid)
        self.assertTrue(receipt["ready"])
        self.assertEqual(rid, receipt["requestId"])
        self.assertEqual((self.team, "chat", "openai-chat", "playground", True),
                         tuple(receipt[k] for k in ("teamId", "publicModel", "protocol", "credentialKind", "delivered")))
        self.assertEqual(("settled", "priced", "CNY"), (receipt["holdState"], receipt["saleStatus"], receipt["saleCurrency"]))
        self.assertTrue(receipt["holdWalletBacked"])
        self.assertEqual(cost, Decimal(receipt["saleAmount"]))
        self.assertFalse({"digest", "apiKey", "keyId", "purchaseAmount"} & receipt.keys())

    def check_target(self, rid):
        path = history_url(f"/admin/billing/requests?teamId={self.team}&publicModel=chat&protocol=openai-chat&size=1")
        result = call(self.remote, "GET", path + "&credentialKind=playground&endpointId=A", self.admin)
        self.assertEqual(1, result["total"])
        row, = result["items"]
        self.assertEqual(rid, row["requestId"])
        self.assertTrue(row["delivered"])
        self.assertEqual("A", row["deliveredEndpointId"])
        for unrelated in ("credentialKind=personal", "endpointId=B"):
            self.assertEqual(0, call(self.remote, "GET", path + "&" + unrelated, self.admin)["total"])

    def check_peer(self, rid):
        name, password = secrets.token_hex(8), secrets.token_urlsafe(24)
        user = self.admin_post("users", {"login": name, "password": password})
        call(self.control, "PUT", f"/admin/accounts/teams/{self.team}/members/{user}", self.admin, expect=204)
        peer = call(self.control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": password})
        self.assertEqual({"ready": False}, self.receipt(self.remote, rid, peer["sessionToken"]))

    def test_first_sse_and_remote_json_reuse_one_hidden_key_and_real_wallet(self):
        self.prepare_retail()
        self.assertEqual([], self.active_keys())
        self.assertEqual([], call(self.embedded, "GET", self.keys, self.session))
        call(self.embedded, "POST", self.route, self.session, self.body, expect=401)
        call(self.remote, "POST", self.playground, None, self.body, expect=401)
        self.assertEqual([], self.active_keys())
        first = self.first_message()
        self.assert_paid(first)
        self.check_target(first)
        hidden, = self.active_keys()
        self.assertEqual([], call(self.remote, "GET", self.keys, self.session))
        self.check_peer(first)

        # Exercise the optional manual key independently. This Pod has not refreshed its model
        # credentials yet, and must see both committed keys after the first direct chat.
        manual = self.key(keyTag="userapi-dev", allowedModels=["chat"])
        secret = manual["apiKey"]
        self.assertTrue(secret.startswith("sk-userapi-dev-") and len(secret) == 58)
        with post(self.remote, self.playground, self.body, {"Authorization": "Bearer " + self.session}) as response:
            self.assertEqual(200, response.status)
            self.assertEqual("application/json", response.headers.get_content_type())
            second = str(uuid.UUID(response.getheader("X-Request-Id")))
            self.assertEqual("hello", json.loads(response.read())["choices"][0]["message"]["content"])
        self.seen("A")
        self.assertNotEqual(first, second)
        self.assertEqual([hidden], self.active_keys())
        self.assert_paid(second)
        self.assertEqual("2", self.query_db(f"""SELECT count(*) FROM billing_request WHERE request_id IN
            ('{uuid.UUID(first)}','{uuid.UUID(second)}') AND key_id='{uuid.UUID(hidden)}' AND NOT deleted"""))
        visible, = call(self.remote, "GET", self.keys, self.session)
        self.assertEqual(manual["id"], visible["id"])
        self.assertEqual(secret[:-39] + "••••" + secret[-4:], visible["keyPrefix"])
        self.assertNotIn(secret, json.dumps(visible))
        call(self.remote, "POST", self.playground, secret, self.body, expect=401)
        call(self.remote, "POST", self.route, secret, {**self.body, "model": "second"}, expect=403)
        call(self.control, "DELETE", self.membership, self.admin, expect=204)
        self.assertEqual([], self.active_keys())
        for port in (self.embedded, self.remote):
            call(port, "POST", self.playground, self.session, self.body, expect=403)
        self.seen("")


if __name__ == "__main__":
    unittest.main(verbosity=2)
