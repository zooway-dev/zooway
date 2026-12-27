"""Verify the real JDBC-backed Control, Gateway's public proxy and its private catalog reader."""
import http.client
import json
import secrets
import socket
import subprocess
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from urllib.parse import quote

from accounts_smoke import fixture_session, issue_model_key
from smoke_postgres import case_database
from chat_chain_smoke import HOST, ROOT, PendingListener, fake_deepseek, post, service
from http_report_smoke import report_proxy, snapshot_receipts, source_files
from local_mode_smoke import wait_for
from page_api import page_path, page_reply


def unused_port():
    with socket.socket() as listener:
        listener.bind((HOST, 0))
        return listener.getsockname()[1]


def request(port, method, path, token=None, body=None):
    token = fixture_session(token) if path.startswith("/admin/") else token
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    content = None
    if body is not None:
        content = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    with closing(http.client.HTTPConnection(HOST, port, timeout=8)) as conn:
        conn.request(method, path, content, headers)
        response = conn.getresponse()
        raw = response.read()
        if page_path(path):
            page = page_reply(response, raw)
            return page["code"], page["data"] if page["code"] == 200 else page
        return response.status, json.loads(raw) if raw else None


class ControlModesSmoke(unittest.TestCase):
    def run(self, result=None):
        result = result or self.defaultTestResult()
        before = len(result.failures) + len(result.errors)
        with ExitStack() as self.resources:
            super().run(result)
            if len(result.failures) + len(result.errors) > before:
                failure = (result.errors + result.failures)[-1][1]
                (self.directory / "failure.txt").write_text(failure, encoding="utf-8")
                error = AssertionError("Control deployment regression failed")
                self.resources.__exit__(type(error), error, None)
        return result

    def setUp(self):
        self.directory = ROOT / "logs" / "control-modes" / uuid.uuid4().hex[:12]
        self.directory.mkdir(parents=True)
        db, self.database, self.docker = self.resources.enter_context(case_database(self, self.directory))
        self.admin = secrets.token_urlsafe(32)
        self.reader = secrets.token_urlsafe(32)
        self.settings = {
            **db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": self.reader,
            "CONTROL_CATALOG_SERVICE_TOKEN": self.reader, "CONTROL_CATALOG_REFRESH_INTERVAL": "150ms",
        }

    def check_public_boundary(self, gateway):
        status, session = request(gateway, "GET", "/admin/auth/session", self.admin)
        self.assertEqual(200, status)
        self.assertTrue(session["catalog"] and session["accounts"])
        self.assertIn("security", session["permissions"])
        self.assertEqual(401, request(gateway, "GET", "/admin/auth/session", self.reader)[0])
        self.assertEqual(401, request(gateway, "GET", "/admin/catalog/providers")[0])
        self.assertEqual(401, request(gateway, "GET", "/admin/catalog/providers", self.reader)[0])
        self.assertEqual(200, request(gateway, "GET", "/admin/catalog/providers", self.admin)[0])
        for path in ("/internal/catalog/snapshot", "/internal/accounts/access", "/actuator/env",
                     "/admin/catalog/../../internal/catalog/snapshot",
                     "/admin/catalog/%252e%252e/%252e%252e/internal/catalog/snapshot"):
            with self.subTest(path=path):
                self.assertEqual(404, request(gateway, "GET", path, self.reader)[0])
        for path in ("/internal/diagnostic-authorizations/probe?target=test", "/admin/diagnostic-authorizations/probe?target=test"):
            with self.subTest(path=path):
                self.assertEqual(404, request(gateway, "POST", path, self.admin)[0])

    def sql(self, query):
        return self.docker("exec", self.database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", query)

    def local_segments(self, instance):
        directory = self.directory / "logs" / "gateway" / instance
        return {file.stem: len(raw) for file, raw in source_files({("gateway", instance): directory}).items()}

    def confirmed_segments(self, instance):
        rows = self.sql("SELECT stream || '.' || segment, confirmed_offset FROM report_source "
                        f"WHERE role='gateway' AND instance='{instance}' AND NOT deleted")
        return {key: int(size) for key, size in (line.split("|") for line in rows.splitlines())}

    def test_shutdown_reports_before_sse_finishes_and_retries_its_last_batch(self):
        private = unused_port()
        with fake_deepseek() as supplier, report_proxy(private) as proxy:
            settings = dict(self.settings, GATEWAY_CONTROL_EMBEDDED_PORT=str(private), ZOOWAY_INSTANCE_ID="drain",
                            CONTROL_INFERENCE_CAPTURE="full",
                            ZOOWAY_LOG_REPORT_URL=f"http://{HOST}:{proxy.server_port}", ZOOWAY_LOG_REPORT_INTERVAL="1h",
                            ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="15s", SPRING_LIFECYCLE_TIMEOUTPERSHUTDOWNPHASE="20s",
                            DEEPSEEK_BASE_URL=f"http://{HOST}:{supplier.server_port}", DEEPSEEK_API_KEY=secrets.token_urlsafe(24))
            with service("gateway", settings, self.directory, real_catalog=True, controlled_shutdown=True) as (gateway, process):
                model = "deepseek-flash"
                key = issue_model_key(gateway, self.admin, [model])
                chat = "/gateway/v1/chat/completions"
                large = {"model": model, "messages": [{"role": "user", "content": "x" * 800_000}]}
                self.assertEqual(200, request(gateway, "POST", chat, key, large)[0])
                streaming = {"model": model, "stream": True, "messages": [{"role": "user", "content": "hold final usage"}]}
                with post(gateway, chat, streaming, {"Authorization": "Bearer " + key}) as response:
                    self.assertEqual(200, response.status)
                    self.assertIn(b"first token", response.readline())
                    request_id = str(uuid.UUID(response.headers["X-Request-Id"]))
                process.stdin.close()
                wait_for(lambda: (self.directory / "gateway.log").read_text(encoding="utf-8", errors="replace"),
                         lambda log: "gateway_draining" in log, "HTTP drain")
                proxy.online.set()
                def early_batches():
                    return [r for r in snapshot_receipts(proxy) if r.method == "PUT" and r.status == 204]
                def caught_up(rows):
                    streams = [r.path.split("/")[-2] for r in rows]
                    return set(streams) == {"billing", "trace", "inference"} and streams.count("inference") >= 2
                batches = wait_for(early_batches, caught_up, "all three streams before releasing final SSE usage", timeout=10)
                self.assertTrue(all(0 < r.size <= 1024 * 1024 for r in batches))
                self.assertIsNone(process.poll())
                proxy.pause_billing.set()
                proxy.unavailable.clear()
                supplier.stream.allow_usage.set()
                self.assertTrue(proxy.unavailable.wait(5), "final billing PUT never reached the receiver")
                # A recovery after the former five-second cutoff must still be confirmed by this JVM.
                with self.assertRaises(subprocess.TimeoutExpired):
                    process.wait(timeout=5.5)
                proxy.pause_billing.clear()
                self.assertEqual(0, process.wait(timeout=12))
            self.assertEqual(self.local_segments("drain"), self.confirmed_segments("drain"))
            self.assertEqual("consistent|80", self.sql("SELECT usage_status,cache_hit FROM billing_attempt "
                                                       f"WHERE request_id='{request_id}'"))

    def test_shutdown_deadline_keeps_the_unconfirmed_suffix_for_the_replacement(self):
        private = unused_port()
        with report_proxy(private) as proxy:
            settings = dict(self.settings, GATEWAY_CONTROL_EMBEDDED_PORT=str(private), ZOOWAY_INSTANCE_ID="old",
                            ZOOWAY_LOG_REPORT_URL=f"http://{HOST}:{proxy.server_port}", ZOOWAY_LOG_REPORT_INTERVAL="100ms",
                            ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="2s")
            proxy.online.set()
            with service("gateway", settings, self.directory, real_catalog=True, controlled_shutdown=True) as (gateway, process):
                key = issue_model_key(gateway, self.admin, ["deepseek-flash"])
                self.assertEqual(200, request(gateway, "GET", "/gateway/v1/models", key)[0])
                wait_for(lambda: snapshot_receipts(proxy), lambda rows: any(r.method == "PUT" and r.status == 204 for r in rows),
                         "a durable prefix")
                proxy.online.clear()
                self.assertEqual(200, request(gateway, "GET", "/gateway/v1/models", key)[0])
                self.assertTrue(proxy.unavailable.wait(5))
                process.stdin.close()
                self.assertEqual(0, process.wait(timeout=8))
            self.assertIn("log_report_stop_deadline", (self.directory / "gateway.log").read_text(encoding="utf-8", errors="replace"))
            expected = self.local_segments("old")
            confirmed = self.confirmed_segments("old")
            partial = {name: size for name, size in confirmed.items() if 0 < size < expected[name]}
            self.assertTrue(partial)
            before = len(snapshot_receipts(proxy))
            proxy.online.set()
            with service("gateway", dict(settings, ZOOWAY_INSTANCE_ID="replacement"), self.directory, real_catalog=True):
                wait_for(lambda: self.confirmed_segments("old"), lambda confirmed: confirmed == expected, "resumed bytes")
                resumed = snapshot_receipts(proxy)[before:]
                for name, offset in partial.items():
                    suffix = "/old/" + name.replace(".", "/")
                    first = next(r for r in resumed if r.method == "PUT" and r.path.endswith(suffix))
                    self.assertEqual((offset, 204), (first.offset, first.status))

    def test_trace_covers_control_routes_and_unmatched_requests(self):
        settings = dict(self.settings, LOGGING_LEVEL_ORG_ZOOWAY_CONTROL_OBSERVABILITY="DEBUG",
                        LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY="DEBUG")
        with service("gateway", settings, self.directory, real_catalog=True, controlled_shutdown=True) as (gateway, _):
            def send(index):
                # Anonymous management traffic ends at the Gateway before any Control business handler.
                path, status = (("/admin/catalog/providers", 401), ("/admin/new-area/nested/item", 401),
                                ("/no-such-route", 404))[index % 3]
                with closing(http.client.HTTPConnection(HOST,gateway,timeout=8)) as conn:
                    conn.request("GET",path,headers={"X-Request-Id":"client-supplied","X-Attempt-Id":"forged"})
                    with conn.getresponse() as reply:
                        raw = reply.read()
                        actual = page_reply(reply, raw)["code"] if page_path(path) else reply.status
                        self.assertEqual(actual, status)
                        trace = str(uuid.UUID(reply.getheader("X-Request-Id")))
                        self.assertIsNone(reply.getheader("X-Attempt-Id"))
                        return path, trace
            with ThreadPoolExecutor(max_workers=6) as pool:
                responses = list(pool.map(send,range(12)))
        log = (self.directory / "gateway.log").read_text(encoding="utf-8", errors="replace")
        self.assertEqual(len({trace for _,trace in responses}), len(responses))
        self.assertNotIn("requestId=client-supplied",log)
        for path, trace in responses:
            lines = [line for line in log.splitlines() if "requestId=" + trace + " " in line]
            self.assertEqual(sum("gateway_request_started" in line for line in lines),1)
            self.assertEqual(sum("gateway_request_finished" in line for line in lines),1)
            reached_control = any("Control request GET " + path in line for line in lines)
            self.assertFalse(reached_control, path)

    def check_real_delegation(self, gateway, control, upstream):
        self.check_public_boundary(gateway)
        self.assertEqual(401, request(control, "GET", "/internal/catalog/snapshot", self.admin)[0])
        status, snapshot = request(control, "GET", "/internal/catalog/snapshot", self.reader)
        self.assertEqual(200, status)
        model = "team/闪电+%2F"
        self.assertNotIn(model, [item["publicModel"] for item in snapshot["publications"]])
        resource = f"/admin/catalog/publications/{quote(model, safe='/')}"
        publication = {"modelId": "deepseek-flash", "endpoints": [{"endpointId": "ds-flash"}]}
        self.assertEqual((200, None), request(gateway, "PUT", resource, self.admin, publication))
        status, stored = request(gateway, "GET", resource, self.admin)
        self.assertEqual(200, status)
        self.assertEqual((model, "deepseek-flash"), (stored["publicModel"], stored["modelId"]))
        key = issue_model_key(gateway, self.admin, [model])
        until = time.monotonic() + 8
        while model not in [item["id"] for item in request(gateway, "GET", "/gateway/v1/models", key)[1]["data"]]:
            if time.monotonic() >= until:
                self.fail("Gateway did not load the newly published model from Control")
            time.sleep(.1)
        status, reply = request(gateway, "POST", "/gateway/v1/chat/completions", key, body={
            "model": model, "messages": [{"role": "user", "content": "control mode test"}]})
        self.assertEqual(200, status, reply)
        self.assertEqual(model, reply["model"])
        self.assertEqual("/chat/completions", upstream.calls.get(timeout=2)[0])

    def test_default_single_process_shares_private_credentials(self):
        settings = {k: v for k, v in self.settings.items() if k not in ("CONTROL_CATALOG_SERVICE_TOKEN", "CONTROL_ACCOUNTS_SERVICE_TOKEN")}
        supplier = self.resources.enter_context(fake_deepseek())
        settings.update(ZOOWAY_LOG_REPORT_INTERVAL="10m", ZOOWAY_INSTANCE_ID="control-modes",
                        DEEPSEEK_API_KEY="fixture-only", DEEPSEEK_BASE_URL=f"http://{HOST}:{supplier.server_port}")
        with service("gateway", settings, self.directory, real_catalog=True, controlled_shutdown=True) as (gateway, process):
            self.check_public_boundary(gateway)
            self.assertEqual(401, request(gateway, "GET", "/gateway/v1/models")[0])
            key = issue_model_key(gateway, self.admin, ["deepseek-flash"])
            def model_names():
                status, reply = request(gateway, "GET", "/gateway/v1/models", key)
                self.assertEqual(200, status)
                return [item["id"] for item in reply["data"]]
            wait_for(model_names, lambda names: "deepseek-flash" in names, "Protocol to validate the configured mock endpoint")
            process.stdin.close()
            self.assertEqual(0, process.wait(timeout=18))
        trace = b"".join(path.read_bytes() for path in (self.directory / "logs/gateway/control-modes").glob("trace*.jsonl"))
        self.assertIn(b'gateway_request_finished', trace)
        confirmed = self.docker("exec", self.database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
            "SELECT sum(confirmed_offset) FROM report_source WHERE stream='trace' AND instance='control-modes'")
        self.assertEqual(len(trace), int(confirmed))

    def test_embedded_control_serves_independent_protocol(self):
        with fake_deepseek() as upstream, ExitStack() as listeners:
            private = PendingListener(listeners)
            protocol = PendingListener(listeners)
            private_port, protocol_port = private.handoff(), protocol.port
            vendor = {"DEEPSEEK_BASE_URL": f"http://{HOST}:{upstream.server_port}", "DEEPSEEK_API_KEY": "test-only"}
            settings = {**self.settings, **vendor, "GATEWAY_CONTROL_EMBEDDED_PORT": str(private_port),
                        "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol_port}"}
            with service("gateway", settings, self.directory, real_catalog=True) as gateway:
                reader = {**self.settings, **vendor, "CONTROL_BASE_URL": f"http://{HOST}:{private_port}"}
                with service("protocol", reader, self.directory, port=protocol.handoff(), real_catalog=True):
                    self.check_real_delegation(gateway, private_port, upstream)

    def test_remote_control_serves_embedded_protocol(self):
        with service("control", self.settings, self.directory, real_catalog=True) as control, fake_deepseek() as upstream:
            settings = {**self.settings, "GATEWAY_CONTROL_MODE": "remote", "GATEWAY_CONTROL_BASE_URL": f"http://{HOST}:{control}",
                        "GATEWAY_CONTROL_EMBEDDED_PORT": str(control), "DEEPSEEK_BASE_URL": f"http://{HOST}:{upstream.server_port}",
                        "DEEPSEEK_API_KEY": "test-only"}
            with service("gateway", settings, self.directory, real_catalog=True) as gateway:
                self.check_real_delegation(gateway, control, upstream)

    def test_remote_control_loss_is_a_transport_status(self):
        path = "/portal/v1/api/announcements/active"
        with ExitStack() as gateway_process:
            with service("control", self.settings, self.directory, real_catalog=True) as control:
                settings = dict(self.settings, GATEWAY_CONTROL_MODE="remote",
                                GATEWAY_CONTROL_BASE_URL=f"http://{HOST}:{control}")
                gateway = gateway_process.enter_context(service("gateway", settings, self.directory, real_catalog=True))
                self.assertEqual(200, request(gateway, "GET", path)[0])
            with closing(http.client.HTTPConnection(HOST, gateway, timeout=10)) as conn:
                conn.request("GET", path)
                with conn.getresponse() as reply:
                    self.assertIn(reply.status, (502, 503))
                    page_reply(reply, reply.read(), transport=reply.status)


if __name__ == "__main__":
    unittest.main()
