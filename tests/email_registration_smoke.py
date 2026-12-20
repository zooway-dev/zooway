"""Register through two Gateway/Control processes, a loopback SMTP relay and an isolated PostgreSQL."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import shutil
import socketserver
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
from page_api import page_reply
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from email import message_from_bytes, policy
from pathlib import Path
from queue import Queue

from accounts_smoke import call, postgres, wait_for_model_key
from chat_chain_smoke import HOST, ROOT, service
from local_mode_smoke import wait_for


def verification_mail(lines):
    message = message_from_bytes(b"".join(lines), policy=policy.default)
    # Header objects normalize <address> to address. Check the original SMTP header verbatim.
    recipient = next(value for name, value in message.raw_items() if name.lower() == "to")
    return recipient, message["Subject"], message.get_content().splitlines()


class MailHandler(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(5)
        if self.server.bad_greeting:
            self.wfile.write(b"220 " + b"x" * 512 + b"\r\n")
            if self.rfile.readline(1024):
                self.server.accepted_oversize.set()
            return
        self.wfile.write(b"220 test relay\r\n")
        authenticated = False
        while True:
            command = self.rfile.readline(1024)
            if not command or command == b"QUIT\r\n":
                return
            if command.startswith(b"EHLO "):
                capability = b"AUTH PLAIN" if isinstance(self.connection, ssl.SSLSocket) else b"STARTTLS"
                self.wfile.write(b"250-test relay\r\n250 " + capability + b"\r\n")
            elif command == b"STARTTLS\r\n":
                self.wfile.write(b"220 upgrade\r\n")
                self.rfile.close()
                self.wfile.close()
                self.request = self.server.context.wrap_socket(self.connection, server_side=True)
                self.setup()
            elif isinstance(self.connection, ssl.SSLSocket) and command == self.server.auth:
                self.wfile.write(b"235 OK\r\n")
                authenticated = True
            elif authenticated and command.startswith((b"MAIL FROM:", b"RCPT TO:")):
                self.wfile.write(b"250 OK\r\n")
            elif authenticated and command == b"DATA\r\n":
                self.wfile.write(b"354 send message\r\n")
                lines = []
                while line := self.rfile.readline(1024):
                    if line == b".\r\n":
                        break
                    lines.append(line)
                if not line:
                    return
                self.server.mailbox.put(verification_mail(lines))
                self.wfile.write(b"451 unavailable\r\n" if self.server.unavailable else b"250 accepted\r\n")
            else:
                self.wfile.write(b"502 unsupported\r\n")

    def finish(self):
        try:
            super().finish()
        finally:
            self.connection.close()


def configure_tls(relay, scratch):
    # Only a disposable loopback certificate is written to the temporary directory. SMTP credentials stay in memory.
    openssl = shutil.which("openssl")
    if not openssl and os.name == "nt" and shutil.which("git"):
        openssl = str(Path(shutil.which("git")).resolve().parents[1] / "mingw64/bin/openssl.exe")
    keytool = str(Path(os.environ["JAVA_HOME"]) / "bin/keytool") if os.environ.get("JAVA_HOME") else "keytool"
    cert, key, trust = (Path(scratch) / filename for filename in ("relay.pem", "relay.key", "trust.p12"))
    subprocess.run([openssl or "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                    "-keyout", key, "-out", cert], check=True, capture_output=True)
    subprocess.run([keytool, "-importcert", "-noprompt", "-alias", "loopback", "-file", cert, "-keystore", trust,
                    "-storepass", "changeit"], check=True, capture_output=True)
    relay.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    relay.context.load_cert_chain(cert, key)
    password = secrets.token_urlsafe(24)
    relay.auth = b"AUTH PLAIN " + base64.b64encode(b"\0test\0" + password.encode()) + b"\r\n"
    return {"JAVA_TOOL_OPTIONS": f'-Djavax.net.ssl.trustStore="{trust}" -Djavax.net.ssl.trustStorePassword=changeit',
            "CONTROL_SIGNUP_SMTP_USERNAME": "test", "CONTROL_SIGNUP_SMTP_PASSWORD": password}

class RegistrationSmoke(unittest.TestCase):
    base = "/portal/v1/api/account"
    defaults = "/admin/v1/api/accounts/teams/default-personal-models"

    def test_verification_and_account_setup(self):
        root = ROOT / "logs" / "email-registration" / (time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6])
        root.mkdir(parents=True)
        print("Artifacts:", root, flush=True)
        with ExitStack() as stack:
            db, container, docker = stack.enter_context(postgres(retain_on_failure=root))
            self.sql = lambda sql: docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                                         "-d", "llm_gateway", "-c", sql)
            self.relay = stack.enter_context(socketserver.ThreadingTCPServer((HOST, 0), MailHandler))
            self.relay.mailbox, self.relay.unavailable, self.relay.bad_greeting = Queue(), False, False
            self.relay.accepted_oversize = threading.Event()
            tls_settings = configure_tls(self.relay, stack.enter_context(tempfile.TemporaryDirectory(prefix="signup-smtp-")))
            threading.Thread(target=self.relay.serve_forever, daemon=True).start()
            stack.callback(self.relay.shutdown)
            config = {**db, **tls_settings, "CONTROL_ACCOUNTS_ADMIN_TOKEN": secrets.token_urlsafe(32),
                      "CONTROL_SIGNUP_SMTP_HOST": HOST, "CONTROL_SIGNUP_SMTP_PORT": str(self.relay.server_address[1]),
                      "CONTROL_SIGNUP_SMTP_FROM": "portal@example.test",
                      "DEEPSEEK_BASE_URL": f"http://{HOST}:1", "DEEPSEEK_API_KEY": secrets.token_urlsafe(24),
                      "CONTROL_SIGNUP_SMTP_HOURLY_LIMIT": "8", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms"}
            ports = []
            gateways = stack.enter_context(ExitStack())
            for name in ("gateway-a", "gateway-b"):
                directory = root / name
                directory.mkdir()
                settings = {**config, "ZOOWAY_INSTANCE_ID": name, "ZOOWAY_LOG_DIR": str(directory / "jsonl")}
                ports.append(gateways.enter_context(service("gateway", settings, directory, real_catalog=True)))
            self.a, self.b = ports
            self.admin = config["CONTROL_ACCOUNTS_ADMIN_TOKEN"]
            initial = wait_for(lambda: call(self.a, "GET", self.defaults, self.admin),
                               lambda data: any(c["publicModel"] == "deepseek-flash" and c["eligible"]
                                                for c in data["candidates"]), "eligible personal model", interval=.2)
            self.assertEqual([], initial["defaultPersonalModels"])
            call(self.a, "PUT", self.defaults, self.admin, {"defaultPersonalModels": ["not-published"]}, expect=400)
            call(self.a, "PUT", self.defaults, self.admin, {"defaultPersonalModels": ["deepseek-flash"]})
            self.assertEqual(["deepseek-flash"], call(self.b, "GET", self.defaults, self.admin)["defaultPersonalModels"])
            self.signup()
            self.delivery_failures()
            gateways.close()
            for log in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                data = log.read_bytes()
                self.assertFalse(any(secret.encode() in data for secret in self.sensitive), f"Credential found in {log}")

    def request_code(self, port, address, status=202, language=None):
        headers = {"Accept-Language": language} if language else {}
        return call(port, "POST", self.base + "/registration/email", body={"email": address}, headers=headers, expect=status)

    def delivered(self, address, language="zh-CN"):
        recipient, subject, lines = self.relay.mailbox.get(timeout=3)
        self.assertEqual("<" + address + ">", recipient)
        if language == "en":
            self.assertEqual("Portal registration verification code", subject)
            self.assertEqual("Your registration code (valid for 10 minutes):", lines[0])
            self.assertEqual(["", "If you did not request registration, you can ignore this message."], lines[2:])
        else:
            self.assertEqual("门户注册验证码", subject)
            self.assertEqual("你的注册验证码（10 分钟内有效）", lines[0])
            self.assertEqual(["", "如果不是你本人申请注册，请忽略此邮件。"], lines[2:])
        token = lines[1]
        self.assertEqual(43, len(token))
        return token

    def confirm(self, port, address, code, password):
        # Return the status as data so the two concurrent contenders can arrive in either order.
        with closing(http.client.HTTPConnection(HOST, port, timeout=10)) as conn:
            body = json.dumps({"email": address, "code": code, "password": password})
            conn.request("POST", self.base + "/registration/confirm", body, {"Content-Type": "application/json"})
            with conn.getresponse() as response:
                result = page_reply(response, response.read())
                return result["code"], result["data"] if result["code"] == 200 else result

    def signup(self):
        email = "signup@example.test"
        password = secrets.token_urlsafe(24)
        call(self.b, "GET", self.base + "/me", expect=401)
        call(self.b, "GET", self.base + "/registration/email", expect=401)
        with ThreadPoolExecutor(2) as threads:
            self.assertEqual([None, None], list(threads.map(lambda port: self.request_code(port, email.upper()), [self.a, self.b])))
        code = self.delivered(email)
        self.assertTrue(self.relay.mailbox.empty())
        self.assertEqual(hashlib.sha256(code.encode()).hexdigest(),
                         self.sql("SELECT token_digest FROM account_email_verification WHERE email='signup@example.test'"))
        self.assertEqual("0", self.sql("SELECT count(*) FROM account_user WHERE email='signup@example.test'"))
        with ThreadPoolExecutor(2) as threads:
            results = list(threads.map(lambda port: self.confirm(port, email, code, password), [self.a, self.b]))
        self.assertEqual([200, 400], sorted(status for status, _ in results))
        created = next(record for status, record in results if status == 200)
        self.assertIn("code", next(record for status, record in results if status == 400)["message"])
        session = call(self.a, "POST", self.base + "/login", body={"login": email, "password": password})["sessionToken"]
        profile = call(self.b, "GET", self.base + "/me", session)
        self.assertEqual(created["userId"], profile["id"])
        team, = profile["teams"]
        self.assertEqual((created["teamId"], True, "PREPAID"), (team["id"], team["teamAdmin"], team["billingMode"]))
        self.assertTrue(team["personal"])
        self.assertEqual(["deepseek-flash"], team["models"])
        call(self.b, "PUT", self.defaults, self.admin, {"defaultPersonalModels": []})
        self.assertEqual(team["models"], call(self.a, "GET", self.base + "/me", session)["teams"][0]["models"])
        wallet = call(self.a, "GET", self.base + "/teams/" + team["id"] + "/wallet", session)
        self.assertEqual(("CNY", "0", "0"), (wallet["currency"], wallet["balance"], wallet["reserved"]))
        key = call(self.a, "POST", self.base + "/keys", session, {"teamId": team["id"], "name": "personal"}, expect=201)
        wait_for_model_key(self.b, key["apiKey"], team["models"])
        self.sensitive = (code, password, session, key["apiKey"])
        self.sql("UPDATE account_email_verification SET next_send_at='epoch' WHERE email='signup@example.test'")
        self.request_code(self.b, email, language="en")
        existing_code = self.delivered(email, language="en")
        status, error = self.confirm(self.a, email, existing_code, secrets.token_urlsafe(24))
        self.assertEqual(409, status)
        self.assertIn("email", error["message"])
        self.assertEqual(400, self.confirm(self.b, email, existing_code, password)[0])
        call(self.b, "POST", self.base + "/login", body={"login": email, "password": password})

    def delivery_failures(self):
        address = "retry@example.test"
        password = secrets.token_urlsafe(24)
        self.relay.bad_greeting = True
        self.assertIn("email", self.request_code(self.a, address, 503)["message"])
        self.assertFalse(self.relay.accepted_oversize.is_set())
        self.relay.bad_greeting = False
        self.relay.unavailable = True
        self.assertIn("email", self.request_code(self.a, address, 503)["message"])
        self.assertEqual(400, self.confirm(self.b, address, self.delivered(address), password)[0])
        self.relay.unavailable = False
        self.request_code(self.b, address)
        code = self.delivered(address)
        for _ in range(5):
            self.assertEqual(400, self.confirm(self.a, address, "wrong", password)[0])
        self.assertEqual(400, self.confirm(self.b, address, code, password)[0])
        self.sql("UPDATE account_email_verification SET next_send_at='epoch' WHERE email='retry@example.test'")
        self.request_code(self.a, address)
        new_code = self.delivered(address)
        self.assertEqual(400, self.confirm(self.b, address, code, password)[0])
        self.sql("UPDATE account_email_verification SET expires_at='epoch' WHERE email='retry@example.test'")
        self.assertEqual(400, self.confirm(self.b, address, new_code, password)[0])
        self.sql("UPDATE account_email_quota SET window_start=date_trunc('hour',now(),'UTC'),sent=8")
        self.assertIn("hour", self.request_code(self.b, "other@example.test", 429)["message"])
        self.assertTrue(self.relay.mailbox.empty())


if __name__ == "__main__":
    unittest.main()
