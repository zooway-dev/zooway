"""One real, operator-only model call across remote and embedded Gateways."""
import json
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from unittest.mock import patch

import accounts_smoke
from accounts_smoke import AccountsFixture, call, provision_operator
from chat_chain_smoke import USAGE, post
from local_mode_smoke import wait_for
from page_api import page_reply
from runtime_catalog_fixture import control_connection


ADMIN = "/admin/v1/api"
DIAGNOSTICS = ADMIN + "/diagnostics"
ENDPOINTS = DIAGNOSTICS + "/endpoints/"
FORGED = {"X-Gateway-Site-Trial": "true", "X-Internal-Billing-Mode": "off", "X-Request-Id": "external-id"}


class _TrialFixture(AccountsFixture):
    def operator(self, name, scope="catalog"):
        actor = provision_operator(self.remote, self.admin, "trial-" + name, [scope])
        return actor["sessionToken"]

    def revision(self):
        self.wait_for_published_catalog()
        return int(self.query_db("SELECT revision FROM catalog_global_policy WHERE id=1"))

    def trial(self, port, actor, endpoint, revision, *, expect=200, language="zh-CN"):
        return call(port, "POST", ENDPOINTS + endpoint + "/trial", actor, {"expectedRevision": revision},
                    headers={"Accept-Language": language}, expect=expect)

    def diagnostic_team(self):
        return str(uuid.UUID(self.query_db("SELECT diagnostic_team_id FROM operator_system_state")))

    def single_post(self, provider):
        path, body, headers, _ = self.upstreams[provider].calls.get(timeout=2)
        self.assertEqual(path, "/chat/completions")
        self.assertEqual(body["model"], "native")
        self.assertIs(body.get("stream", False), False)
        self.assertEqual(body.get("max_tokens", body.get("max_completion_tokens")), 128)
        self.assertNotIn("tools", body)
        self.assertEqual(len(body["messages"]), 1)
        self.assertEqual(body["messages"][0]["role"], "user")
        self.assertNotIn("X-Gateway-Site-Trial", headers)
        self.seen("")
        return body["messages"][0]["content"]

    def receipt(self, result, endpoint, expected_amount, defaulted):
        self.assertEqual(set(result), {"ok", "reply", "requestId", "durationMs", "costStatus", "usage"})
        self.assertTrue(result["ok"])
        self.assertEqual(result["reply"], "hello")
        self.assertEqual(result["usage"], {"promptTokens": 100, "completionTokens": 12})
        self.assertEqual(result["costStatus"], "missing_price" if defaulted else "pending")
        child = str(uuid.UUID(result["requestId"]))
        # The parent is the named operator's audit row, the child a separately authenticated real model POST.
        sql = f"""SELECT json_build_array(a.endpoint_id,a.cache_hit,a.cache_miss,a.output_tokens,
                      a.purchase_amount,coalesce(a.purchase_quote->>'priceSource'='DEFAULT_ZERO',false),
                      r.sale_status,r.sale_quote->>'reason',r.hold_state,d.request_id)
                  FROM billing_request r JOIN billing_attempt a USING(request_id,ledger_week)
                  JOIN billing_evidence b ON b.request_id=r.request_id AND b.event='request_outcome'
                  JOIN operator_audit d ON d.request_id=b.payload->>'diagnosticRequestId' AND d.team_id=r.team_id
                    AND d.summary->>'keyId'=r.key_id::text AND d.target_id=a.endpoint_id
                  WHERE r.request_id='{child}' AND d.action='diagnostics.trial_authorized' AND d.http_status=200
                    AND a.purchase_status='priced' AND r.sale_status='not_billable'"""
        data = wait_for(lambda: self.query_db(sql), bool, "trial audit with actual usage and procurement")
        *facts, parent = json.loads(data, parse_float=Decimal)
        self.assertEqual(facts, [endpoint, 80, 20, 12, expected_amount, defaulted, "not_billable", "site_trial", "none"])
        self.assertNotEqual(str(uuid.UUID(parent)), child)
        self.assertEqual(self.query_db(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{child}'"), "0")

    def price(self, endpoint, card, rates):
        call(self.remote, "POST", ADMIN + "/pricing/cards?id=" + card, self.admin,
             {"currency": "CNY", "rates": rates}, expect=201)
        call(self.remote, "POST", ADMIN + "/pricing/endpoints?id=" + endpoint + "&purpose=PURCHASE", self.admin,
             {"mode": "CARD", "cardId": card}, expect=201)


class M1TrialSmoke(_TrialFixture):
    def test_unpublished_endpoint_is_private_in_both_modes_and_zero_is_known(self):
        endpoint = "m1-private"
        actor = self.operator("private")
        key = self.key()["apiKey"]
        self.wait_for_chat_key(key)
        call(self.remote, "PUT", ADMIN + "/catalog/endpoints/" + endpoint, self.admin,
             {"modelId": "native", "providerId": "B", "protocols": ["openai-chat"], "upstreamModel": "native"}, expect=204)
        wait_for(lambda: self.query_db("SELECT 'openai-chat'=ANY(approved_protocols) FROM catalog_endpoint WHERE id='m1-private'"),
                 lambda checked: checked == "t", "Protocol verification of the private endpoint")
        # Submit immediately after Protocol approval, before independent Gateway snapshots necessarily agree.
        revision = int(self.query_db("SELECT revision FROM catalog_global_policy WHERE id=1"))
        for port, language in ((self.remote, "en"), (self.embedded, "zh-CN")):
            result = self.trial(port, actor, endpoint, str(revision), language=language)
            prompt = self.single_post("B")
            self.assertEqual(prompt.isascii(), language == "en")
            self.receipt(result, endpoint, 0, True)
            call(port, "POST", "/gateway/v1/chat/completions", key,
                 {"model": "native", "messages": [{"role": "user", "content": "test"}]}, headers=FORGED, expect=403)
        self.trial(self.remote, actor, endpoint, revision - 1, expect=409)
        call(self.embedded, "POST", DIAGNOSTICS + "/playground/invoke", actor, {"endpointId": endpoint}, expect=404)
        self.seen("")
        self.price(endpoint, "trial-explicit-zero", {"cacheHit": "0", "cacheMiss": "0", "output": "0"})
        result = self.trial(self.remote, actor, endpoint, self.revision())
        self.single_post("B")
        self.receipt(result, endpoint, 0, False)
        self.assertEqual(self.query_db("SELECT count(*) FROM catalog_publication_endpoint WHERE endpoint_id='m1-private'"), "0")

    def test_denied_publications_cannot_be_treated_as_unpublished(self):
        actor = self.operator("selection")
        denied = self.operator("audit", "audit")
        revision = self.revision()
        self.trial(self.remote, None, "C", revision, expect=401)
        self.trial(self.embedded, denied, "C", revision, expect=403)
        path = ENDPOINTS + "C/trial"
        call(self.remote, "POST", path, actor, {"expectedRevision": revision, "prompt": "caller text"}, expect=400)
        aliases = ["chat", "hidden", "second"]
        scope = ADMIN + "/accounts/teams/" + self.diagnostic_team() + "/models"
        call(self.remote, "PUT", scope, self.admin, {"deniedModels": aliases, "expectedDeniedModels": []}, expect=204)
        self.addCleanup(call, self.remote, "PUT", scope, self.admin,
                        {"deniedModels": [], "expectedDeniedModels": aliases}, expect=204)
        self.trial(self.embedded, actor, "C", self.revision(), expect=403)
        self.seen("")

    def test_failed_route_never_changes_supplier_or_retries_and_missing_usage_stays_pending(self):
        actor = self.operator("failure")
        revision = self.revision()
        self.upstreams["A"].json_reply = 503, {"error": {"message": "private-upstream-message"}}
        error = self.trial(self.remote, actor, "A", revision, expect=502)
        self.assertNotIn("private-upstream-message", error["message"])
        self.single_post("A")
        self.upstreams["B"].json_reply = 200, {"id": "empty", "model": "native", "choices": [], "usage": USAGE}
        self.trial(self.embedded, actor, "B", revision, expect=502)
        self.single_post("B")
        self.upstreams["C"].json_reply = 200, {"id": "unmetered", "model": "native", "object": "chat.completion",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}]}
        reply = self.trial(self.remote, actor, "C", revision)
        self.assertNotIn("usage", reply)
        self.single_post("C")
        request = str(uuid.UUID(reply["requestId"]))
        wait_for(lambda: self.query_db(f"""SELECT count(*) FROM billing_attempt a
                JOIN billing_request r USING (request_id,ledger_week)
                WHERE a.request_id='{request}' AND a.purchase_status='missing_usage' AND a.purchase_amount=-1
                  AND r.sale_status='not_billable' AND r.sale_quote->>'reason'='site_trial' AND r.hold_state='none'"""),
                 lambda count: count == "1", "unreported usage stays pending only on the purchase side")
        self.assertEqual(self.query_db(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}'"), "0")

    def test_rate_is_per_operator_and_shared_across_gateways(self):
        actor = self.operator("rate")
        revision = self.revision()
        self.trial(self.remote, actor, "B", revision)
        self.single_post("B")

        def attempt(port):
            with post(port, ENDPOINTS + "B/trial", {"expectedRevision": revision},
                      {"Authorization": "Bearer " + actor}) as response:
                return page_reply(response, response.read())["code"]

        with ThreadPoolExecutor(max_workers=3) as pool:
            codes = list(pool.map(attempt, [self.embedded, self.remote, self.embedded]))
        self.assertEqual(sorted(codes), [200, 200, 429])
        self.seen("BB")
        self.trial(self.remote, actor, "C", revision, expect=429)
        self.trial(self.embedded, self.operator("other"), "C", revision)
        self.single_post("C")

    def test_trial_does_not_exempt_playground_or_full_checkup_from_the_wallet(self):
        actor = self.operator("wallet")
        wallet = ADMIN + "/billing/wallets/" + self.diagnostic_team()
        call(self.remote, "PUT", wallet, self.admin, {"billingMode": "PREPAID", "currency": "CNY"}, expect=204)
        self.addCleanup(call, self.remote, "PUT", wallet, self.admin, {"billingMode": "POSTPAID"}, expect=204)
        call(self.remote, "PUT", ADMIN + "/catalog/models/native", self.admin,
             {"contextWindow": 4096, "maxOutputTokens": 256}, expect=204)
        self.price("A", "trial-exact", {"cacheHit": "0.125000000000001", "cacheMiss": "0.4", "output": "0.8"})
        call(self.remote, "POST", ADMIN + "/pricing/models?id=chat", self.admin,
             {"rules": [{"id": "trial-retail", "mode": "FIXED_LIST", "cardId": "trial-exact"}]}, expect=201)
        revision = self.revision()
        result = self.trial(self.embedded, actor, "A", revision)
        self.single_post("A")
        self.receipt(result, "A", Decimal("0.00002760000000000008"), False)
        call(self.remote, "POST", DIAGNOSTICS + "/playground/invoke", actor,
             {"publicModel": "chat", "endpointId": "A"}, headers=FORGED, expect=402)
        body = {"protocol": "openai-chat", "publicModel": "chat"}
        quote = call(self.embedded, "POST", ENDPOINTS + "A/estimate", actor, body)["estimate"]
        self.assertTrue(quote["insufficientFunds"])
        call(self.embedded, "POST", ENDPOINTS + "A/probe", actor,
             {**body, "confirmation": quote}, headers=FORGED, expect=402)
        self.seen("")


class M1TrialSyncSmoke(_TrialFixture):
    @classmethod
    def start_services(cls, resources):
        def factory_connection(port, token):
            # AccountsFixture shares this setting across Protocol and both Gateways.
            settings = control_connection(port, token)
            del settings["CONTROL_CATALOG_REFRESH_INTERVAL"]
            return settings

        with patch.object(accounts_smoke, "control_connection", factory_connection):
            super().start_services(resources)

    def assert_private(self, endpoint, trials):
        self.assertEqual(self.query_db(f"""SELECT count(*) FROM catalog_publication_endpoint
            WHERE endpoint_id='{endpoint}'"""), "0")
        self.assertEqual(self.query_db(f"""SELECT count(*) FROM operator_audit
            WHERE action='diagnostics.trial_authorized' AND target_id='{endpoint}' AND NOT deleted"""), str(trials))

    def test_first_click_syncs_private_route_at_factory_refresh_interval(self):
        denied = self.operator("sync-denied", "audit")
        for first, peer, name, provider in ((self.remote, self.embedded, "remote", "A"),
                                            (self.embedded, self.remote, "embedded", "B")):
            actor = self.operator("sync-" + name)
            endpoint = "m1-sync-" + name
            path = ADMIN + "/catalog/endpoints/" + endpoint
            sync = ENDPOINTS + endpoint + "/trial-sync"
            call(first, "PUT", path, actor, {"providerId": provider, "modelId": "native",
                 "protocols": ["openai-chat"], "upstreamModel": "native"}, expect=204)
            # Use the console's first read, even if validation is still pending. No polling or inference retry.
            revision = int(call(first, "GET", path, actor)["catalogRevision"])
            call(first, "POST", sync, denied, {"expectedRevision": revision}, expect=403)
            for completed, gateway in enumerate((first, peer)):
                self.assertIs(call(gateway, "POST", sync, actor, {"expectedRevision": revision}), True)
                detail = call(gateway, "GET", path, actor)
                self.assertEqual(detail["validationStatus"], "passed")
                self.assertIn("openai-chat", detail["approvedProtocols"])
                latest = int(detail["catalogRevision"])
                self.assertGreaterEqual(latest, revision)
                self.seen("")
                self.assert_private(endpoint, completed)
                result = self.trial(gateway, actor, endpoint, latest)
                self.single_post(provider)
                self.receipt(result, endpoint, 0, True)
                revision = latest
            self.trial(first, actor, endpoint, revision - 1, expect=409)
            self.seen("")
            self.assert_private(endpoint, 2)


if __name__ == "__main__":
    unittest.main()
