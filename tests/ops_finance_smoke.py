"""Exercise native financial downloads and low wallet warnings through two packaged Gateways/Controls and PG 15."""
import csv
import http.client
import io
import json
import secrets
import socketserver
import threading
import time
import unittest
import uuid
from contextlib import ExitStack, closing
from email import message_from_bytes
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue

from accounts_smoke import call, fixture_session, history_url, postgres, provision_operator
from chat_chain_smoke import HOST, service, service_directory
from email_registration_smoke import configure_tls


class Hook(BaseHTTPRequestHandler):
    def do_POST(self):
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.events.put((self.path, payload))
        self.send_response(204)
        self.end_headers()

    def log_message(self, *args):
        pass


class Mail(socketserver.StreamRequestHandler):
    """Disposable TLS relay for the configured machine sender. Capture To and decoded body, never credentials."""
    def handle(self):
        self.connection.settimeout(5)
        self.wfile.write(b"220 test\r\n")
        while line := self.rfile.readline(1024):
            if line.startswith((b"EHLO ", b"MAIL FROM:", b"RCPT TO:")):
                self.wfile.write(b"250 OK\r\n")
            elif line == b"DATA\r\n":
                self.wfile.write(b"354 Message\r\n")
                lines = []
                while chunk := self.rfile.readline(4096):
                    if chunk == b".\r\n":
                        break
                    lines.append(chunk)
                else:
                    return
                message = message_from_bytes(b"".join(lines))
                self.server.events.put((message["To"], message.get_payload(decode=True).decode("utf-8")))
                self.wfile.write(b"250 OK\r\n")
            else:
                return


def serve(stack, server):
    threading.Thread(target=server.serve_forever, daemon=True).start()
    stack.callback(server.shutdown)
    return server


class OpsFinanceSmoke(unittest.TestCase):
    def test_download_and_balance_warning(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            env, container, docker = stack.enter_context(postgres())
            self.sql = lambda sql: docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                                          "-U", "postgres", "-d", "llm_gateway", "-c", sql).strip()
            hook = stack.enter_context(ThreadingHTTPServer((HOST, 0), Hook))
            tls = configure_tls(hook, root)
            hook.socket = hook.context.wrap_socket(hook.socket, server_side=True)
            self.hooks = hook.events = Queue()
            serve(stack, hook)
            mail = stack.enter_context(socketserver.ThreadingTCPServer((HOST, 0), Mail))
            mail.socket = hook.context.wrap_socket(mail.socket, server_side=True)
            self.mail = mail.events = Queue()
            serve(stack, mail)
            self.origin = f"https://{HOST}:{hook.server_port}"
            self.admin = secrets.token_urlsafe(32)
            self.secret_path = "/notify/" + secrets.token_urlsafe(30)
            config = {**env, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, "JAVA_TOOL_OPTIONS": tls["JAVA_TOOL_OPTIONS"],
                      "ZOOWAY_CREDENTIAL_KEY": secrets.token_hex(32), "CONTROL_WALLET_LOW_BALANCE_INTERVAL": "PT1S",
                      "CONTROL_WALLET_ALERT_TEST_ORIGINS": self.origin, "CONTROL_SIGNUP_SMTP_HOST": HOST,
                      "CONTROL_SIGNUP_SMTP_PORT": str(mail.server_address[1]), "CONTROL_SIGNUP_SMTP_SECURITY": "tls",
                      "CONTROL_SIGNUP_SMTP_FROM": "wallet@example.test"}
            ports = []
            for role in ("first", "second"):
                directory = root / role
                directory.mkdir()
                settings = {**config, "ZOOWAY_INSTANCE_ID": role, "ZOOWAY_LOG_DIR": str(directory / "jsonl")}
                ports.append(stack.enter_context(service("gateway", settings, directory, real_catalog=True)))
            self.a, self.b = ports
            self.setup_accounts()
            self.csv_contract()
            self.low_balance()
            for log in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                self.assertNotIn(self.secret_path.encode(), log.read_bytes(), log.name)

    def setup_accounts(self):
        self.team = call(self.a, "POST", "/admin/accounts/teams", self.admin,
                         {"name": "Finance export", "billingMode": "PREPAID", "currency": "CNY"}, expect=201)["id"]
        password = secrets.token_urlsafe(24)
        self.user = call(self.a, "POST", "/admin/accounts/users", self.admin,
                         {"login": "fund-admin", "email": "wallet-admin@example.test", "password": password}, expect=201)["id"]
        call(self.a, "PUT", f"/admin/accounts/teams/{self.team}/members/{self.user}", self.admin, {"teamAdmin": True}, expect=204)
        self.session = call(self.a, "POST", "/portal/v1/api/account/login",
                            body={"login": "fund-admin", "password": password})["sessionToken"]
        self.only_audit = provision_operator(self.a, self.admin, "export-auditor", ["audit"])["sessionToken"]
        self.member_base = f"/portal/v1/api/account/teams/{self.team}/"
        self.admin_base = "/admin/v1/api/billing/"

    def download(self, path, token, status=200):
        with closing(http.client.HTTPConnection(HOST, self.a, timeout=24)) as conn:
            conn.request("GET", path, headers={"Authorization": "Bearer " + fixture_session(token)} if token else {})
            with conn.getresponse() as response:
                raw = response.read()
                self.assertEqual(status, response.status, (path, raw[:250]))
                if status != 200:
                    self.assertFalse(raw.startswith(b"\xef\xbb\xbf"))
                    self.assertEqual(status, json.loads(raw)["code"])
                    return json.loads(raw)["message"]
                self.assertEqual("text/csv", response.headers.get_content_type())
                self.assertTrue(response.getheader("Content-Disposition", "").startswith("attachment;"))
                self.assertTrue(raw.startswith(b"\xef\xbb\xbf"))
                return list(csv.DictReader(io.StringIO(raw.decode("utf-8-sig"), newline="")))

    def csv_contract(self):
        pay_window = self.member_base + "billing/requests/export"
        admin_requests = self.admin_base + "requests/export"
        orders = self.admin_base + "recharge/orders/export"
        wallet = self.member_base + "wallet/entries/export"
        self.sql(f"""INSERT INTO billing_request(request_id,team_id,first_seen_at,accepted_at,public_model,sale_currency,
                    sale_amount,sale_status) VALUES ('export-proof','{self.team}',now(),now(),'=test,"model"','CNY',1.23004567,'priced');
                    INSERT INTO recharge_order(id,team_id,payer_id,offer_id,channel,channel_version,currency,amount,
                        bonus_amount,expires_at) VALUES (gen_random_uuid(),'{self.team}','{self.user}',gen_random_uuid(),
                        'stripe',1,'CNY',10.01234567,0.01000201,now()+interval '5 minutes')""")
        call(self.a, "PUT", f"/admin/billing/wallets/{self.team}/entries/{uuid.uuid4()}", self.admin,
             {"currency": "CNY", "amount": "20.000011", "reason": "+money,exact"}, expect=204)
        for path, token in ((pay_window,self.session), (admin_requests,self.admin)):
            row = next(x for x in self.download(history_url(path), token) if x["request_id"] == "export-proof")
            self.assertEqual(("'=test,\"model\"", "1.23004567"), (row["public_model"], row["sale_amount"]))
        row = self.download(history_url(wallet), self.session)[0]
        self.assertEqual(("'+money,exact", "20.000011"), (row["reason"], row["amount"]))
        row = self.download(history_url(orders + "?channel=stripe"), self.admin)[0]
        self.assertEqual(("10.01234567", "0.01000201"), (row["amount"], row["bonus_amount"]))
        self.download(history_url(admin_requests), self.only_audit, 403)
        self.download(history_url(orders), self.only_audit, 403)
        self.download(history_url(pay_window), "", 401)
        self.download(history_url(pay_window.replace(self.team, str(uuid.uuid4()))), self.session, 404)
        self.download(wallet, self.session, 400)
        self.sql(f"""INSERT INTO billing_request(request_id,team_id,first_seen_at,accepted_at)
                    SELECT 'limit-'||g,'{self.team}',now(),now() FROM generate_series(1,50000) g""")
        self.assertIn("50,000", self.download(history_url(pay_window), self.session, 400))
        print("Four native CSV routes, current permissions, exact decimals, BOM, safe cells, and 50,001-row rejection verified.", flush=True)

    def low_balance(self):
        endpoint = self.member_base + "wallet/low-balance-alert"
        secret = self.origin + self.secret_path
        defaults = call(self.b, "GET", endpoint, self.session)
        self.assertFalse(defaults["enabled"])
        self.assertEqual(1440, defaults["cooldownMinutes"])
        call(self.a, "PUT", endpoint, self.session, {"webhookUrl": "http://169.254.169.254/private"}, expect=400)
        call(self.a, "PUT", endpoint, self.session, {"webhookUrl": "https://10.0.0.1/private"}, expect=400)
        saved = call(self.a, "PUT", endpoint, self.session, {"enabled": True, "threshold": "3.000001",
                     "cooldownMinutes": 60, "notifyEmail": True, "webhookUrl": secret})
        self.assertEqual("3.000001", saved["threshold"])
        self.assertTrue(saved["webhookConfigured"])
        self.assertNotIn(self.secret_path, json.dumps(saved))
        persisted = self.sql(f"SELECT row_to_json(a)::text FROM billing_wallet_alert a WHERE team_id='{self.team}'")
        self.assertNotIn(self.secret_path, persisted)
        self.sql(f"UPDATE billing_wallet SET reserved=17.000010 WHERE team_id='{self.team}'")
        path, event = self.hooks.get(timeout=15)
        self.assertEqual(self.secret_path, path)
        self.assertEqual(("wallet.low_balance","3.000001"), (event["type"], event["available"]))
        recipient, body = self.mail.get(timeout=12)
        self.assertEqual("<wallet-admin@example.test>", recipient)
        self.assertIn("3.000001", body)
        result = call(self.b, "POST", endpoint + "/test", self.session)
        self.assertEqual("delivered", result["status"])
        self.assertEqual("wallet.low_balance.test", self.hooks.get(timeout=5)[1]["type"])
        self.mail.get(timeout=5)
        call(self.a, "POST", endpoint + "/test", self.session, expect=429)
        time.sleep(3)
        self.assertTrue(self.hooks.empty() and self.mail.empty(), "duplicate deliveries across Control replicas")
        state = call(self.a, "GET", endpoint, self.session)
        self.assertEqual("delivered", state["lastDeliveryStatus"])
        self.assertTrue(state["lastNotifiedAt"] and state["lastTestAt"])
        cleared = call(self.b, "PUT", endpoint, self.session, {"clearWebhook": True})
        self.assertFalse(cleared["webhookConfigured"])
        call(self.a, "PUT", f"/admin/accounts/teams/{self.team}/members/{self.user}", self.admin, {"teamAdmin": False}, expect=204)
        call(self.b, "GET", endpoint, self.session, expect=403)
        print("Two Control replicas: one automatic and one independent test notification via TLS SMTP + HTTPS, cold claim and cooldown verified.", flush=True)


if __name__ == "__main__":
    unittest.main()
