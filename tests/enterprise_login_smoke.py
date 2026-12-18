"""Exercise two packaged Gateways and two Controls with a TLS OIDC issuer, LDAPS directory and PostgreSQL 15."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import shutil
import ssl
import subprocess
import time
import unittest
from contextlib import ExitStack, closing, contextmanager
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import quote_plus
from urllib.request import urlopen

from accounts_smoke import call, fixture_operator, fixture_session, postgres
from chat_chain_smoke import HOST, ROOT, service, service_directory
from page_api import page_reply
from runtime_catalog_fixture import control_connection


def jdk(tool):
    return str(Path(os.environ["JAVA_HOME"]) / "bin" / tool) if os.getenv("JAVA_HOME") else tool


@contextmanager
def provider(root, name, main, extra):
    folder = root / name
    folder.mkdir()
    jar, = (ROOT / "control" / "target").glob("control-*.jar")
    java = [jdk("java"), f"-Dloader.path={ROOT / 'control/target/test-classes'}",
            f"-Dloader.main=org.zooway.control.accounts.{main}", "-cp", str(jar),
            "org.springframework.boot.loader.launch.PropertiesLauncher", str(folder)]
    with (folder / "service.log").open("wb") as log:
        proc = subprocess.Popen(java, stdout=log, stderr=log, env={**os.environ, **extra})
        try:
            ready = folder / (name + "-ready.json")
            until = time.monotonic() + 35
            while not ready.is_file() and proc.poll() is None and time.monotonic() < until:
                time.sleep(.1)
            if not ready.is_file():
                raise RuntimeError(f"{main} failed to start; see {folder / 'service.log'}")
            yield json.loads(ready.read_text(encoding="utf-8"))
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def browser_trust(root):
    oidc = root / "oidc/oidc-trust.p12"
    combined = root / "trusted.p12"
    shutil.copyfile(oidc, combined)
    subprocess.run([jdk("keytool"), "-importkeystore", "-noprompt", "-srcstorepass", "changeit", "-deststorepass",
                    "changeit", "-srckeystore", str(root / "ldap/ldap-trust.p12"), "-destkeystore", str(combined)],
                   stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, check=True)
    cert = subprocess.check_output([jdk("keytool"), "-exportcert", "-rfc", "-alias", "oidc-test-issuer",
                                    "-keystore", str(oidc), "-storepass", "changeit"]).decode("ascii")
    return combined, ssl.create_default_context(cadata=cert)


PORTAL = "/portal/v1/api/account/identity"
ADMIN = "/admin/v1/api/auth/identity"
MANAGE = "/admin/v1/api/accounts/identity-providers/"


class EnterpriseLoginSmoke(unittest.TestCase):
    def test_embedded_control_keeps_session_responses_out_of_framework_trace(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            db, _, _ = stack.enter_context(postgres())
            admin = secrets.token_urlsafe(32)
            env = {**db, "GATEWAY_CONTROL_MODE":"embedded", "GATEWAY_CONTROL_EMBEDDED_PORT":"0",
                   "CONTROL_ACCOUNTS_ADMIN_TOKEN":admin, "ZOOWAY_LOG_DIR":str(root / "jsonl"),
                   "LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_WEB_SERVLET_MVC_METHOD_ANNOTATION":"TRACE"}
            port = stack.enter_context(service("gateway",env,root,real_catalog=True))
            token = fixture_session(admin)
            self.assertTrue(token.startswith("lgo_"))
            self.assertEqual("fixture-operator",call(port,"GET","/admin/v1/api/auth/session",admin)["login"])
            for name in ("fixture-operator", "unknown-login-fixture"):
                for path in ("/portal/v1/api/account/login", "/admin/v1/api/auth/login"):
                    reply = call(port,"POST",path,body={"login":name,"password":"incorrect"},expect=401)
                    self.assertEqual("账号或密码不正确，请核对后重试。",reply["message"])
                change = {"login":name,"currentPassword":"incorrect","newPassword":secrets.token_urlsafe(24)}
                reply = call(port,"POST","/admin/v1/api/auth/change-password",body=change,expect=401)
                self.assertEqual("账号或原密码不正确，请核对后重试。",reply["message"])
            lines = (root / "gateway.log").read_text(encoding="utf-8",errors="replace")
            self.assertFalse(token in lines,"Embedded Control logged a session credential")

    def test_two_gateways_and_two_controls(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            db, container, cli = stack.enter_context(postgres())
            secret = {"ZOOWAY_IDP_SECRET_LDAP_TEST": secrets.token_urlsafe(24), "LLMGW_TEST_LDAP_PASSWORD": secrets.token_urlsafe(24)}
            client_secret = secrets.token_urlsafe(24) + "+: "
            basic = base64.b64encode(("client:" + quote_plus(client_secret)).encode("ascii")).decode("ascii")
            self.credentials = {*secret.values(), client_secret, quote_plus(client_secret), basic}
            oidc = stack.enter_context(provider(root,"oidc","OidcTestIssuer",{"LLMGW_TEST_OIDC_SECRET":client_secret}))
            ldap = stack.enter_context(provider(root,"ldap","LdapsFixture",secret))
            trust, self.tls = browser_trust(root)
            self.token = secrets.token_urlsafe(36)
            admin = secrets.token_urlsafe(32)
            env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN":admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN":self.token,
                   "CONTROL_CATALOG_SERVICE_TOKEN":self.token, "ZOOWAY_LOG_REPORT_TOKEN":self.token,
                   "ZOOWAY_IDP_ALLOWED_ORIGINS":oidc["origin"] + "," + ldap["url"],
                   "ZOOWAY_IDP_PRIVATE_ADDRESSES":"127.0.0.1,::1", "CONTROL_LOGIN_FAILURES_PER_MINUTE":"8",
                   "LOGGING_LEVEL_ORG_APACHE_HC_CLIENT5_HTTP":"DEBUG",
                   "LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_WEB_SERVLET_MVC_METHOD_ANNOTATION":"DEBUG",
                   "JAVA_TOOL_OPTIONS":f'-Djavax.net.ssl.trustStore="{trust}" -Djavax.net.ssl.trustStorePassword=changeit',
                   "ZOOWAY_IDP_SECRET_LDAP_TEST":secret["ZOOWAY_IDP_SECRET_LDAP_TEST"],
                   "ZOOWAY_IDP_SECRET_OIDC_TEST":client_secret}
            self.a, control = self.pair(stack,root,"a",env)
            self.b, _ = self.pair(stack,root,"b",env)
            fixture_operator(control,admin)
            self.configure(admin,oidc,ldap)
            def query(sql):
                return cli("exec",container,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway","-c",sql)
            self.check_oidc(admin,root/"oidc",query)
            self.check_directory(ldap,secret["LLMGW_TEST_LDAP_PASSWORD"])
            rows = query("SELECT count(*) FROM operator_audit WHERE action='auth.login' AND summary ? 'providerId'")
            self.assertGreaterEqual(int(rows),3)
            metadata = query("SELECT to_jsonb(p)::text FROM external_identity_provider p")
            self.assertFalse(any(value in metadata for value in self.credentials),"Credential present in provider metadata")
            for log in (*root.glob("control-*/*.log"), *root.glob("gateway-*/*.log")):
                lines = log.read_text(encoding="utf-8",errors="replace")
                self.assertFalse(any(value in lines for value in self.credentials),f"Credential present in {log.name}")
            print("2 Gateways / 2 Controls: OIDC JIT, approved operator, browser binding and replay; LDAPS JIT and throttling passed")

    def pair(self, stack, root, name, control_env):
        def launch(module, env):
            folder = root / (module + "-" + name)
            folder.mkdir()
            return stack.enter_context(service(module,{**env,"ZOOWAY_INSTANCE_ID":module + "-" + name,
                                                      "ZOOWAY_LOG_DIR":str(folder / "jsonl")},folder,real_catalog=True))
        control = launch("control",control_env)
        gateway = launch("gateway", {**control_connection(control,self.token),"ZOOWAY_LOG_REPORT_TOKEN":self.token})
        return gateway, control

    def configure(self, admin, oidc, ldap):
        for kind in ("oidc","ldap"):
            call(self.a,"PUT",MANAGE+kind,admin,{"kind":kind,"name":kind.upper(),"enabled":True,"portalEnabled":True,"adminEnabled":True})
        oidc_config = {"issuer":oidc["issuer"],"clientId":oidc["clientId"],"portalRedirectUris":[self.redirect(PORTAL)],
                       "adminRedirectUris":[self.redirect(ADMIN)]}
        ldap_config = {key:ldap[key] for key in ("url","bindDn","baseDn","subjectAttribute","loginAttribute")}
        call(self.a,"PUT",MANAGE+"oidc/configuration",admin,{"jitProvision":True,"secretEnv":"ZOOWAY_IDP_SECRET_OIDC_TEST","config":oidc_config})
        call(self.b,"PUT",MANAGE+"ldap/configuration",admin,{"jitProvision":True,"secretEnv":"ZOOWAY_IDP_SECRET_LDAP_TEST","config":ldap_config})
        for kind in ("ldap","oidc"):
            details = call(self.a,"GET",MANAGE+kind,admin)
            self.assertEqual("ZOOWAY_IDP_SECRET_"+kind.upper()+"_TEST",details["secretEnv"])
            self.assertFalse(any(value in json.dumps(details) for value in self.credentials),"Credential present in provider response")
        call(self.a,"PUT",MANAGE+"oidc/configuration",admin,{"secretEnv":"PATH"},expect=400)
        call(self.a,"PUT",MANAGE+"oidc/configuration",admin,{"config":{"clientSecret":"not-a-credential"}},expect=400)
        call(self.b,"PUT",MANAGE+"oidc/configuration",admin,{"config":{"issuer":oidc["origin"]+"/other"}},expect=409)
        for kind in ("oidc","ldap"):
            call(self.b,"POST",MANAGE+kind+"/test",admin,{})
        public = call(self.b,"GET",PORTAL+"/providers")
        self.assertEqual({"oidc","ldap"},{p["kind"] for p in public})
        self.assertTrue(all(set(p)=={"id","kind","name","preset"} for p in public))
        call(self.a,"GET",PORTAL+"/oidc/callback",expect=401)
        call(self.b,"GET",ADMIN+"/providers/extra",expect=401)
        for base in (PORTAL, ADMIN):
            call(self.a,"GET",base+"/oauth2/callback",expect=401)
            call(self.b,"POST",base+"/oauth2/start/extra",body={},expect=401)

    @staticmethod
    def redirect(path):
        page = "portal" if path == PORTAL else "admin"
        return f"https://gateway.example.test/{page}/auth/callback"

    def challenge(self, path):
        with closing(http.client.HTTPConnection(HOST,self.a,timeout=12)) as conn:
            conn.request("POST",path+"/oidc/start",json.dumps({"providerId":"oidc","redirectUri":self.redirect(path)}),
                         {"Content-Type":"application/json"})
            with conn.getresponse() as response:
                reply = page_reply(response,response.read())
                self.assertEqual(200,reply["code"],reply["message"])
                cookie = response.getheader("Set-Cookie")
                self.assertTrue(all(v in cookie for v in ("__Host-","HttpOnly","Secure","SameSite=Lax","Path=/")))
                link = reply["data"]["authorizationUrl"]
        with urlopen(link,context=self.tls,timeout=5) as authorized:
            exchange = json.load(authorized)
        self.credentials.add(exchange["code"])
        return {"providerId":"oidc",**exchange}, {"Cookie":cookie.split(";",1)[0]}

    def check_oidc(self, admin, idp_dir, query):
        body, cookie = self.challenge(PORTAL)
        path = PORTAL+"/oidc/callback"
        no_cookie = call(self.b,"POST",path,body=body,expect=401)["message"]
        self.assertIn("登录页",no_cookie)
        changed = call(self.b,"POST",path,body=body,headers={"Cookie":cookie["Cookie"]+"x"},expect=401)
        self.assertEqual(no_cookie,changed["message"])
        portal = call(self.b,"POST",path,body=body,headers=cookie)["sessionToken"]
        self.credentials.add(portal)
        self.assertTrue(portal.startswith("lgs_"))
        replay = call(self.a,"POST",path,body=body,headers=cookie,expect=401)
        self.assertEqual(no_cookie,replay["message"])
        user = call(self.a,"GET","/portal/v1/api/account/me",portal)["id"]
        body,cookie = self.challenge(ADMIN)
        unapproved = call(self.b,"POST",ADMIN+"/oidc/callback",body=body,headers=cookie,expect=403)
        self.assertIn("管理员",unapproved["message"])
        call(self.a,"POST","/admin/v1/api/accounts/operators/import?dryRun=false",admin,{"items":[{
            "login":"idp-auditor","userId":user,"localPasswordEnabled":False,"permissions":["audit"],
            "providerId":"oidc","externalSubject":"subject","adminLoginApproved":True}]})
        body,cookie = self.challenge(ADMIN)
        operator = call(self.b,"POST",ADMIN+"/oidc/callback",body=body,headers=cookie)["sessionToken"]
        self.credentials.add(operator)
        self.assertTrue(operator.startswith("lgo_"))
        self.assertEqual(["audit"],call(self.a,"GET","/admin/v1/api/auth/session",operator)["permissions"])
        call(self.a,"GET",MANAGE+"ldap",operator,expect=403)
        call(self.b,"POST",MANAGE+"oidc/test",operator,{},expect=403)
        body,cookie = self.challenge(PORTAL)
        pause = idp_dir/"pause-exchange"
        pause.touch()
        with ThreadPoolExecutor(max_workers=1) as worker:
            callback = worker.submit(call,self.b,"POST",path,body=body,headers=cookie,expect=403)
            try:
                until = time.monotonic() + 4
                while not (idp_dir/"exchange-started").is_file() and time.monotonic() < until:
                    time.sleep(.02)
                self.assertTrue((idp_dir/"exchange-started").is_file(),"IdP did not receive the token exchange")
                digest = hashlib.sha256(body["state"].encode("ascii")).hexdigest()
                self.assertEqual("t",query(f"SELECT consumed FROM external_auth_state WHERE state_digest='{digest}'"))
                self.assertEqual("0",query("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                    AND state='idle in transaction' AND query LIKE '%external_auth_state%'"""))
                call(self.a,"PUT",f"/admin/v1/api/accounts/users/{user}/status",admin,{"status":"disabled"})
            finally:
                pause.unlink()
            self.assertIn("停用",callback.result(timeout=8)["message"])
        expired = call(self.a,"GET","/portal/v1/api/account/me",portal,expect=401)
        self.assertEqual("请登录后重试。",expired["message"])

    def check_directory(self, ldap, password):
        data = {"providerId":"ldap","username":ldap["username"],"password":password}
        token = call(self.a,"POST",PORTAL+"/ldap/login",body=data)["sessionToken"]
        self.credentials.add(token)
        self.assertEqual(ldap["username"],call(self.b,"GET","/portal/v1/api/account/me",token)["login"])
        call(self.b,"POST",ADMIN+"/ldap/login",body=data,expect=403)
        # Use this node's own budget; earlier OIDC callback failures were deliberately directed to the other node.
        for attempt in range(8):
            failure = {"password":""} if attempt % 2 else {"username":"unregistered-worker"}
            result = self.directory_denial({**data,**failure})
            if result["code"] == 429:
                break
            self.assertEqual(401,result["code"])
            self.assertEqual("企业账号或密码不正确，请核对后重试。",result["message"])
        self.assertEqual(429,self.directory_denial(data)["code"])

    def directory_denial(self, data):
        with closing(http.client.HTTPConnection(HOST,self.a,timeout=12)) as conn:
            conn.request("POST",PORTAL+"/ldap/login",json.dumps(data),{"Content-Type":"application/json"})
            with conn.getresponse() as response:
                return page_reply(response,response.read())


if __name__ == "__main__":
    unittest.main()
