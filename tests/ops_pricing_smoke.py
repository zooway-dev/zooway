"""Preview three price feeds over HTTPS, then publish or roll back through Gateway and a real Control/PG."""
import gzip
import json
import os
import secrets
import ssl
import tempfile
import threading
import unittest
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from accounts_smoke import call, postgres, provision_operator
from chat_chain_smoke import HOST, service, service_directory
from email_registration_smoke import configure_tls
from runtime_catalog_fixture import control_connection


BASE = "/admin/v1/api/pricing"
FEEDS = {
    "/api/v1/models": {"data": [{"id": "chat", "pricing": {"prompt": "0.0000005", "completion": "0.000002",
                    "input_cache_read": "0"}}]},
    "/api.json": {"vendor": {"models": {"chat": {"id": "chat", "cost": {"input": 1.25, "output": 5}}}},
                  "other": {"models": {"chat": {"id": "chat", "cost": {"input": 9, "output": 10}}}}},
    "/api/pricing": {"success": True, "data": [{"model_name": "chat", "quota_type": 0, "model_ratio": 1.5,
                    "completion_ratio": 3, "cache_ratio": 0.25, "create_cache_ratio": 1.25}]},
}


class PriceFeed(BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.hits.append(self.path)
        if self.path == "/redirect":
            self.send_response(302)
            self.send_header("Location", "/private")
            self.end_headers()
            return
        if self.path in ("/gzip-too-large", "/wire-too-large"):
            raw = b" " * (4 * 1024 * 1024 + 1)
        else:
            raw = json.dumps(FEEDS.get(self.path, {})).encode()
        compress = self.path != "/wire-too-large"
        data = gzip.compress(raw) if compress else raw
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        if compress:
            self.send_header("Content-Encoding", "gzip")
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLEOFError):
            pass

    def log_message(self, *args):
        pass


class OpsPricingSmoke(unittest.TestCase):
    def test_price_sources_and_atomic_publication(self):
        with ExitStack() as stack:
            evidence = os.environ.get("OPS_PRICING_EVIDENCE_DIR")
            if evidence:
                root = Path(evidence)
                root.mkdir(parents=True, exist_ok=False)
            else:
                root = Path(stack.enter_context(service_directory()))
            certificate = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            pg, container, cli = stack.enter_context(postgres())
            self.sql = lambda q: cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                                     "-d", "llm_gateway", "-c", q).strip()
            feed = stack.enter_context(ThreadingHTTPServer((HOST, 0), PriceFeed))
            feed.hits = []
            tls = configure_tls(feed, certificate)
            feed.socket = feed.context.wrap_socket(feed.socket, server_side=True)
            threading.Thread(target=feed.serve_forever, daemon=True).start()
            stack.callback(feed.shutdown)
            self.origin = f"https://{HOST}:{feed.server_port}"
            self.admin, internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            env = {**pg, "JAVA_TOOL_OPTIONS": tls["JAVA_TOOL_OPTIONS"], "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin,
                   "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal, "CONTROL_CATALOG_SERVICE_TOKEN": internal,
                   "ZOOWAY_LOG_REPORT_TOKEN": internal, "CONTROL_PRICING_SYNC_ALLOWED_ORIGINS": self.origin,
                   "CONTROL_PRICING_SYNC_TEST_LOOPBACK": "true"}
            for name in ("control", "gateway"):
                (root / name).mkdir()
            control = stack.enter_context(service("control", env, root / "control", real_catalog=True))
            self.gw = stack.enter_context(service("gateway", {**control_connection(control, internal),
                    "ZOOWAY_LOG_REPORT_TOKEN": internal}, root / "gateway", real_catalog=True))
            self.operator = provision_operator(control, self.admin, "sync-pricer", ["pricing"])["sessionToken"]
            other = provision_operator(control, self.admin, "sync-auditor", ["audit"])["sessionToken"]
            call(self.gw, "POST", BASE + "/sync/preview", other, {"source": "oneapi"}, expect=403)
            self.seed_cards()
            expected = self.check_previews()
            self.check_publication(expected)
            self.check_transport(feed)

    def seed_cards(self):
        for name, currency in (("sync-open", "USD"), ("sync-dev", "USD"), ("sync-one", "CNY")):
            call(self.gw, "POST", BASE + "/cards?id=" + name, self.operator, {"currency": currency, "rates": {
                "cacheMiss": "0.123456789012345678", "output": "11", "cacheWrite1h": "13", "native": {"imageOutput": "0.35"}
            }}, expect=201)

    def preview(self, source, path, target, *, expect=200, **settings):
        return call(self.gw, "POST", BASE + "/sync/preview", self.operator,
                    {"source": source, "sourceUrl": self.origin + path, "targets": [target], **settings}, expect=expect)

    def check_previews(self):
        rows = []
        count = "SELECT count(*) FROM pricing_card_version WHERE card_id LIKE 'sync-%'"
        for source, path, target, kwargs, miss, output in (
            ("openrouter", "/api/v1/models", {"modelId": "chat", "cardId": "sync-open"}, {}, "0.5", "2"),
            ("models_dev", "/api.json", {"provider": "vendor", "modelId": "chat", "cardId": "sync-dev"}, {}, "1.25", "5"),
            ("oneapi", "/api/pricing", {"modelId": "chat", "cardId": "sync-one"}, {"currency": "CNY", "fxRate": "7.25"},
             "21.75", "65.25")
        ):
            row = self.preview(source, path, target, **kwargs)["items"][0]
            self.assertEqual(miss, row["converted"]["cacheMiss"])
            self.assertEqual(output, row["converted"]["output"])
            self.assertEqual("0.123456789012345678", row["current"]["rates"]["cacheMiss"])
            self.assertNotIn("cacheWrite1h", row["applyItem"])
            self.assertEqual("0.35", row["current"]["native"]["imageOutput"])
            rows.append(row["applyItem"])
        self.assertEqual("0", rows[0]["cacheHit"])
        self.assertNotIn("cacheHit", rows[1])
        self.assertEqual("3", self.sql(count))
        self.preview("oneapi", "/api/pricing", {"modelId": "chat", "cardId": "sync-one"}, expect=400)
        manual = self.preview("openrouter", "/api/v1/models", {"modelId": "chat", "cardId": "sync-open"}, multiplier="2")["items"][0]
        self.assertEqual("manual_review", manual["changeType"])
        self.assertIsNone(manual["applyItem"])
        print("Preview cacheMiss/output (per million):", [(r["cardId"], r["currency"], r["cacheMiss"], r["output"])
              for r in rows], "persisted versions:", self.sql(count), flush=True)
        return rows

    def check_publication(self, rows):
        path = BASE + "/sync/apply"
        call(self.gw, "POST", path, self.operator, {"items": [rows[0], {**rows[1], "cardId": "no-such-card"}]}, expect=400)
        self.assertEqual("3", self.sql("SELECT count(*) FROM pricing_card_version WHERE card_id LIKE 'sync-%'"))
        saved = call(self.gw, "POST", path, self.operator, {"items": rows})["versions"]
        self.assertEqual({"sync-dev", "sync-open", "sync-one"}, set(saved))
        self.assertEqual("6", self.sql("SELECT count(*) FROM pricing_card_version WHERE card_id LIKE 'sync-%'"))
        self.assertEqual("6", self.sql("SELECT count(*) FROM pricing_card_version WHERE card_id LIKE 'sync-%' "
                            "AND cache_write_1h=13 AND (native_rates->>'imageOutput')::numeric=0.35"))
        self.assertEqual("1", self.sql("SELECT count(*) FROM operator_audit WHERE action='pricing.cards_synced' "
                                       "AND (summary->>'count')::int=3"))
        call(self.gw, "POST", path, self.operator, {"items": rows}, expect=409)
        print("Invalid batch retained 3 versions; 3 confirmed versions published; stale replay 409;"
              " retained cacheWrite1h=13, native.imageOutput=0.35 on all 6 versions; 1 audit row.", flush=True)

    def check_transport(self, feed):
        target = {"modelId": "chat", "cardId": "sync-open"}
        for path in ("/redirect", "/gzip-too-large", "/wire-too-large"):
            self.preview("openrouter", path, target, expect=502)
        self.assertNotIn("/private", feed.hits)
        for url in ("http://127.0.0.1/", "https://169.254.169.254/latest/", "https://127.0.0.1:1/"):
            call(self.gw, "POST", BASE + "/sync/preview", self.operator, {"source": "openrouter", "sourceUrl": url}, expect=400)


if __name__ == "__main__":
    unittest.main()
