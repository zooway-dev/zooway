"""Portal recovery, verified contacts and Turnstile across two real embedded Gateway/Control instances."""
import json
import secrets
import socketserver
import threading
import unittest
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from urllib.parse import parse_qs

from accounts_smoke import call, postgres
from chat_chain_smoke import HOST, service, service_directory
from email_registration_smoke import configure_tls, verification_mail

ACCOUNT = "/portal/v1/api/account"
SETTINGS = "/admin/v1/api/settings/turnstile"
PUBLIC = "/portal/v1/api/settings/public"


class Mailbox(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(5)
        self.wfile.write(b"220 fixture\r\n")
        for line in self.rfile:
            command = line.split(b" ", 1)[0].strip()
            if command in (b"EHLO", b"MAIL", b"RCPT"):
                self.wfile.write(b"250 ok\r\n")
            elif command == b"DATA":
                self.wfile.write(b"354 send\r\n")
                lines = []
                while True:
                    part = self.rfile.readline(2048)
                    if not part:
                        return
                    if part == b".\r\n":
                        break
                    lines.append(part)
                self.server.received.put(verification_mail(lines))
                self.wfile.write(b"250 accepted\r\n")
            else:
                return


class Siteverify(BaseHTTPRequestHandler):
    def do_POST(self):
        fields = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        token = fields.get("response", [""])[0]
        valid = (self.path == "/turnstile/v0/siteverify" and fields.get("secret") == [self.server.secret]
                 and token in ("valid", "foreign-host"))
        payload = {"success": valid, "hostname": "elsewhere.example" if token == "foreign-host" else "portal.example"}
        data = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


def start(stack, server):
    stack.enter_context(server)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    stack.callback(server.shutdown)


class PortalRecovery(unittest.TestCase):
    def send_reset(self, email, token="valid", expect=202):
        return call(self.a, "POST", ACCOUNT + "/password-reset/email", body={"email": email, "turnstileToken": token}, expect=expect)

    def delivered(self, address, expected_subject):
        recipient, subject, lines = self.received.get(timeout=8)
        self.assertEqual("<" + address + ">", recipient)
        self.assertEqual(expected_subject, subject)
        code = lines[1]
        self.assertEqual(43, len(code))
        self.private.add(code)
        return code

    def start_account(self, email, password):
        call(self.a, "POST", ACCOUNT + "/registration/email", body={"email": email}, expect=400)
        call(self.a, "POST", ACCOUNT + "/registration/email", body={"email": email, "turnstileToken": "invalid"}, expect=400)
        call(self.a, "POST", ACCOUNT + "/registration/email", body={"email": email, "turnstileToken": "valid"}, expect=202)
        code = self.delivered(email, "门户注册验证码")
        result = call(self.b, "POST", ACCOUNT + "/registration/confirm",
                      body={"email": email, "code": code, "password": password}, expect=201)
        session = call(self.b, "POST", ACCOUNT + "/login", body={"login": email, "password": password})["sessionToken"]
        self.private.add(session)
        return result["userId"], result["teamId"], session

    def check_recovery(self):
        email, changed = "original@example.test", "new-contact@example.test"
        password, replacement = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
        self.private.update((password, replacement))
        user, team, session = self.start_account(email, password)
        for port in (self.a, self.b):
            self.assertEqual(user, call(port, "GET", ACCOUNT + "/me", session)["id"])
        profile = ACCOUNT + "/me/contacts"
        call(self.a, "PUT", profile, session, {"email": changed}, expect=400)
        call(self.b, "POST", profile + "/email-verification", body={"email": changed}, expect=401)
        call(self.a, "POST", profile + "/email-verification", session, {"email": changed}, expect=202)
        proof = self.delivered(changed, "验证门户联系邮箱")
        payload = {"email": changed, "code": proof, "newPassword": replacement}
        call(self.b, "POST", ACCOUNT + "/password-reset/confirm", body=payload, expect=400)
        call(self.b, "PUT", profile, session, {"email": changed, "code": proof}, expect=204)
        self.assertEqual(changed, call(self.a, "GET", ACCOUNT + "/me", session)["email"])
        self.sql("UPDATE account_email_verification SET next_send_at='epoch' WHERE purpose='contact_email'")
        self.send_reset(changed, "foreign-host", 400)
        self.send_reset(changed, "invalid", 400)
        self.sql("""INSERT INTO account_user(id,login,email,password_hash,local_password_enabled,status)
            VALUES (gen_random_uuid(),'sso','sso@example.test','!sso',false,'active'),
            (gen_random_uuid(),'disabled','disabled@example.test','!disabled',true,'disabled')""")
        for address in (email, "sso@example.test", "disabled@example.test", "absent@example.test"):
            self.assertIsNone(self.send_reset(address))
        self.assertIsNone(self.send_reset(changed))
        payload["code"] = self.delivered(changed, "门户密码重置验证码")
        call(self.b, "POST", ACCOUNT + "/password-reset/confirm", body=payload, expect=204)
        call(self.a, "POST", ACCOUNT + "/password-reset/confirm", body=payload, expect=400)
        for port in (self.a, self.b):
            call(port, "GET", ACCOUNT + "/me", session, expect=401)
            call(port, "POST", ACCOUNT + "/keys", session, {"teamId": team, "name": "revoked"}, expect=401)
        call(self.b, "POST", ACCOUNT + "/login", body={"login": email, "password": password}, expect=401)
        fresh = call(self.a, "POST", ACCOUNT + "/login", body={"login": email, "password": replacement})["sessionToken"]
        self.private.add(fresh)
        call(self.b, "PUT", profile, fresh, {"phone": "+15551234567"}, expect=204)
        call(self.b, "PUT", profile, fresh, {"email": ""}, expect=204)
        self.assertIsNone(call(self.b, "GET", ACCOUNT + "/me", fresh)["email"])
        self.assertEqual("f|1", self.sql("SELECT local_password_enabled,session_epoch FROM account_user WHERE login='sso'"))
        self.assertEqual("1", self.sql("SELECT count(*) FROM account_email_verification WHERE purpose='password_reset'"))

    def check_operator(self):
        address = "operator-contact@example.test"
        self.sql("UPDATE account_user SET email='operator-contact@example.test' WHERE login='fixture-operator'")
        read = "SELECT password_hash,session_epoch FROM operator_account WHERE login='fixture-operator'"
        original = self.sql(read)
        self.send_reset(address)
        password = secrets.token_urlsafe(22)
        self.private.add(password)
        call(self.b, "POST", ACCOUNT + "/password-reset/confirm", body={"email": address,
             "code": self.delivered(address, "门户密码重置验证码"), "newPassword": password}, expect=204)
        self.assertEqual(original, self.sql(read))
        call(self.b, "GET", SETTINGS, self.admin)
        call(self.a, "POST", "/admin/v1/api/auth/login", body={"login": "fixture-operator", "password": password}, expect=401)

    def test_portal_identity_and_challenge(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            smtp = socketserver.ThreadingTCPServer((HOST, 0), Mailbox)
            self.received = smtp.received = Queue()
            start(stack, smtp)
            verifier = ThreadingHTTPServer((HOST, 0), Siteverify)
            tls = configure_tls(verifier, root)
            verifier.socket = verifier.context.wrap_socket(verifier.socket, server_side=True)
            verifier.secret = secrets.token_urlsafe(30)
            self.private = {verifier.secret}
            start(stack, verifier)
            db, container, cli = stack.enter_context(postgres())
            self.sql = lambda statement: cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                                             "-U", "postgres", "-d", "llm_gateway", "-c", statement)
            self.admin = secrets.token_urlsafe(32)
            env = {**db, "JAVA_TOOL_OPTIONS": tls["JAVA_TOOL_OPTIONS"], "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin,
                   "CONTROL_SIGNUP_SMTP_SECURITY": "plain", "CONTROL_SIGNUP_SMTP_HOST": HOST,
                   "CONTROL_SIGNUP_SMTP_PORT": str(smtp.server_address[1]), "CONTROL_SIGNUP_SMTP_FROM": "portal@example.test",
                   "ZOOWAY_CREDENTIAL_KEY": secrets.token_hex(32),
                   "CONTROL_TURNSTILE_SITEVERIFY_URL": f"https://{HOST}:{verifier.server_port}/turnstile/v0/siteverify"}
            pool = stack.enter_context(ExitStack())
            ports = []
            for name in ("a", "b"):
                directory = root / name
                directory.mkdir()
                ports.append(pool.enter_context(service("gateway", {**env, "ZOOWAY_INSTANCE_ID": name}, directory, real_catalog=True)))
            self.a, self.b = ports
            self.assertFalse(call(self.a, "GET", PUBLIC)["enabled"])
            call(self.b, "GET", SETTINGS, expect=401)
            saved = call(self.b, "PUT", SETTINGS, self.admin, {"enabled": True, "siteKey": "public-widget",
                         "secretKey": verifier.secret, "allowedHostnames": ["portal.example"]})
            self.assertTrue(saved["secretKeyConfigured"])
            self.assertNotIn("secretKey", saved)
            public = call(self.a, "GET", PUBLIC)
            self.assertEqual({"enabled", "siteKey", "protectSignup", "protectPasswordReset", "protectCheckin"}, set(public))
            self.check_recovery()
            self.check_operator()
            self.assertTrue(self.received.empty())
            self.assertNotIn(verifier.secret, self.sql("SELECT row_to_json(t)::text FROM system_config t WHERE config_key='turnstile'"))
            self.assertIn("settings.turnstile_updated", self.sql("SELECT action FROM operator_audit WHERE action='settings.turnstile_updated'"))
            pool.close()
            for path in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                data = path.read_bytes()
                self.assertFalse(any(value.encode() in data for value in self.private), "Plaintext credential in " + path.name)


if __name__ == "__main__":
    unittest.main()
