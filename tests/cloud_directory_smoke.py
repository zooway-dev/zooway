"""Sync and sign in through three corporate providers, two packaged Gateway/Control pairs and PostgreSQL 15."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import threading
import unittest
import uuid
from contextlib import ExitStack, closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlencode, urlsplit

from accounts_smoke import call, fixture_operator, postgres, provision_operator
from chat_chain_smoke import HOST, service, service_directory
from enterprise_login_smoke import ADMIN, PORTAL, jdk
from page_api import page_reply
from runtime_catalog_fixture import control_connection


HOSTS = ("accounts.feishu.cn", "open.feishu.cn", "api.dingtalk.com", "oapi.dingtalk.com", "qyapi.weixin.qq.com",
         "login.dingtalk.com", "login.work.weixin.qq.com")
AUTHORIZE = {"feishu": ("accounts.feishu.cn", "/open-apis/authen/v1/authorize"),
             "dingtalk": ("login.dingtalk.com", "/oauth2/auth"),
             "wecom": ("login.work.weixin.qq.com", "/wwlogin/sso/login")}
TOKEN_POST = {"/oauth/v3/token", "/open-apis/auth/v3/tenant_access_token/internal",
              "/open-apis/authen/v2/oauth/token", "/v1.0/oauth2/userAccessToken", "/v1.0/oauth2/accessToken"}
APP_IDS = {"feishu": "cli_smoke", "dingtalk": "ding-smoke", "wecom": "wc-smoke"}
SOURCES = "/admin/v1/api/accounts/directory-sources/"
PROVIDERS = "/admin/v1/api/accounts/identity-providers/"
ME = "/portal/v1/api/account/me"
KINDS = ("feishu", "dingtalk", "wecom")
SUBJECT_PREFIX = {"feishu": "ou_", "dingtalk": "dt-", "wecom": "wc-"}


def redirect_uri(audience):
    return "https://gateway.example.test/" + ("admin" if audience == ADMIN else "portal") + "/auth/callback"


def tls_settings(root, hosts_for_cert=HOSTS):
    openssl = shutil.which("openssl")
    if not openssl and os.name == "nt" and shutil.which("git"):
        openssl = str(Path(shutil.which("git")).resolve().parents[1] / "mingw64/bin/openssl.exe")
    cert, key, trust, hosts = (root / name for name in ("vendor.pem", "vendor.key", "trust.p12", "jvm-hosts"))
    names = ",".join("DNS:" + host for host in hosts_for_cert)
    subprocess.run([openssl or "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=directory-fixture", "-addext", "subjectAltName=" + names,
                    "-keyout", key, "-out", cert], check=True, capture_output=True)
    subprocess.run([jdk("keytool"), "-importcert", "-noprompt", "-alias", "directory-fixture", "-file", cert,
                    "-keystore", trust, "-storepass", "changeit"], check=True, capture_output=True)
    hosts.write_text("127.0.0.1 localhost " + " ".join(hosts_for_cert) + "\n::1 localhost\n", encoding="ascii")
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert, key)
    return tls, {"JAVA_TOOL_OPTIONS": f'-Djdk.net.hosts.file="{hosts}" -Djavax.net.ssl.trustStore="{trust}" '
                                      '-Djavax.net.ssl.trustStorePassword=changeit',
                 "ZOOWAY_IDP_ALLOWED_ORIGINS": ",".join("https://" + host for host in hosts_for_cert),
                 "ZOOWAY_IDP_PRIVATE_ADDRESSES": "127.0.0.1"}


class VendorApis:
    def __init__(self):
        self.secrets = {kind: secrets.token_urlsafe(32) for kind in KINDS}
        self.tokens = {kind: secrets.token_urlsafe(32) for kind in KINDS}
        self.stage = dict.fromkeys(KINDS, "initial")
        self.calls = set()
        self.wecom_extra_grants = True
        self.wecom_branch_visible = True
        self.wecom_hidden_returned = False
        self.codes = {}
        self.user_tokens = {}
        self.ding_unions = {}
        self.private_values = set()

    def credential(self):
        value = secrets.token_urlsafe(32)
        self.private_values.add(value)
        return value

    def authorize(self, kind, query, headers):
        person = headers["X-Fixture-Employee"]
        if not person or query["redirect_uri"] not in (redirect_uri(ADMIN), redirect_uri(PORTAL)) or not query["state"]:
            raise ValueError("Invalid browser authorization")
        app = APP_IDS[kind]
        if kind == "wecom":
            if (query.get("login_type"), query.get("appid"), query.get("agentid")) != ("CorpApp", app, "101"):
                raise ValueError("Incorrect corporate application")
        elif (query.get("response_type"), query.get("client_id")) != ("code", app):
            raise ValueError("Incorrect authorization code request")
        if kind == "feishu" and (query.get("code_challenge_method") != "S256" or not query.get("code_challenge")):
            raise ValueError("Missing S256 challenge")
        if kind == "dingtalk" and (query.get("prompt") != "consent" or set(query.get("scope", "").split()) != {"openid", "corpid"}):
            raise ValueError("Missing corporate identity scope")
        code = self.credential()
        self.codes[code] = (kind, person, query["redirect_uri"], query.get("code_challenge"))
        field = "authCode" if kind == "dingtalk" else "code"
        return query["redirect_uri"] + "?" + urlencode({field: code, "state": query["state"]})

    def exchange(self, kind, code):
        value = self.codes.pop(code, None)
        if not value or value[0] != kind:
            raise ValueError("Unknown or already exchanged code")
        return value[1:]

    def roles(self, kind, child=False):
        moved = self.stage[kind] == "changed"
        if child:
            return ["stays"] if moved else []
        names = ["stays", "leaves", "pending"]
        if kind == "dingtalk":
            names.append("corp-account")
        if not moved or kind == "wecom" and self.wecom_hidden_returned:
            names.append("hidden")
        elif kind == "dingtalk":
            names.remove("leaves")  # DingTalk exposes departure separately in the Smart HR roster.
        if moved and (kind != "wecom" or self.wecom_branch_visible):
            names.remove("stays")
        return names

    def feishu(self, host, path, query, body, headers):
        token = self.tokens["feishu"]
        if host == HOSTS[0] and path == "/oauth/v3/token":
            if body != {"grant_type": "client_credentials", "client_id": "cli_smoke", "client_secret": self.secrets["feishu"]}:
                raise ValueError("Incorrect Feishu credential request")
            return {"code": 0, "access_token": token, "expires_in": 7200, "token_type": "Bearer"}
        if host == HOSTS[1] and path == "/open-apis/auth/v3/tenant_access_token/internal":
            if body != {"app_id": APP_IDS["feishu"], "app_secret": self.secrets["feishu"]}:
                raise ValueError("Incorrect corporate app test")
            return {"code": 0, "tenant_access_token": token, "expire": 7200}
        if host == HOSTS[1] and path == "/open-apis/authen/v2/oauth/token":
            person, redirect, challenge = self.exchange("feishu", body["code"])
            verifier = body["code_verifier"]
            verified = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode("ascii")
            if (body["client_id"], body["client_secret"], body["grant_type"], body["redirect_uri"], verified) != (
                    APP_IDS["feishu"], self.secrets["feishu"], "authorization_code", redirect, challenge):
                raise ValueError("Incorrect Feishu user token exchange")
            user_token = self.credential()
            self.user_tokens[user_token] = person
            return {"code": 0, "access_token": user_token, "token_type": "Bearer", "expires_in": 7200}
        if host == HOSTS[1] and path == "/open-apis/authen/v1/user_info":
            person = self.user_tokens[headers["Authorization"].removeprefix("Bearer ")]
            if person == "permission":
                return {"code": 99991672, "msg": token}
            return {"code": 0, "data": {"open_id": "ou_" + ("hidden" if person == "outside" else person), "name": person,
                    "tenant_key": "other-tenant" if person == "outside" else "fs-tenant"}}
        if host != HOSTS[1] or headers.get("Authorization") != "Bearer " + token:
            raise ValueError("Incorrect Feishu resource credential")
        if self.stage["feishu"] == "denied":
            return {"code": 40004, "msg": token}  # Deliberately unsafe vendor message must stay out of storage and logs.
        dept = "od-smoke"
        if path.endswith("/departments/" + dept):
            return {"code": 0, "data": {"department": {"open_department_id": dept, "parent_department_id": "0",
                    "name": "Feishu team", "status": {"is_deleted": False}}}}
        if path.endswith("/children"):
            child = {"open_department_id": "od-branch", "parent_department_id": dept,
                     "name": "Feishu branch", "status": {"is_deleted": False}}
            data = {"has_more": False}
            if path.endswith(dept + "/children"):
                data["items"] = [child]
            return {"code": 0, "data": data}
        if path.endswith("/users/find_by_department") and query.get("department_id") in (dept, "od-branch"):
            listed = query["department_id"]
            rows = []
            for name in self.roles("feishu", listed == "od-branch"):
                status = {"is_resigned": self.stage["feishu"] == "changed" and name == "leaves", "is_frozen": False,
                          "is_activated": name != "pending", "is_unjoin": name == "pending", "is_exited": False}
                rows.append({"open_id": "ou_" + name, "name": name, "department_ids": [listed], "status": status,
                             "email": "", "enterprise_email": name + "@feishu.example"})
            return {"code": 0, "data": {"has_more": False, "items": rows or None}}
        raise ValueError("Unexpected Feishu resource")

    def dingtalk(self, host, path, query, body, headers):
        token = self.tokens["dingtalk"]
        if host == HOSTS[2] and path == "/v1.0/oauth2/userAccessToken":
            person, _, _ = self.exchange("dingtalk", body["code"])
            if (body["clientId"], body["clientSecret"], body["grantType"]) != (
                    APP_IDS["dingtalk"], self.secrets["dingtalk"], "authorization_code"):
                raise ValueError("Incorrect DingTalk user token exchange")
            user_token = self.credential()
            self.user_tokens[user_token] = "hidden" if person == "outside" else person
            return {"accessToken": user_token, "expireIn": 7200, "corpId": "other-corp" if person == "outside" else "dt-corp"}
        if host == HOSTS[2] and path == "/v1.0/contact/users/me":
            person = self.user_tokens[headers["x-acs-dingtalk-access-token"]]
            union = "union-" + person
            self.ding_unions[union] = person
            return {"unionId": union, "openId": "other-space-" + person, "nick": person}
        if host == HOSTS[2] and path == "/v1.0/oauth2/accessToken":
            if body != {"appKey": "ding-smoke", "appSecret": self.secrets["dingtalk"]}:
                raise ValueError("Incorrect DingTalk credential request")
            return {"accessToken": token, "expireIn": 7200}
        if host == HOSTS[2] and path == "/v1.0/hrm/employees/dismissions" and headers.get("x-acs-dingtalk-access-token") == token:
            return {"hasMore": False, "userIdList": ["dt-leaves"]} if self.stage["dingtalk"] == "changed" else {"hasMore": False}
        if host != HOSTS[3] or query.get("access_token") != token:
            raise ValueError("Incorrect DingTalk resource credential")
        if path == "/topapi/user/getbyunionid":
            person = self.ding_unions[body["unionid"]]
            if person == "permission":
                return {"errcode": 60011, "errmsg": token}
            return {"errcode": 0, "result": {"contact_type": 1 if person == "external-contact" else 0,
                                             "userid": "dt-" + ("hidden" if person == "external-contact" else person)}}
        if self.stage["dingtalk"] == "denied":
            return {"errcode": 60011, "errmsg": token}
        if path == "/auth/scopes":
            return {"errcode": 0, "auth_org_scopes": {"authed_dept": [1]}}
        if path == "/topapi/v2/department/get":
            return {"errcode": 0, "result": {"dept_id": 1, "name": "DingTalk team"}}
        if path == "/topapi/v2/department/listsub":
            child = {"dept_id": 10, "parent_id": 1, "name": "DingTalk branch"}
            return {"errcode": 0, "result": [child] if body["dept_id"] == 1 else []}
        if path == "/topapi/v2/user/list":
            listed = body["dept_id"]
            rows = [{"userid": "dt-" + name, "name": name, "active": name != "pending", "dept_id_list": [listed],
                     "disable_status": name == "corp-account" and self.stage["dingtalk"] == "changed"}
                    for name in self.roles("dingtalk", listed == 10)]
            return {"errcode": 0, "result": {"list": rows, "has_more": False}}
        raise ValueError("Unexpected DingTalk resource")

    def wecom(self, path, query):
        token = self.tokens["wecom"]
        if path == "/cgi-bin/gettoken":
            if query.get("corpid") != "wc-smoke" or query.get("corpsecret") != self.secrets["wecom"]:
                raise ValueError("Incorrect WeCom credential request")
            return {"errcode": 0, "access_token": token, "expires_in": 7200}
        if query.get("access_token") != token:
            raise ValueError("Incorrect WeCom resource credential")
        if path == "/cgi-bin/auth/getuserinfo":
            person, _, _ = self.exchange("wecom", query["code"])
            if person == "outside":
                return {"errcode": 0, "openid": "wc-hidden"}
            if person == "permission":
                return {"errcode": 60011, "errmsg": token}
            return {"errcode": 0, "userid": "WC-" + person}
        if self.stage["wecom"] == "denied":
            return {"errcode": 60011, "errmsg": token}
        if path == "/cgi-bin/agent/get":
            app = {"errcode": 0, "agentid": 101, "close": 0, "allow_partys": {"partyid": [1]}}
            if self.wecom_extra_grants:
                app.update(allow_userinfos={"user": [{"userid": "WC-extra"}]}, allow_tags={"tagid": [21]})
            return app
        if path == "/cgi-bin/department/simplelist":
            departments = [{"id": 1, "parentid": 0}]
            if self.wecom_branch_visible:
                departments.append({"id": 10, "parentid": 1})
            return {"errcode": 0, "department_id": departments}
        if path == "/cgi-bin/department/get":
            dept = int(query["id"])
            return {"errcode": 0, "department": {"id": dept, "parentid": 0 if dept == 1 else 1, "name": f"WeCom {dept}"}}
        if path == "/cgi-bin/user/list":
            rows = []
            listed = int(query["department_id"])
            for name in self.roles("wecom", listed == 10):
                disabled = self.stage["wecom"] == "changed" and name == "leaves"
                departments = [listed, 999] if name == "hidden" and self.stage["wecom"] == "incomplete-tree" else [listed]
                rows.append({"userid": "WC-" + name, "name": name, "department": departments, "main_department": listed,
                             "status": 4 if name == "pending" else 2 if disabled else 1,
                             "biz_mail": name + "@wecom.example"})
            return {"errcode": 0, "userlist": rows}
        raise ValueError("Unexpected WeCom resource")

    def request(self, host, path, query, body, headers):
        self.calls.add((host, path))
        if host in HOSTS[:2]:
            return self.feishu(host, path, query, body, headers)
        if host in HOSTS[2:4]:
            return self.dingtalk(host, path, query, body, headers)
        if host == HOSTS[4]:
            return self.wecom(path, query)
        raise ValueError("Unexpected hostname")


class VendorHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # URLs on the WeCom and legacy DingTalk endpoints can carry machine credentials.

    def serve(self):
        route = urlsplit(self.path)
        query = {key: value[0] for key, value in parse_qs(route.query).items()}
        length = int(self.headers.get("Content-Length", "0"))
        host = self.headers["Host"].split(":")[0]
        try:
            expected = "POST" if route.path in TOKEN_POST or route.path.startswith("/topapi/") else "GET"
            if self.command != expected:
                raise ValueError("Incorrect vendor HTTP method")
            vendor = next((kind for kind, target in AUTHORIZE.items() if target == (host, route.path)), None)
            if vendor and self.command == "GET":
                self.server.apis.calls.add((host, route.path))
                destination = self.server.apis.authorize(vendor, query, self.headers)
                self.send_response(302)
                self.send_header("Location", destination)
                self.end_headers()
                return
            body = json.loads(self.rfile.read(length)) if length else {}
            reply = self.server.apis.request(host, route.path, query, body, self.headers)
            status = 200
        except (ValueError, KeyError):
            reply, status = {"error": "Directory fixture request mismatch"}, 400
        data = json.dumps(reply).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = serve
    do_POST = serve


@contextmanager
def mock_vendors(root):
    tls, settings = tls_settings(root)
    with ThreadingHTTPServer((HOST, 443), VendorHandler) as server:
        server.apis = VendorApis()
        server.apis.browser_trust = ssl.create_default_context(cafile=str(root / "vendor.pem"))
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.apis, settings
        finally:
            server.shutdown()
            thread.join()


class CloudDirectorySmoke(unittest.TestCase):
    def browser_approval(self, kind, link, name, audience, vendors):
        target = urlsplit(link)
        self.assertEqual(("https", *AUTHORIZE[kind]), (target.scheme, target.netloc, target.path))
        # The browser's mock login travels to the local fixture, with the vendor's real host/SNI and a trusted DNS SAN.
        with socket.create_connection((HOST, 443), timeout=7) as raw, vendors.browser_trust.wrap_socket(
                raw, server_hostname=target.hostname) as sock, closing(http.client.HTTPSConnection(target.hostname)) as conn:
            conn.sock = sock
            conn.request("GET", target.path + "?" + target.query, headers={"X-Fixture-Employee": name})
            with conn.getresponse() as response:
                self.assertEqual(302, response.status)
                callback = urlsplit(response.getheader("Location"))
                response.read()
        self.assertEqual(redirect_uri(audience), callback._replace(query="").geturl())
        fields = parse_qs(callback.query, strict_parsing=True)
        code_field = "authCode" if kind == "dingtalk" else "code"
        return {"providerId": kind, "state": fields["state"][0], "code": fields[code_field][0]}

    def challenge(self, start_port, kind, name, audience, vendors):
        request = {"providerId": kind, "redirectUri": redirect_uri(audience)}
        with closing(http.client.HTTPConnection(HOST, start_port, timeout=12)) as conn:
            conn.request("POST", audience + "/oauth2/start", json.dumps(request), {"Content-Type": "application/json"})
            with conn.getresponse() as response:
                reply = page_reply(response, response.read())
                self.assertEqual(200, reply["code"], reply["message"])
                self.assertIn("no-store", response.getheader("Cache-Control", ""))
                cookie = response.getheader("Set-Cookie", "")
                role = "admin" if audience == ADMIN else "portal"
                self.assertTrue(cookie.startswith("__Host-llmgw-oidc-" + role + "="))
                self.assertTrue(all(flag in cookie for flag in ("Secure", "HttpOnly", "SameSite=Lax", "Path=/")))
                link = reply["data"]["authorizationUrl"]
        body = self.browser_approval(kind, link, name, audience, vendors)
        cookie = cookie.split(";", 1)[0]
        vendors.private_values.update((body["code"], body["state"], cookie.split("=", 1)[1]))
        return body, {"Cookie": cookie}

    def sign_in(self, a, b, kind, name, vendors, audience=PORTAL, expect=200, check_binding=False):
        body, cookie = self.challenge(a, kind, name, audience, vendors)
        path = audience + "/oauth2/callback"
        if check_binding:
            call(b, "POST", path, body=body, expect=401)
            call(b, "POST", path, body=body, headers={"Cookie": cookie["Cookie"] + "x"}, expect=401)
            self.assertIn(body["code"], vendors.codes)
        with closing(http.client.HTTPConnection(HOST, b, timeout=12)) as conn:
            conn.request("POST", path, json.dumps(body), {**cookie, "Content-Type": "application/json"})
            with conn.getresponse() as response:
                reply = page_reply(response, response.read())
                self.assertEqual(expect, reply["code"], reply["message"])
                if expect != 200:
                    return None
                self.assertIn("no-store", response.getheader("Cache-Control", ""))
        token = reply["data"]["sessionToken"]
        self.assertTrue(token.startswith("lgo_" if audience == ADMIN else "lgs_"))
        vendors.private_values.add(token)
        if check_binding:
            call(a, "POST", path, body=body, headers=cookie, expect=401)
        return token

    def test_two_gateways_sync_three_cloud_directories(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            vendors, tls = stack.enter_context(mock_vendors(root))
            db, container, cli = stack.enter_context(postgres())
            admin, internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            machine = {"ZOOWAY_IDP_SECRET_" + kind.upper(): value for kind, value in vendors.secrets.items()}
            env = {**db, **tls, **machine, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal,
                   "CONTROL_CATALOG_SERVICE_TOKEN": internal, "ZOOWAY_LOG_REPORT_TOKEN": internal,
                   "LOGGING_LEVEL_ORG_APACHE_HC_CLIENT5_HTTP": "DEBUG"}
            services = stack.enter_context(ExitStack())

            def launch(role, label, values):
                folder = root / (role + "-" + label)
                folder.mkdir()
                return services.enter_context(service(role, {**values, "ZOOWAY_INSTANCE_ID": folder.name,
                            "ZOOWAY_LOG_DIR": str(folder / "jsonl")}, folder, real_catalog=True))

            def pair(label):
                ctrl = launch("control", label, env)
                gw = launch("gateway", label, {**control_connection(ctrl, internal), "ZOOWAY_LOG_REPORT_TOKEN": internal})
                return gw, ctrl

            a, control = pair("a")
            b, _ = pair("b")
            fixture_operator(control, admin)
            auditor = provision_operator(a, admin, "cloud-auditor", ["audit"])["sessionToken"]

            def query(sql):
                return cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)

            for kind in KINDS:
                with self.subTest(kind=kind):
                    self.exercise(kind, a, b, admin, auditor, vendors, query)
            services.close()  # Flush all four JVMs' text and JSONL logs before checking for credential leaks.
            self.assertEqual(set(HOSTS), {host for host, _ in vendors.calls})
            sensitive = {*vendors.secrets.values(), *vendors.tokens.values(), *vendors.private_values}
            for table in ("external_identity_provider", "external_identity", "directory_sync_source", "directory_sync_object",
                          "directory_sync_run", "external_auth_state", "operator_session", "account_session", "operator_audit"):
                stored = query(f"SELECT to_jsonb(t) FROM {table} t")
                self.assertFalse(any(value in stored for value in sensitive), "Directory credential in " + table)
            for path in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                content = path.read_text(encoding="utf-8", errors="replace")
                self.assertFalse(any(value in content for value in sensitive), "Directory credential in " + path.name)

    def exercise(self, kind, a, b, admin, auditor, vendors, query):
        configs = {"feishu": {"appId": "cli_smoke", "rootDepartmentId": "od-smoke"},
                   "dingtalk": {"appId": "ding-smoke", "readDismissions": True},
                   "wecom": {"corpId": "wc-smoke", "agentId": "101", "mappedDepartmentIds": ["1", "10"]}}
        src = SOURCES + kind
        secret = "ZOOWAY_IDP_SECRET_" + kind.upper()
        call(a, "PUT", PROVIDERS + kind, admin, {"kind": "oauth2", "preset": kind, "name": kind, "enabled": True,
                                                 "portalEnabled": True, "adminEnabled": True})
        login_config = {"feishu": {"appId": APP_IDS[kind], "tenantKey": "fs-tenant"},
                        "dingtalk": {"appId": APP_IDS[kind], "corpId": "dt-corp"},
                        "wecom": {"corpId": APP_IDS[kind], "agentId": "101"}}[kind]
        login_config.update(portalRedirectUris=[redirect_uri(PORTAL)], adminRedirectUris=[redirect_uri(ADMIN)])
        call(a, "PUT", PROVIDERS + kind + "/configuration", admin,
             {"secretEnv": secret, "jitProvision": False, "config": login_config})
        call(b, "POST", PROVIDERS + kind + "/test", admin, {})
        for audience in (PORTAL, ADMIN):
            choices = call(b, "GET", audience + "/providers")
            self.assertIn({"id": kind, "name": kind, "kind": "oauth2", "preset": kind}, choices)
        call(a, "PUT", src, admin, {"kind": kind, "identityProviderId": kind, "enabled": True, "authoritativeForDisable": True,
             "maxDisableRatio": 1, "maxDisableMinCount": 50, "secretEnv": secret, "config": configs[kind]})
        # This smoke drives the manual API; preserve the real lease and suppress a coincident 30-second scheduled poll.
        query(f"UPDATE directory_sync_source SET next_run_at=now()+interval '1 day' WHERE id='{kind}'")
        call(b, "POST", src + "/runs", auditor, {"dryRun": False}, expect=403)
        result = call(b, "POST", src + "/runs", admin, {"dryRun": False})
        self.assertEqual("succeeded", result["status"])
        self.assertEqual(1, result["stats"]["unactivated"])
        people = dict(line.split("|") for line in query(
            f"SELECT external_subject,user_id FROM external_identity WHERE provider_id='{kind}' AND NOT deleted").splitlines())
        prefix = SUBJECT_PREFIX[kind]
        expected = {"stays", "leaves", "hidden"}
        if kind == "dingtalk":
            expected.add("corp-account")
        self.assertEqual({prefix + name for name in expected}, set(people))
        self.assertEqual(str(len(expected)), query(f"SELECT count(*) FROM directory_sync_object WHERE source_id='{kind}' AND object_type='user' AND NOT deleted"))
        teams = dict(line.split("|") for line in query(
            f"SELECT external_id,local_id FROM directory_sync_object WHERE source_id='{kind}' AND object_type='group' AND NOT deleted").splitlines())
        team = uuid.UUID(teams["od-smoke" if kind == "feishu" else "1"])
        branch = uuid.UUID(teams["od-branch" if kind == "feishu" else "10"])
        manager = uuid.UUID(people[prefix + "stays"])
        if kind in ("feishu", "wecom"):
            self.assertEqual(f"stays@{kind}.example", query(f"SELECT email FROM account_user WHERE id='{manager}'"))
        membership = f"/admin/v1/api/accounts/teams/{team}/members/{manager}"
        call(a, "PUT", membership, admin, expect=204)
        call(a, "PUT", membership, admin, {"teamAdmin": True}, expect=204)
        leave, hidden = people[prefix + "leaves"], people[prefix + "hidden"]
        disabled = [leave] if kind != "dingtalk" else [leave, people["dt-corp-account"]]
        tokens, keys = {}, {}
        for name in (["leaves", "hidden", "corp-account"] if kind == "dingtalk" else ["leaves", "hidden"]):
            uid = people[prefix + name]
            token = self.sign_in(a, b, kind, name, vendors, check_binding=(name == "leaves"))
            self.assertEqual(uid, call(a, "GET", ME, token)["id"])
            tokens[uid] = token
            keys[uid] = call(b, "POST", "/portal/v1/api/account/keys", token, {"name": "cloud-directory", "teamId": str(team)}, expect=201)["id"]
        self.sign_in(a, b, kind, "outside", vendors, expect=401)
        self.sign_in(a, b, kind, "permission", vendors, expect=503)
        if kind == "dingtalk":
            self.sign_in(a, b, kind, "external-contact", vendors, expect=401)
        self.sign_in(a, b, kind, "stays", vendors, audience=ADMIN, expect=403)
        if kind == "wecom":
            self.wecom_grants(a, b, admin, auditor, vendors, query)
        vendors.stage[kind] = "denied"
        call(a, "POST", src + "/runs", admin, {"dryRun": False}, expect=503)
        self.assertEqual("failed", call(b, "GET", src + "/runs?size=1", admin)[0]["status"])
        self.assertEqual("active", query(f"SELECT status FROM account_user WHERE id='{uuid.UUID(leave)}'"))
        if kind == "wecom":
            vendors.stage[kind] = "incomplete-tree"
            call(b, "POST", src + "/runs", admin, {"dryRun": False}, expect=503)
            self.assertEqual("f", query(f"SELECT deleted FROM account_api_key WHERE id='{uuid.UUID(keys[hidden])}'"))
        vendors.stage[kind] = "changed"
        result = call(b, "POST", src + "/runs", admin, {"dryRun": False})
        self.assertEqual("succeeded", result["status"])
        self.assertEqual([prefix + "hidden"], [x["subject"] for x in result["details"]["missing_candidates"]])
        self.assertEqual(len(disabled), result["stats"]["explicitDisabled"])
        self.assertEqual(1, result["stats"]["unactivated"])
        for port in (a, b):
            for uid in disabled:
                call(port, "GET", ME, tokens[uid], expect=401)
            self.assertEqual(hidden, call(port, "GET", ME, tokens[hidden])["id"])
        outcomes = [(uid, "disabled", "t") for uid in disabled] + [(hidden, "active", "f")]
        for uid, state, deleted in outcomes:
            self.assertEqual(state, query(f"SELECT status FROM account_user WHERE id='{uuid.UUID(uid)}'"))
            self.assertEqual(deleted, query(f"SELECT deleted FROM account_api_key WHERE id='{uuid.UUID(keys[uid])}'"))
        self.assertEqual("t", query(f"SELECT team_admin FROM account_member WHERE user_id='{manager}' AND team_id='{team}' AND NOT deleted"))
        self.assertEqual("manual", query(f"SELECT source_id FROM account_member_source WHERE user_id='{manager}' AND team_id='{team}' AND NOT deleted"))
        self.assertEqual("1", query(f"SELECT count(*) FROM account_member_source WHERE user_id='{manager}' AND team_id='{branch}' AND NOT deleted"))
        if kind == "wecom":
            self.wecom_branch(a, b, admin, vendors, query, team, branch, manager, keys[hidden])
        self.sign_in(b, a, kind, "leaves", vendors, expect=403)
        call(a, "POST", "/admin/v1/api/accounts/operators/import?dryRun=false", admin, {"items": [{
            "login": kind + "-auditor", "userId": str(manager), "localPasswordEnabled": False, "permissions": ["audit"],
            "providerId": kind, "externalSubject": prefix + "stays", "adminLoginApproved": True}]})
        operator = self.sign_in(a, b, kind, "stays", vendors, audience=ADMIN)
        session = call(a, "GET", "/admin/v1/api/auth/session", operator)
        self.assertEqual((kind + "-auditor", ["audit"]), (session["login"], session["permissions"]))
        call(b, "POST", src + "/runs", operator, {"dryRun": True}, expect=403)
        print(f"{kind}: {len(expected)} bound, 1 unactivated, permission failure wrote no revocation, "
              f"{len(disabled)} explicitly disabled, 1 missing kept its key, transferred teamAdmin preserved; "
              "cross-Gateway QR and approved-only admin login verified", flush=True)

    @staticmethod
    def confirmation(preview):
        return {"dryRun": False, "forceConfirm": {key: preview[key] for key in ("runId", "configVersion", "diffDigest")}}

    def wecom_grants(self, a, b, admin, auditor, vendors, query):
        runs = SOURCES + "wecom/runs"
        sql = "SELECT to_json(observed_grants) FROM directory_sync_source WHERE id='wecom'"
        markers = sorted(["tag:21", "user:" + hashlib.sha256(b"wc-extra").hexdigest()])
        self.assertEqual(sorted(["department:1", *markers]), json.loads(query(sql)))
        vendors.wecom_extra_grants = False
        blocked = call(a, "POST", runs, admin, {"dryRun": False})
        self.assertEqual("tripped_guardrail", blocked["status"])
        preview = call(b, "POST", runs, admin, {"dryRun": True})
        self.assertEqual(markers, preview["details"]["removed_grants"])
        self.assertEqual([], preview["details"]["missing_scopes"])
        self.assertEqual([], preview["details"]["missing_candidates"])
        self.assertEqual(blocked["diffDigest"], preview["diffDigest"])
        request = self.confirmation(preview)
        call(b, "POST", runs, auditor, request, expect=403)
        vendors.stage["wecom"] = "denied"
        call(a, "POST", runs, admin, request, expect=503)
        self.assertEqual(sorted(["department:1", *markers]), json.loads(query(sql)))
        vendors.stage["wecom"] = "initial"
        applied = call(a, "POST", runs, admin, request)
        self.assertEqual("succeeded", applied["status"])
        self.assertEqual(preview["runId"], applied["details"]["confirmedPreview"])
        self.assertEqual(applied["runId"], call(b, "GET", runs + "/" + preview["runId"], admin)["details"]["confirmedBy"])
        self.assertEqual(["department:1"], json.loads(query(sql)))
        call(b, "POST", runs, admin, request, expect=409)
        ordinary = call(b, "POST", runs, admin, {"dryRun": False})
        self.assertEqual(("succeeded", []), (ordinary["status"], ordinary["details"]["removed_grants"]))

    def wecom_branch(self, a, b, admin, vendors, query, team, branch, manager, hidden_key):
        runs = SOURCES + "wecom/runs"
        branch_grant = f"SELECT count(*) FROM account_member_source WHERE user_id='{manager}' AND team_id='{branch}' AND NOT deleted"
        vendors.wecom_branch_visible = False
        blocked = call(b, "POST", runs, admin, {"dryRun": False})
        self.assertEqual("tripped_guardrail", blocked["status"])
        first = call(a, "POST", runs, admin, {"dryRun": True})
        self.assertEqual(["10"], first["details"]["missing_scopes"])
        self.assertEqual([], first["details"]["removed_grants"])
        self.assertEqual([{"subject": "wc-stays", "department": "10"}], first["details"]["membership_candidates"])
        self.assertEqual(["wc-hidden"], [item["subject"] for item in first["details"]["missing_candidates"]])
        self.assertEqual("1", query(branch_grant))
        vendors.wecom_hidden_returned = True
        call(b, "POST", runs, admin, self.confirmation(first), expect=409)
        self.assertEqual("1", query(branch_grant))
        self.assertEqual("f", query(f"SELECT deleted FROM account_api_key WHERE id='{uuid.UUID(hidden_key)}'"))
        preview = call(b, "POST", runs, admin, {"dryRun": True})
        self.assertNotEqual(first["diffDigest"], preview["diffDigest"])
        self.assertEqual([], preview["details"]["missing_candidates"])
        self.assertEqual(first["details"]["membership_candidates"], preview["details"]["membership_candidates"])
        applied = call(a, "POST", runs, admin, self.confirmation(preview))
        self.assertEqual(("succeeded", preview["runId"]), (applied["status"], applied["details"]["confirmedPreview"]))
        self.assertEqual("0", query(branch_grant))
        self.assertEqual("f", query(f"SELECT deleted FROM account_team WHERE id='{branch}'"))
        self.assertEqual("t", query(f"SELECT deleted FROM directory_sync_object WHERE source_id='wecom' AND object_type='group' AND local_id='{branch}'"))
        self.assertEqual("t", query(f"SELECT team_admin FROM account_member WHERE user_id='{manager}' AND team_id='{team}' AND NOT deleted"))
        self.assertEqual("1", query(f"SELECT count(*) FROM account_member_source WHERE user_id='{manager}' AND team_id='{team}' AND source_id='manual' AND NOT deleted"))
        self.assertEqual("f", query(f"SELECT deleted FROM account_api_key WHERE id='{uuid.UUID(hidden_key)}'"))
        ordinary = call(b, "POST", runs, admin, {"dryRun": False})
        self.assertEqual("succeeded", ordinary["status"])
        for field in ("missing_scopes", "removed_grants", "membership_candidates"):
            self.assertEqual([], ordinary["details"][field])
        print("wecom: revoked personal/tag grants and withdrawn branch confirmed once, stale preview rejected; "
              "financial team and manual admin retained, next ordinary sync succeeded", flush=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
