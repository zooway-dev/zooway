"""Public OAuth login through packaged Gateway and Control, two local TLS providers and PostgreSQL 15."""
import base64
import hashlib
import http.client
import json
import secrets
import socket
import ssl
import threading
import unittest
from contextlib import ExitStack, closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlsplit

from accounts_smoke import call, fixture_operator, postgres
from chat_chain_smoke import HOST, service, service_directory
from cloud_directory_smoke import ADMIN, ME, PORTAL, PROVIDERS, redirect_uri, tls_settings
from page_api import page_reply
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection

HOSTS = ("github.com", "api.github.com", "connect.linux.do")
AUTH = {"github": ("github.com", "/login/oauth/authorize"), "linuxdo": ("connect.linux.do", "/oauth2/authorize")}
REFERRALS = "/portal/v1/api/billing/referrals"
CLIENT_ID = "social-smoke"


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def serve(self):
        target = urlsplit(self.path)
        host = self.headers["Host"]
        preset = "linuxdo" if host == "connect.linux.do" else "github"
        state = self.server
        try:
            if (host, target.path) == AUTH[preset] and self.command == "GET":
                grant = {k: v[0] for k, v in parse_qs(target.query, strict_parsing=True).items()}
                assert grant["response_type"] == "code" and grant["client_id"] == CLIENT_ID
                assert grant["redirect_uri"] == redirect_uri(PORTAL) and grant["code_challenge_method"] == "S256"
                if preset == "github":
                    assert grant["scope"] == "read:user user:email"
                code = secrets.token_urlsafe(32)
                state.private.update((code, grant["state"]))
                state.codes[code] = (preset, grant["code_challenge"])
                self.send_response(302)
                self.send_header("Location", grant["redirect_uri"] + "?" + urlencode({"code": code, "state": grant["state"]}))
                self.end_headers()
                return
            if (host, target.path) in (("github.com", "/login/oauth/access_token"), ("connect.linux.do", "/oauth2/token")):
                assert self.command == "POST" and self.headers.get_content_type() == "application/x-www-form-urlencoded"
                fields = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode(), strict_parsing=True)
                verifier = fields["code_verifier"][0]
                challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
                assert state.codes.pop(fields["code"][0]) == (preset, challenge)
                assert fields["redirect_uri"] == [redirect_uri(PORTAL)]
                if preset == "linuxdo":
                    basic = base64.b64encode((CLIENT_ID + ":" + state.secrets[preset]).encode()).decode()
                    assert self.headers["Authorization"] == "Basic " + basic
                    assert "client_secret" not in fields and fields["grant_type"] == ["authorization_code"]
                else:
                    assert fields["client_id"] == [CLIENT_ID] and fields["client_secret"] == [state.secrets[preset]]
                state.verifiers.add(verifier)
                self.reply(200, {"access_token": state.tokens[preset], "token_type": "bearer"})
                return
            assert self.command == "GET" and self.headers["Authorization"] == "Bearer " + state.tokens[preset]
            if (host, target.path) == ("api.github.com", "/user"):
                result = {"id": 71233, "login": state.github_login, "email": "unverified@example.org"}
            elif (host, target.path) == ("api.github.com", "/user/emails"):
                assert self.headers["Accept"] == "application/vnd.github+json"
                result = [{"email": "other@example.org", "verified": True, "primary": False},
                          {"email": "verified@example.org", "verified": True, "primary": True}]
            elif (host, target.path) == ("connect.linux.do", "/api/user"):
                result = {"id": 81422, "username": "linux-member", "name": "Linux User", "active": True,
                          "silenced": False, "trust_level": state.trust}
            else:
                raise ValueError("Unknown provider operation")
            self.reply(200, result)
        except (KeyError, AssertionError, ValueError):
            self.reply(400, {"error": "invalid_request"})

    def reply(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = serve
    do_POST = serve


@contextmanager
def mock_providers(root):
    tls, settings = tls_settings(root, HOSTS)
    with ThreadingHTTPServer((HOST, 443), Provider) as server:
        server.codes = {}
        server.verifiers = set()
        server.github_login, server.trust = "github-member", 2
        server.tokens = {k: secrets.token_urlsafe(32) for k in AUTH}
        server.secrets = {k: secrets.token_urlsafe(32) + "+&=/" for k in AUTH}
        server.private = {*server.tokens.values(), *server.secrets.values()}
        server.trusted = ssl.create_default_context(cafile=str(root / "vendor.pem"))
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server, settings
        finally:
            server.shutdown()
            thread.join()


class SocialLoginSmoke(unittest.TestCase):
    def login(self, port, providers, preset, invite=None, expect=200):
        body = {"providerId": preset, "redirectUri": redirect_uri(PORTAL), "inviteCode": invite}
        with closing(http.client.HTTPConnection(HOST, port, timeout=12)) as conn:
            conn.request("POST", PORTAL + "/oauth2/start", json.dumps(body), {"Content-Type": "application/json"})
            with conn.getresponse() as response:
                reply = page_reply(response, response.read())
                self.assertEqual(200, reply["code"], reply["message"])
                self.assertIn("no-store", response.getheader("Cache-Control", ""))
                cookie = response.getheader("Set-Cookie", "")
                self.assertTrue(all(flag in cookie for flag in ("__Host-", "Secure", "HttpOnly", "SameSite=Lax")))
                loc = urlsplit(reply["data"]["authorizationUrl"])
        self.assertEqual(("https", *AUTH[preset]), (loc.scheme, loc.netloc, loc.path))
        with socket.create_connection((HOST, 443), timeout=8) as raw, providers.trusted.wrap_socket(
                raw, server_hostname=loc.hostname) as tls, closing(http.client.HTTPSConnection(loc.hostname)) as conn:
            conn.sock = tls
            conn.request("GET", loc.path + "?" + loc.query)
            with conn.getresponse() as response:
                self.assertEqual(302, response.status)
                back = urlsplit(response.getheader("Location"))
                self.assertEqual(redirect_uri(PORTAL), back._replace(query="").geturl())
                fields = {k: v[0] for k, v in parse_qs(back.query, strict_parsing=True).items()}
        fields["providerId"] = preset
        cookie = cookie.split(";", 1)[0]
        headers = {"Cookie": cookie}
        providers.private.add(cookie.split("=", 1)[1])
        call(port, "POST", PORTAL + "/oauth2/callback", body=fields, expect=401)
        result = call(port, "POST", PORTAL + "/oauth2/callback", body=fields, headers=headers, expect=expect)
        call(port, "POST", PORTAL + "/oauth2/callback", body=fields, headers=headers, expect=401)
        if expect != 200:
            return None
        token = result["sessionToken"]
        self.assertTrue(token.startswith("lgs_"))
        providers.private.add(token)
        return token

    def test_signup_and_return(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            providers, tls = stack.enter_context(mock_providers(root))
            db, container, cli = stack.enter_context(postgres())
            admin, internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            services = stack.enter_context(ExitStack())
            env = {**db, **tls, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal,
                   "CONTROL_CATALOG_SERVICE_TOKEN": internal, "ZOOWAY_LOG_REPORT_TOKEN": internal,
                   "ZOOWAY_CREDENTIAL_KEY": secrets.token_hex(32), "LOGGING_LEVEL_ORG_APACHE_HC_CLIENT5_HTTP": "DEBUG"}
            for name in ("control", "gateway"):
                (root / name).mkdir()
            control = services.enter_context(service("control", env, root / "control", real_catalog=True))
            gw = services.enter_context(service("gateway", {**control_connection(control, internal),
                                        "DEEPSEEK_BASE_URL": f"http://{HOST}:1", "DEEPSEEK_API_KEY": secrets.token_urlsafe(24),
                                        "ZOOWAY_LOG_REPORT_TOKEN": internal}, root / "gateway", real_catalog=True))
            fixture_operator(control, admin)
            for preset in AUTH:
                path = PROVIDERS + preset
                metadata = {"kind": "oauth2", "preset": preset, "name": preset, "enabled": True, "portalEnabled": True}
                call(gw, "PUT", path, admin, {**metadata, "adminEnabled": True}, expect=400)
                call(gw, "PUT", path, admin, metadata)
                cfg = {"clientId": CLIENT_ID, "portalRedirectUris": [redirect_uri(PORTAL)]}
                if preset == "linuxdo":
                    cfg["minTrustLevel"] = 2
                call(gw, "PUT", path + "/configuration", admin,
                     {"clientSecret": providers.secrets[preset], "jitProvision": True, "config": cfg})
                saved = call(gw, "GET", path, admin)
                self.assertEqual("managed", saved["credentialMode"])
                self.assertFalse(providers.secrets[preset] in json.dumps(saved))
                self.assertNotIn("clientSecret", saved)
            self.assertEqual(set(AUTH), {r["preset"] for r in call(gw, "GET", PORTAL + "/providers")})
            self.assertFalse(call(gw, "GET", ADMIN + "/providers"))
            defaults = "/admin/v1/api/accounts/teams/default-personal-models"
            wait_for(lambda: call(gw, "GET", defaults, admin),
                     lambda data: any(c["publicModel"] == "deepseek-flash" and c["eligible"]
                                      for c in data["candidates"]), "eligible personal model", interval=.2)
            call(gw, "PUT", defaults, admin, {"defaultPersonalModels": ["deepseek-flash"]})
            github = self.login(gw, providers, "github")
            me = call(gw, "GET", ME, github)
            self.assertEqual("verified@example.org", me["email"])
            code = call(gw, "GET", REFERRALS, github)["inviteCode"]
            providers.trust = 1
            self.login(gw, providers, "linuxdo", code, expect=403)
            providers.trust = 2
            linux = self.login(gw, providers, "linuxdo", code)
            member = call(gw, "GET", ME, linux)
            self.assertTrue(member["id"] != me["id"])
            self.assertEqual(1, call(gw, "GET", REFERRALS, github)["invitedCount"])
            call(gw, "PUT", defaults, admin, {"defaultPersonalModels": []})
            providers.github_login = "github-renamed"
            for preset, original in (("github", me), ("linuxdo", member)):
                repeated = self.login(gw, providers, preset, "ignored-after-signup")
                profile = call(gw, "GET", ME, repeated)
                self.assertEqual(original["id"], profile["id"])
                self.assertEqual(1, len(profile["teams"]))
                team, = profile["teams"]
                self.assertTrue(team["personal"])
                self.assertEqual(["deepseek-flash"], original["teams"][0]["models"])
                self.assertEqual(original["teams"][0]["models"], team["models"])
                self.assertEqual((original["teams"][0]["id"], "PREPAID", True), (team["id"], team["billingMode"], team["teamAdmin"]))
                wallet = call(gw, "GET", f"/portal/v1/api/account/teams/{team['id']}/wallet", repeated)
                self.assertEqual("CNY", wallet["currency"])
                call(gw, "POST", ADMIN + "/oauth2/start", body={"providerId": preset, "redirectUri": redirect_uri(ADMIN)}, expect=401)
            services.close()
            for table in ("external_identity_provider", "external_identity", "external_auth_state", "account_session", "operator_audit"):
                data = cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                           "-d", "llm_gateway", "-c", f"SELECT to_jsonb(t) FROM {table} t")
                self.assertFalse(any(v in data for v in providers.private), "Plaintext OAuth credential in " + table)
            for path in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                data = path.read_text(encoding="utf-8", errors="replace")
                self.assertFalse(any(v in data for v in providers.private | providers.verifiers), "Plaintext OAuth credential in " + path.name)


if __name__ == "__main__":
    unittest.main()
