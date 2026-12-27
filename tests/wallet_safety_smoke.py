"""Prepaid admission, receipt isolation and lost Gateway recovery on a private PostgreSQL 15."""
import hashlib
import json
import os
import secrets
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from decimal import Decimal
from pathlib import Path

from accounts_smoke import call, wait_for_model_key, wait_for_wallet_records
from billing_latency_smoke import MODEL, SALE, chat, chat_body, configure, settled_record
from chat_chain_smoke import HOST, fake_deepseek, post, read_sse_frame, service_directory, start_node
from http_report_smoke import report_proxy, reporting_database, sender_settings, transfer
from local_mode_smoke import wait_for

CHAT = "/gateway/v1/chat/completions"
UNIT = settled_record(chat_body(True)).frozen_amount


def receipt(folder, rid, event):
    # Keep the sender's exact bytes, including monetary precision and admission time.
    for path in folder.rglob("billing*.jsonl"):
        for line in path.read_bytes().splitlines(keepends=True):
            if not line.endswith(b"\n"):
                continue
            row = json.loads(line)
            if row["requestId"] == rid and row["event"] == event:
                return line
    return None


class WalletSafetySmoke(unittest.TestCase):
    def launch(self, mode, **limits):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.work = Path(self.stack.enter_context(service_directory()))
        db, self.query = self.stack.enter_context(reporting_database(self.work))
        self.admin, self.token = db["CONTROL_ACCOUNTS_ADMIN_TOKEN"], db["CONTROL_ACCOUNTS_SERVICE_TOKEN"]
        self.report_token = db["ZOOWAY_LOG_REPORT_TOKEN"]
        self.upstream = self.stack.enter_context(fake_deepseek())
        self.upstream.stream.allow_usage.set()
        settings = dict(CONTROL_PREPAID_RESERVE_MODE=mode, PROTOCOL_GATEWAY_TOKEN=self.token,
                        JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx512m")
        self.control = start_node(self.stack, self.work, "control", "control",
                                  {**db, **settings, **limits}, real_catalog=True, wait_ready=False)
        self.proxy = self.stack.enter_context(report_proxy(self.control))
        self.proxy.online.set()
        sender = dict(sender_settings(self.control, self.proxy, db), **settings,
                      ZOOWAY_LOG_REPORT_BILLING_SHARDS="1", ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="2s")
        protocol = start_node(self.stack, self.work, "protocol", "protocol", dict(
            sender, ZOOWAY_INSTANCE_ID="wallet-protocol", ZOOWAY_LOG_DIR=str(self.work / "protocol/logs"),
            DEEPSEEK_API_KEY=secrets.token_urlsafe(24), DEEPSEEK_BASE_URL=f"http://{HOST}:{self.upstream.server_port}"
        ), real_catalog=True, wait_ready=False)
        self.gateway_settings = dict(sender, GATEWAY_ACCOUNTS_REFRESH_INTERVAL="300ms",
                                     GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}",
                                     GATEWAY_PREPAID_LEASE_HEARTBEAT="1s", GATEWAY_PREPAID_LEASE_IDLE_TIMEOUT="60s")
        self.other, self.other_key = configure(self.control, self.upstream, self.admin)
        login = {"login": "wallet-holder", "password": secrets.token_urlsafe(24)}
        user = call(self.control, "POST", "/admin/accounts/users", self.admin, login, expect=201)["id"]
        self.team = call(self.control, "POST", "/admin/accounts/teams", self.admin,
                         {"name": "holder", "billingMode": "PREPAID"}, expect=201)["id"]
        team_path = "/admin/accounts/teams/" + self.team
        call(self.control, "PUT", f"{team_path}/members/{user}", self.admin, expect=204)
        call(self.control, "PUT", team_path + "/models", self.admin, {"models": [MODEL]}, expect=204)
        self.fund(5 * UNIT)
        session = call(self.control, "POST", "/portal/v1/api/account/login", body=login)["sessionToken"]
        self.key = call(self.control, "POST", "/portal/v1/api/account/keys", session,
                        {"teamId": self.team, "name": "test"}, expect=201)["apiKey"]
        self.stack.callback(self.proxy.pause_billing.clear)

    def gateway(self, folder, pod):
        settings = dict(self.gateway_settings, GATEWAY_PREPAID_LEASE_POD_ID=pod, ZOOWAY_INSTANCE_ID=pod,
                        ZOOWAY_LOG_DIR=str(self.work / folder / "logs"))
        port, process = start_node(self.stack, self.work, "gateway", folder, settings,
                                   real_catalog=True, controlled_shutdown=True)
        wait_for_model_key(port, self.key, [MODEL])
        wait_for_model_key(port, self.other_key, [MODEL])
        return port, process

    def fund(self, amount):
        call(self.control, "PUT", f"/admin/billing/wallets/{self.team}/entries/{uuid.uuid4()}", self.admin,
             {"amount": str(amount), "currency": "CNY", "reason": "test"}, expect=204)

    def wallet(self):
        row = self.query(f"SELECT balance,reserved FROM billing_wallet WHERE team_id='{uuid.UUID(self.team)}'")
        return tuple(map(Decimal, row.split("|")))

    def upload(self, role, line):
        path = f"/internal/observability/logs/{role}/wallet-replay/billing/" + hashlib.sha256(line).hexdigest()
        self.assertEqual((204, len(line)), transfer(self.control, "PUT", path, self.report_token, 0, line))

    def reject(self, gateway, body, code):
        started = time.monotonic()
        with post(gateway, CHAT, body, {"Authorization": "Bearer " + self.key}) as response:
            data = json.loads(response.read())
            elapsed = time.monotonic() - started
            self.assertEqual(503, response.status)
            self.assertEqual(code, response.getheader("X-Gateway-Error-Code"))
            self.assertEqual(code, data["error"]["code"])
            if code == "WALLET_LEASE_RECALL_PENDING":
                self.assertEqual("1", response.getheader("Retry-After"))
            return uuid.UUID(response.getheader("X-Request-Id")), elapsed

    def test_two_gateways_recall_and_recover_after_holder_dies(self):
        self.launch("leased", CONTROL_PREPAID_LEASE_TTL="24s")
        a, process = self.gateway("first", "wallet-a")
        b, _ = self.gateway("second", "wallet-b")
        first, *_ = chat(a, self.key, True)
        expected = settled_record(chat_body(True))
        wait_for_wallet_records(self.query, self.team, {first: expected})
        self.assertEqual((5 * UNIT - SALE, 3 * UNIT), self.wallet())
        # Size one final authorization to the entire remaining balance using actual serialized bytes.
        last = chat_body(False)
        extra = (5 * UNIT - SALE - settled_record(last).frozen_amount) * 500_000
        last["messages"][0]["content"] += "x" * int(extra)
        self.assertEqual(5 * UNIT - SALE, settled_record(last).frozen_amount)
        denied, _ = self.reject(b, last, "WALLET_LEASE_RECALL_PENDING")
        other, *_ = chat(b, self.other_key, False)
        wait_for_wallet_records(self.query, self.other, {other: settled_record(chat_body(False))})
        where = f"team_id='{uuid.UUID(self.team)}' AND holder='wallet-a'"
        wait_for(lambda: self.query(f"""SELECT count(*) FROM billing_prepaid_lease WHERE {where}
            AND NOT forced AND returned=released AND returned=3*per_request AND transferred=per_request"""),
            lambda n: n == "1", "holder heartbeat to return only the idle amount")
        self.assertEqual((5 * UNIT - SALE, 0), self.wallet())
        with post(b, CHAT, last, {"Authorization": "Bearer " + self.key}) as response:
            self.assertEqual(200, response.status)
            self.assertEqual(112, json.loads(response.read())["usage"]["total_tokens"])
            final = response.getheader("X-Request-Id")
        wait_for_wallet_records(self.query, self.team, {first: expected, final: settled_record(last)})
        self.assertEqual((5 * UNIT - 2 * SALE, 0), self.wallet())
        self.assertEqual("0", self.query(f"SELECT count(*) FROM billing_attempt WHERE request_id='{denied}'"))
        self.fund(2 * SALE)
        self.crash_holder(a, process, where, expected)

    def crash_holder(self, port, process, where, expected):
        # One completed sale has a durable but undelivered outcome. The next SSE has no outcome
        # at the crash. Protocol can still learn its actual procurement cost from the upstream.
        self.proxy.pause_billing.set()
        finished, *_ = chat(port, self.key, True)
        outcome = wait_for(lambda: receipt(self.work / "first", finished, "request_outcome"), bool, "local outcome")
        lease = uuid.UUID(json.loads(outcome)["prepaidLeaseId"])
        row = f"{where} AND id='{lease}'"
        self.upstream.stream.allow_usage.clear()
        try:
            with post(port, CHAT, chat_body(True), {"Authorization": "Bearer " + self.key}) as response:
                self.assertEqual(200, response.status)
                interrupted = uuid.UUID(response.getheader("X-Request-Id"))
                self.assertIn(b"first token", read_sse_frame(response))
                process.kill()
                process.wait(timeout=8)
        finally:
            self.upstream.stream.allow_usage.set()
        wait_for(lambda: receipt(self.work / "protocol", str(interrupted), "attempt_finished"), bool,
                 "remote Protocol to finish the interrupted stream")
        self.assertEqual((5 * UNIT, 4 * UNIT), self.wallet())
        replacement, _ = self.gateway("empty-restart", "wallet-a")
        after, *_ = chat(replacement, self.key, True)
        strict = self.query(f"""SELECT hold_lease_id FROM billing_request WHERE request_id='{uuid.UUID(after)}'""")
        self.assertEqual(str(uuid.UUID(int=0)), strict)
        self.assertEqual((5 * UNIT, 5 * UNIT), self.wallet())
        # Wait for the real admission cutoff. Advance only this dead holder's recovery deadline,
        # never the quote, admission, transfer, force flag, report times or wallet balance.
        wait_for(lambda: self.query(f"""SELECT valid_until<=clock_timestamp() AND recover_at>clock_timestamp()
            AND transferred=0 AND NOT forced FROM billing_prepaid_lease WHERE {row}"""),
            lambda expired: expired == "t", "old lease admission deadline", timeout=32, interval=.4)
        real_grace = os.environ.get("WALLET_TEST_REAL_GRACE") == "1"
        if not real_grace:
            self.query(f"""UPDATE billing_prepaid_lease SET recover_at=clock_timestamp(),last_update_time=clock_timestamp()
                WHERE {row} AND valid_until<=clock_timestamp()""")
        wait_for(lambda: self.wallet(), lambda w: w == (5 * UNIT, UNIT), "scheduled lease collection",
                 timeout=625 if real_grace else 15, interval=4 if real_grace else .3)
        self.assertEqual("t", self.query(f"""SELECT forced AND released=amount AND transferred=0
            FROM billing_prepaid_lease WHERE {row}"""))
        self.proxy.pause_billing.clear()
        self.upload("gateway", outcome)
        self.upload("gateway", outcome)
        wait_for_wallet_records(self.query, self.team, {finished: expected, after: expected})
        for rid in (interrupted, uuid.UUID(finished), uuid.UUID(after)):
            wait_for(lambda: self.query(f"""SELECT purchase_amount FROM billing_attempt WHERE request_id='{rid}'
                AND purchase_status='priced' AND endpoint_id='ds-flash' AND NOT deleted"""),
                lambda price: price and Decimal(price) == SALE, f"actual purchase for {rid}")
        self.assertEqual("0", self.query(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{interrupted}'"))
        self.assertEqual("t", self.query(f"SELECT forced AND transferred=per_request FROM billing_prepaid_lease WHERE {row}"))
        self.assertEqual((5 * UNIT - 2 * SALE, 0), self.wallet())

    def test_busy_wallet_does_not_starve_reports_heartbeats_or_catalog(self):
        self.launch("strict", CONTROL_WALLET_RESERVE_MAX_CONCURRENT="1", CONTROL_WALLET_RESERVE_MAX_WAITERS="0",
                    CONTROL_WALLET_RESERVE_LOCK_TIMEOUT="12s")
        # Keep the first real borrower waiting for the row past the rejection deadline.
        self.gateway_settings["GATEWAY_ACCOUNTS_TIMEOUT"] = "12s"
        port, _ = self.gateway("busy", "wallet-busy")
        self.proxy.pause_billing.set()
        try:
            other, *_ = chat(port, self.other_key, False)
            line = wait_for(lambda: receipt(self.work / "protocol", other, "attempt_finished"), bool,
                            "the other team's real Protocol receipt")
            with ThreadPoolExecutor(2) as pool:
                lock = pool.submit(self.query, f"""SET application_name='wallet-smoke-blocker'; BEGIN;
                    SELECT balance FROM billing_wallet WHERE team_id='{uuid.UUID(self.team)}' FOR UPDATE;
                    SELECT pg_sleep(8); COMMIT""")
                wait_for(lambda: self.query("""SELECT count(*) FROM pg_stat_activity
                    WHERE application_name='wallet-smoke-blocker' AND wait_event='PgSleep'"""),
                    lambda n: n == "1", "fixture wallet row lock")
                borrower = pool.submit(chat, port, self.key, False)
                blocked = """SELECT count(*) FROM pg_stat_activity a JOIN pg_stat_activity b
                    ON b.pid=ANY(pg_blocking_pids(a.pid)) WHERE a.application_name='control-wallet-reserve'
                    AND b.application_name='wallet-smoke-blocker' AND b.wait_event='PgSleep'"""
                wait_for(lambda: self.query(blocked), lambda n: n == "1", "reserve pool fully occupied")
                denied, elapsed = self.reject(port, chat_body(False), "WALLET_ADMISSION_BUSY")
                self.assertLess(elapsed, 4)
                self.check_independent_writes(other, line)
                self.assertEqual("1", self.query(blocked), "control-plane checks finished only after unlock")
                lock.result()
                admitted, *_ = borrower.result()
        finally:
            self.proxy.pause_billing.clear()
        wait_for_wallet_records(self.query, self.other, {other: settled_record(chat_body(False))})
        wait_for_wallet_records(self.query, self.team, {admitted: settled_record(chat_body(False))})
        self.assertEqual("0", self.query(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{denied}'"))
        self.assertEqual((5 * UNIT - SALE, 0), self.wallet())
        print(f"Wallet refusal {elapsed:.3f}s. Receipt 204, heartbeat and catalog completed under lock.")

    def check_independent_writes(self, request, line):
        where = f"request_id='{uuid.UUID(request)}' AND event='attempt_finished' AND NOT deleted"
        self.assertEqual("0", self.query(f"SELECT count(*) FROM billing_evidence WHERE {where}"))
        self.upload("protocol", line)
        self.assertEqual("1", self.query(f"SELECT count(*) FROM billing_evidence WHERE {where}"))
        pod = "wallet-check-" + uuid.uuid4().hex
        heartbeat = call(self.control, "POST", "/internal/provider-concurrency/refresh", self.token,
                         {"podId": pod, "inFlight": {}, "returns": []})
        self.assertIn("resources", heartbeat)
        self.assertEqual("1", self.query(f"SELECT count(*) FROM provider_concurrency_latest_pod WHERE pod_id='{pod}'"))
        snapshot = call(self.control, "GET", "/internal/catalog/snapshot", self.token)
        self.assertGreater(int(snapshot["revision"]), 0)
        self.assertTrue(any(endpoint["id"] == "ds-flash" for endpoint in snapshot["endpoints"]))


if __name__ == "__main__":
    unittest.main()
