"""Exercise image and video spending against one wallet from embedded and remote Gateway Pods."""
import hashlib
import json
import secrets
import subprocess
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timezone
from decimal import Decimal
from pathlib import Path
from unittest.mock import patch
from urllib.parse import urlencode

from accounts_smoke import call, history_bounds, history_url, postgres, record_failure, wait_for_model_key
from archive_checks import wire
from bailian_media_smoke import IMAGE_MODEL, VIDEO_MODEL, OPENAI, NATIVE_VIDEO, VIDEO, TASKS, media_rows, reset_upstream, upstream
from chat_chain_smoke import HOST, gateway_pair, jsonl_rows, start_node
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from operations_checks import check_invoice
from runtime_catalog_fixture import control_connection


def share_cluster(case):
    """Only opt in tests which leave prices, limits, processes and deadlines alone."""
    case.share_cluster = True
    return case


class MediaPrepaidFixture(unittest.TestCase):
    gateway_overrides = {}
    control_overrides = {}
    controlled_gateways = False
    _shared = None

    def run(self, result=None):
        result = result or self.defaultTestResult()
        cls = type(self)
        self.shared = getattr(getattr(self, self._testMethodName), "share_cluster", False)
        # A shared cluster owns only service handles. Team, wallet, session and Key
        # always belong to the individual TestCase, including the first one.
        owner = cls if self.shared else self
        self.reusing = self.shared and cls._shared is not None
        if not self.reusing:
            owner.stack = ExitStack()
            owner.root = Path(__file__).resolve().parents[1] / "logs" / "media-wallet" / uuid.uuid4().hex[:12]
            self.root.mkdir(parents=True)
            print("Media wallet artifacts:", self.root, flush=True)
            if self.shared:
                cls._shared = self.stack
                cls.addClassCleanup(cls.close_shared)
        before = len(result.errors) + len(result.failures)
        try:
            super().run(result)
        finally:
            failures = result.errors + result.failures
            if len(failures) > before:
                if self.shared:
                    cls._shared = None
                error = AssertionError("Media regression failed")
                try:
                    record_failure(self.root, self, result)
                    if hasattr(self, "vendor"):
                        (self.root / "supplier.json").write_text(json.dumps([list(call[:3]) for call in self.vendor.calls]), encoding="utf-8")
                finally:
                    self.stack.__exit__(type(error), error, None)
            elif not self.shared:
                self.stack.close()
        return result

    @classmethod
    def close_shared(cls):
        if cls._shared is not None:
            cls._shared.close()
            cls._shared = None

    def setUp(self):
        self.case_started = datetime.now(timezone.utc).isoformat()
        if self.reusing:
            reset_upstream(self.vendor)
            self.key = self.create_team()
        else:
            self.start_cluster(type(self) if self.shared else self)
        _, self.container, self.docker = self.database
        for gateway in (self.a, self.b):
            wait_for_model_key(gateway, self.key, [IMAGE_MODEL, VIDEO_MODEL])

    def start_cluster(self, cluster):
        stack, root = self.stack, self.root
        cluster.vendor = stack.enter_context(upstream())
        # Keep the callable in its tuple so Python never binds it as a TestCase method.
        cluster.database = stack.enter_context(postgres(retain_on_failure=root, disposable=True))
        db, _, _ = cluster.database
        cluster.admin, internal, cluster.report_token = (secrets.token_urlsafe(32) for _ in range(3))
        cluster.control = start_node(stack, root, "control", "control", {
            **db, "CONTROL_ACCOUNTS_ENABLED": "true", "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin,
            "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal, "CONTROL_LOG_REPORT_ENABLED": "true",
            "CONTROL_LOG_REPORT_STORAGE": "postgresql", "ZOOWAY_LOG_REPORT_TOKEN": self.report_token, **self.control_overrides})
        self.configure_models()
        self.key = self.create_team()
        reporter = {"ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{self.control}",
                    "ZOOWAY_LOG_REPORT_TOKEN": self.report_token, "ZOOWAY_LOG_REPORT_INTERVAL": "100ms"}
        catalog = control_connection(self.control, internal)
        gateway = {**catalog, **reporter, "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal, "GATEWAY_ACCOUNTS_ENABLED": "true",
                   "GATEWAY_ACCOUNTS_CONTROL_URL": f"http://{HOST}:{self.control}", "GATEWAY_MEDIA_POLL_INTERVAL": "500ms",
                   "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms", "GATEWAY_TASKS_RECOVERY_INTERVAL": "500ms",
                   **self.gateway_overrides}
        a, b, (_, cluster.protocol_process) = stack.enter_context(gateway_pair(
            root, {**catalog, **reporter, **self.vendor.env}, {**gateway, **self.vendor.env}, gateway,
            controlled_protocol=True, controlled_gateways=self.controlled_gateways))
        if self.controlled_gateways:
            self.nodes = {"embedded": a, "remote": b}
            a, b = a[0], b[0]
        cluster.a, cluster.b = a, b

    def configure_models(self):
        self.configure_prices(IMAGE_MODEL, "openai-images", {"maxOutputImages": 2, "maxInputImages": 0},
                              {"imageOutput.qima_output_1k": 2, "imageOutput.qima_output_2k": 2})
        self.configure_prices(VIDEO_MODEL, "dashscope-video", {"maxVideoSeconds": 30, "maxInputImages": 0, "allowVideoInput": True},
                              {"videoSecond": 1})

    def configure_prices(self, model, api, limits, rates):
        endpoint = "bl-" + model
        card = "card-" + model
        def price(path, body):
            call(self.control, "POST", "/admin/pricing/" + path, self.admin, body, expect=201)
        price("cards?id=" + card, {"currency": "CNY", "rates": {"native": {k: str(v) for k, v in rates.items()}}})
        price("endpoints?id=" + endpoint + "&purpose=PURCHASE", {"cardId": card})
        price("models?id=" + model, {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": card}]})
        call(self.control, "PUT", f"/admin/pricing/prepaid-media/{endpoint}/{api}", self.admin, limits, expect=204)

    def create_team(self):
        name = "studio-" + secrets.token_hex(6)
        password = secrets.token_urlsafe(30)
        user = call(self.control, "POST", "/admin/accounts/users", self.admin,
                    {"login": name, "password": password}, expect=201)["id"]
        team = call(self.control, "POST", "/admin/accounts/teams", self.admin, {"name": name}, expect=201)["id"]
        self.team = team
        self.wallet = "/admin/billing/wallets/" + team
        call(self.control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", self.admin, expect=204)
        call(self.control, "PUT", f"/admin/accounts/teams/{team}/models", self.admin,
             {"models": [IMAGE_MODEL, VIDEO_MODEL]}, expect=204)
        session = call(self.control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": password})["sessionToken"]
        self.portal_session = session
        key = call(self.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "media"}, expect=201)
        self.key_id = key["id"]
        return key["apiKey"]

    def credit(self, amount):
        call(self.control, "PUT", self.wallet + "/entries/" + str(uuid.uuid4()), self.admin,
             {"currency": "CNY", "amount": str(amount), "reason": "fixture"}, expect=204)

    def wallet_state(self, balance, reserved):
        def get():
            return call(self.control, "GET", self.wallet, self.admin)
        wait_for(get, lambda row: (Decimal(row["balance"]), Decimal(row["reserved"])) == (Decimal(str(balance)), Decimal(str(reserved))),
                 f"media wallet balance={balance}, reserved={reserved}", timeout=20)

class MediaPrepaid(MediaPrepaidFixture):
    def sql(self, statement):
        return self.docker("exec", self.container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                           "-U", "postgres", "-d", "llm_gateway", "-c", statement)

    def test_fractional_video_seconds_reach_wallet_without_rounding(self):
        rate = Decimal("0.20")
        call(self.control, "POST", "/admin/pricing/cards?id=card-" + VIDEO_MODEL, self.admin,
             {"currency": "CNY", "rates": {"native": {"videoSecond": str(rate)}}}, expect=201)
        self.credit(50)
        evidence = {}
        for mode, port, seconds in (("embedded", self.a, "7.630000000000000001"),
                                    ("remote", self.b, "7.630000000000000002")):
            request, native = self.complete_fractional_video(mode, port, seconds)
            row = wait_for(lambda: self.sql(f"""SELECT u.billing_id, h.hold_amount, u.payload #>> '{{usage,duration}}',
                    a.purchase_amount, r.sale_amount, e.amount FROM billing_request h
                JOIN billing_native_usage u ON u.billing_id=h.hold_native_billing_id
                JOIN billing_request r ON r.request_id=u.billing_id
                JOIN billing_attempt a ON a.request_id=r.request_id AND a.attempt_id=r.request_id
                JOIN billing_wallet_entry e ON e.team_id=h.hold_team_id AND e.request_id=h.request_id
                    AND e.kind='sale' AND e.reference=u.billing_id
                WHERE h.request_id='{request}' AND h.hold_state='settled'"""), bool, f"wallet debit for {request}")
            self.assertEqual(1, len(row.splitlines()), request)
            bill_id, *values = row.split("|")
            held, metered, purchase, sale, debit = map(Decimal, values)
            expected = Decimal(seconds) * rate
            self.assertEqual((30 * rate, Decimal(seconds), expected, expected, -expected),
                             (held, metered, purchase, sale, debit), request)
            events = [e for e in jsonl_rows(self.root, "billing", parse_float=Decimal)
                      if e.get("event") == "media_upstream_result" and e.get("nativeTaskId") == native and e.get("usageFinal")]
            self.assertEqual({Decimal(seconds)}, {e["usage"]["duration"] for e in events}, request)
            detail = call(port, "GET", "/admin/v1/api/billing/requests/" + bill_id, self.admin)
            line = detail["sale_quote"]["lines"]["videoSecond"]
            self.assertEqual((seconds, str(expected.normalize()), "0.2"),
                             (line["quantity"], line["amount"], line["baseRate"]))
            self.assertEqual(seconds, detail["nativeEvidence"]["payload"]["usage"]["duration"])
            evidence[str(request)] = {"mode": mode, "billingId": bill_id, "providerSeconds": seconds, "meteredSeconds": str(metered),
                                      "reservedCny": str(held), "purchaseCny": str(purchase),
                                      "saleCny": str(sale), "walletEntryCny": str(debit)}

        balance, reserved = map(Decimal, self.sql(f"""SELECT balance, reserved FROM billing_wallet
            WHERE team_id='{uuid.UUID(self.team)}'""").split("|"))
        self.assertEqual((Decimal("46.9479999999999999994"), Decimal(0)), (balance, reserved))
        expected_debits = {k: Decimal(v["walletEntryCny"]) for k, v in evidence.items()}
        for side, port, wallet, token in (
                ("admin", self.a, f"/admin/v1/api/billing/wallets/{self.team}", self.admin),
                ("portal", self.b, f"/portal/v1/api/account/teams/{self.team}/wallet", self.portal_session)):
            _, raw_wallet = wire(port, "GET", wallet, token)
            self.assertEqual(str(balance), json.loads(raw_wallet)["data"]["balance"], side)
            path = history_url(wallet + ("/entries?page=1&size=50" if side == "portal" else "/entries"))
            _, raw = wire(port, "GET", path, token)
            (self.root / f"{side}-wallet-entries.json").write_bytes(raw)
            ledger = json.loads(raw, parse_float=Decimal)["data"]
            rows = ledger["items"] if side == "portal" else ledger
            request_field = "requestId" if side == "portal" else "request_id"
            entries = [r for r in rows if r["kind"] == "sale"]
            self.assertEqual(2, len(entries), side)
            self.assertEqual(expected_debits, {r[request_field]: Decimal(r["amount"]) for r in entries}, side)
        self.check_bill_views(evidence)
        seconds = sum(Decimal(r["providerSeconds"]) for r in evidence.values())
        check_invoice(self.a, self.b, self.admin, "bl-" + VIDEO_MODEL, {"videoSeconds": seconds},
                      {"videoSeconds": seconds}, items=2)
        versions = self.check_financial_price_round_trip()
        (self.root / "video-decimal-wallet.json").write_text(json.dumps(
            {"rateCnyPerSecond": str(rate), "requests": evidence, "balanceCny": str(balance),
             "reservedCny": str(reserved), "priceVersions": versions}, indent=2), encoding="utf-8")
        subprocess.run(["node", Path(__file__).with_name("financial_precision.mjs"), self.root], check=True)

    def check_bill_views(self, evidence):
        expected = {row["billingId"]: row for row in evidence.values()}
        customer = f"/portal/v1/api/account/teams/{self.team}/billing/"
        period = urlencode(history_bounds())
        rows = call(self.b, "GET", customer + "requests?page=1&" + period, self.portal_session)["items"]
        self.assertEqual(set(expected), {row["requestId"] for row in rows})
        for row in rows:
            saved = expected[row["requestId"]]
            self.assertEqual(saved["saleCny"], row["amount"])
            self.assertEqual(saved["providerSeconds"], row["nativeLines"]["videoSecond"]["quantity"])
        admin = call(self.a, "GET", history_url(f"/admin/v1/api/billing/requests?teamId={self.team}"), self.admin)["items"]
        self.assertEqual(set(expected), {row["requestId"] for row in admin})
        for row in admin:
            saved = expected[row["requestId"]]
            self.assertEqual((saved["saleCny"], saved["purchaseCny"]), (row["saleAmount"], row["purchases"][0]["amount"]))
        totals, = call(self.b, "GET", customer + "statement?" + period, self.portal_session)["totals"]
        self.assertEqual(("3.0520000000000000006", "3.05"), (totals["exact"], totals["rounded"]))

    def check_financial_price_round_trip(self):
        path = "/admin/v1/api/pricing/cards?id=test-decimal-price"
        versions = {}
        for port, price in ((self.a, "0.200000000000000001"), (self.b, "0.200000000000000002")):
            body = {"currency": "CNY", "rates": {"cacheHit": price, "native": {"videoSecond": price}},
                    "multiplier": "1.000000000000000001"}
            saved = call(port, "POST", path, self.admin, body, expect=201)
            versions[saved["versionId"]] = price
        invalid = {"currency": "CNY", "rates": {"native": {"videoSecond": 0.2}}}
        _, problem = wire(self.a, "POST", path, self.admin, json.dumps(invalid).encode(), expect=400)
        error = json.loads(problem)
        self.assertIn("/rates/native/videoSecond", error["message"])
        _, raw = wire(self.b, "GET", path + "&page=1&size=2", self.admin)
        (self.root / "price-versions.json").write_bytes(raw)
        response = json.loads(raw)["data"]
        self.assertEqual(2, response["total"])
        for row in response["items"]:
            price = versions[row["versionId"]]
            self.assertEqual((price, price, price, "1.000000000000000001"),
                             (row["cacheHit"], row["rates"]["cacheHit"], row["rates"]["native"]["videoSecond"], row["multiplier"]))
        discount = "0.800000000000000001"
        groups = "/admin/v1/api/pricing/groups?id=precision-group"
        call(self.a, "POST", groups, self.admin, {"discount": discount}, expect=201)
        self.assertEqual(discount, call(self.b, "GET", groups + "&page=1", self.admin)["items"][0]["discount"])
        call(self.a, "POST", "/admin/v1/api/pricing/teams?id=" + self.team, self.admin, {"groupId": "precision-group"}, expect=201)
        profile = call(self.b, "GET", "/portal/v1/api/account/me", self.portal_session)
        self.assertEqual(discount, next(team["discount"] for team in profile["teams"] if team["id"] == self.team))
        keys = "/portal/v1/api/account/keys"
        budget = "20.000000000000000001"
        call(self.b, "PUT", keys + f"/{self.key_id}/guardrails", self.portal_session,
             {"budgetPeriod": "daily", "budgetLimit": budget, "budgetCurrency": "CNY"}, expect=204)
        key = next(row for row in call(self.a, "GET", keys, self.portal_session) if row["id"] == self.key_id)
        self.assertEqual(budget, key["budgetLimit"])
        return versions

    def complete_fractional_video(self, mode, port, seconds):
        video = {"model": VIDEO_MODEL, "input": {"prompt": "hold running task", "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}, "parameters": {"duration": 3}}
        headers, created = wire(port, "POST", VIDEO, self.key, json.dumps(video).encode())
        request = uuid.UUID(headers["X-Request-Id"])
        task = json.loads(created)["output"]["task_id"]
        native, state = self.sql(f"""SELECT t.upstream_id, h.hold_state FROM async_task_resource t
            JOIN billing_request h ON h.request_id=t.submission_request_id::text
            WHERE t.submission_request_id='{request}' AND t.kind='media'""").split("|")
        self.assertEqual("held", state)
        # Put the decimal literal directly on the wire: constructing a Python float would corrupt the fixture.
        output = {"task_id": native, "task_status": "SUCCEEDED", "video_url": "https://fixture.invalid/result.mp4"}
        reply = (b'{"request_id":"provider-query","output":' + json.dumps(output).encode()
                 + b',"usage":{"video_count":1,"duration":' + seconds.encode("ascii") + b'}}')
        (self.root / f"{mode}-provider-reply.json").write_bytes(reply)
        self.vendor.video_replies[native] = reply
        self.vendor.running.remove(native)
        _, raw = wire(port, "GET", TASKS + "/" + task, self.key)
        done = json.loads(raw, parse_float=Decimal)
        self.assertEqual("SUCCEEDED", done["output"]["task_status"])
        self.assertEqual(Decimal(seconds), done["usage"]["duration"])
        return request, native

    @share_cluster
    def test_blank_receipt_and_late_replays_charge_the_original_video_once(self):
        sql = self.sql

        def report(source, event):
            line = (json.dumps(event, ensure_ascii=False) + "\n").encode()
            path = f"/internal/observability/logs/protocol/{source}/billing/{hashlib.sha256(line).hexdigest()}"
            self.assertEqual((204, len(line)), transfer(self.control, "PUT", path, self.report_token, 0, line))

        self.credit(50)
        video = {"model": VIDEO_MODEL, "input": {"prompt": "pause", "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}, "parameters": {"duration": 3}}
        with ThreadPoolExecutor(max_workers=1) as clients:
            creating = clients.submit(call, self.b, "POST", VIDEO, self.key, video)
            try:
                self.assertTrue(self.vendor.accepted.wait(8))
                self.wallet_state(50, 30)
                owner = uuid.UUID(self.team)
                row = sql(f"""SELECT submission_request_id,submission_attempt_id FROM async_task_resource
                    WHERE team_id='{owner}' AND kind='media' AND upstream_id=''""")
                request, attempt = map(uuid.UUID, row.split("|"))
                hold = f" FROM billing_request WHERE hold_state<>'none' AND request_id='{request}'"
                debit = f" FROM billing_wallet_entry WHERE kind='sale' AND request_id='{request}'"
                self.assertEqual("held", sql("SELECT hold_state" + hold))
                frozen = Decimal(sql("SELECT hold_amount" + hold))
                self.assertEqual(Decimal(30), frozen)
                now = datetime.now(timezone.utc).isoformat()
                report("missing-task", {"timestamp": now, "schemaVersion": 2, "service": "protocol",
                    "event": "media_upstream_result", "api": "dashscope-video", "operation": "create",
                    "reason": "response", "httpStatus": 200, "requestId": str(request), "attemptId": str(attempt),
                    "teamId": self.team, "providerId": "bailian-beijing", "endpointId": "bl-" + VIDEO_MODEL,
                    "publicModel": VIDEO_MODEL, "startedAt": now, "gatewayStartedAt": now, "nativeTaskId": "",
                    "taskStatus": "SUCCEEDED", "usageFinal": True, "usage": {"duration": 7.63}})
                self.assertEqual("awaiting_task_binding|awaiting_task_binding|-1|-1", sql(f"""
                    SELECT a.purchase_status,r.sale_status,a.purchase_amount,r.sale_amount FROM billing_native_usage u
                    JOIN billing_attempt a ON a.request_id=u.billing_id JOIN billing_request r ON r.request_id=u.billing_id
                    WHERE u.item_id='attempt:{attempt}'"""))
                self.assertEqual("0", sql("SELECT count(*) FROM billing_native_usage WHERE item_id='task:'"))
                self.assertEqual("0", sql("SELECT count(*)" + debit))
                self.wallet_state(50, 30)
            finally:
                self.vendor.release.set()
            job = creating.result()["output"]["task_id"]
        for port in (self.a, self.b):
            self.assertEqual("SUCCEEDED", call(port, "GET", TASKS + "/" + job, self.key)["output"]["task_status"])
        self.wallet_state(42.37, 0)

        def original_events():
            rows = [r for r in media_rows(self.root) if r["event"] == "media_upstream_result" and r.get("nativeTaskId")]
            create = next((r for r in rows if r["requestId"] == str(request) and r.get("operation") == "create"), None)
            if create:
                terminal = next((r for r in rows if r["nativeTaskId"] == create["nativeTaskId"]
                                 and r.get("taskStatus") == "SUCCEEDED" and r.get("usageFinal")), None)
                if terminal:
                    return create, terminal

        create, terminal = wait_for(original_events, bool, "original supplier acceptance and final usage")
        for source, receipt in (("late-usage", terminal), ("late-acceptance", create), ("duplicate-usage", terminal)):
            report(source, receipt)
            self.assertEqual("settled", sql("SELECT hold_state" + hold))
            self.assertEqual([Decimal("-7.63")], [Decimal(value) for value in sql("SELECT amount" + debit).splitlines()])
        costs = sql(f"""SELECT a.purchase_amount FROM billing_native_usage u JOIN billing_attempt a ON a.request_id=u.billing_id
            WHERE u.request_id='{request}' AND a.purchase_amount >= 0""")
        self.assertEqual([Decimal("7.63")], [Decimal(value) for value in costs.splitlines()])
        self.assertEqual(1, sum((m, p) == ("POST", NATIVE_VIDEO) for m, p, _, _ in self.vendor.calls))
        (self.root / "late-receipt-result.json").write_text(json.dumps({
            "requestId": str(request), "attemptId": str(attempt), "frozenCny": str(frozen), "debitCny": "7.63",
            "walletEntries": 1, "blankTaskId": "awaiting_task_binding", "replayedReports": 3
        }, indent=2), encoding="utf-8")

    @share_cluster
    def test_archive_preserves_inline_media_and_returns_the_supplier_link_without_fetching_it(self):
        from archive_checks import manifest, original, wire
        self.credit(70)
        link = f"http://{HOST}:{self.vendor.server_port}/fixture-asset?signature=one"
        with patch("bailian_media_smoke.SIGNED", link):
            for port, fmt in ((self.a, "url"), (self.b, "b64_json")):
                record = {"model": IMAGE_MODEL, "prompt": "图片原文", "response_format": fmt}
                raw = ("   " + json.dumps(record, ensure_ascii=False) + "\n").encode()
                headers, response = wire(port, "POST", OPENAI, self.key, raw)
                request = headers["X-Request-Id"]
                self.assertIn(request, headers["Link"])
                rows = manifest(self.b, self.admin, request, 2)
                bodies = {item["kind"]: original(self.b, self.admin, item) for item in rows}
                self.assertEqual({"media_request": raw, "media_response": response}, bodies)
                result, = json.loads(response)["data"]
                self.assertEqual({"url": link} if fmt == "url" else {"b64_json": "aGVsbG8="}, result)
                self.assertTrue(all(item["keyId"] == self.key_id and item["teamId"] == self.team for item in rows))
            video = {"model": VIDEO_MODEL, "input": {"prompt": "archive video", "media": [
                {"type": "reference_video", "url": link}]}, "parameters": {"duration": 3}}
            task = call(self.b, "POST", VIDEO, self.key, video)["output"]["task_id"]
            headers, response = wire(self.a, "GET", TASKS + "/" + task, self.key)
            item, = manifest(self.b, self.admin, headers["X-Request-Id"], 1)
            self.assertEqual(response, original(self.b, self.admin, item))
            self.assertEqual(link, json.loads(response)["output"]["video_url"])
        rejected = b'{"prompt":"missing model"}'
        headers, error = wire(self.a, "POST", OPENAI, self.key, rejected, expect=400)
        rows = manifest(self.b, self.admin, headers["X-Request-Id"], 2)
        self.assertEqual({"media_request": rejected, "media_response": error},
                         {row["kind"]: original(self.b, self.admin, row) for row in rows})
        self.assertFalse(any("/fixture-asset" in path for _, path, _, _ in self.vendor.calls))
        self.wallet_state(58.37, 0)  # Both images and the video must be final before resetting the supplier.

    def test_retry_reuses_the_authorized_limits_after_admin_retires_them(self):
        self.credit(30)
        video = {"model": VIDEO_MODEL, "input": {"prompt": "throttle once", "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}, "parameters": {"duration": 3}}
        call(self.a, "POST", VIDEO, self.key, video, expect=429)
        self.wallet_state(30, 30)
        path = f"/admin/pricing/prepaid-media/bl-{VIDEO_MODEL}/dashscope-video"
        call(self.control, "DELETE", path, self.admin, expect=204)
        call(self.b, "POST", VIDEO, self.key, video, expect=503)
        sql = """UPDATE async_task_resource SET status_observed_at=now()-interval '6 minutes', next_recovery_at=now()
                 WHERE kind='media' AND task_status='retry_pending'"""
        self.assertEqual("UPDATE 1", self.docker("exec", self.container, "psql", "-U", "postgres", "-d", "llm_gateway", "-c", sql))
        self.wallet_state(22.37, 0)
        posted = [body for method, path, body, _ in self.vendor.calls if method == "POST" and path == NATIVE_VIDEO]
        self.assertEqual(2, len(posted))
        self.assertEqual(posted[0], posted[1])
        entries = call(self.control, "GET", history_url(self.wallet + "/entries"), self.admin)
        self.assertEqual(1, sum(row["kind"] == "sale" for row in entries))

    @share_cluster
    def test_shared_image_hold_and_async_video_settlement(self):
        image = {"model": IMAGE_MODEL, "prompt": "hold image"}
        call(self.a, "POST", OPENAI, self.key, image, expect=402)
        self.assertEqual([], self.vendor.calls)
        self.credit(4)
        with ThreadPoolExecutor(max_workers=1) as clients:
            first = clients.submit(call, self.a, "POST", OPENAI, self.key, image)
            try:
                self.assertTrue(self.vendor.image_accepted.wait(8))
                self.wallet_state(4, 4)
                call(self.b, "POST", OPENAI, self.key, image, expect=402)
                self.assertEqual(1, len(self.vendor.calls))
            finally:
                self.vendor.release_image.set()
            self.assertEqual(1, len(first.result()["data"]))
        self.wallet_state(2, 0)
        self.credit(8)
        call(self.b, "POST", OPENAI, self.key, {**image, "n": 3},
             headers={"X-Gateway-Media-Prepaid-Limits": '{"maxOutputImages":99}'}, expect=400)
        self.wallet_state(10, 0)
        self.assertEqual(1, len(self.vendor.calls))
        self.credit(30)
        video = {"model": VIDEO_MODEL, "input": {"prompt": "pause", "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}, "parameters": {"duration": 3}}
        with ThreadPoolExecutor(max_workers=1) as clients:
            creating = clients.submit(call, self.b, "POST", VIDEO, self.key, video)
            try:
                self.assertTrue(self.vendor.accepted.wait(8))
                self.wallet_state(40, 30)
            finally:
                self.vendor.release.set()
            task = creating.result()["output"]["task_id"]
        self.wallet_state(32.37, 0)
        for port in (self.a, self.b):
            self.assertEqual("SUCCEEDED", call(port, "GET", TASKS + "/" + task, self.key)["output"]["task_status"])
        self.wallet_state(32.37, 0)
        entries = call(self.control, "GET", history_url(self.wallet + "/entries"), self.admin)
        self.assertEqual(2, sum(row["kind"] == "sale" for row in entries))
        check_invoice(self.a,self.b,self.admin,"bl-"+IMAGE_MODEL,{"outputImages":2,"inputImages":0},{"outputImages":1,"inputImages":0},2,
                      since=self.case_started)
        check_invoice(self.b,self.a,self.admin,"bl-"+VIDEO_MODEL,{"videoSeconds":7.63},{"videoSeconds":7.63},7.63,
                      since=self.case_started)


class MediaLoader(unittest.TestLoader):
    def getTestCaseNames(self, testCaseClass):
        # Avoid keeping a four-JVM cluster idle throughout both isolated tests.
        names = super().getTestCaseNames(testCaseClass)
        return sorted(names, key=lambda name: getattr(getattr(testCaseClass, name), "share_cluster", False))


if __name__ == "__main__":
    unittest.main(testLoader=MediaLoader())
