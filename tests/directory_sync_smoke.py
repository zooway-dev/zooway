"""SCIM wire contract, tenant isolation and account revocation on two packaged Gateways and Controls."""
import http.client
import json
import secrets
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from pathlib import Path
from threading import Barrier
from urllib.parse import urlencode

from accounts_smoke import call, fixture_operator, fixture_session, postgres
from chat_chain_smoke import HOST, service, service_directory
from runtime_catalog_fixture import control_connection


BASE = "/admin/v1/api/scim/v2/"
MANAGE = "/admin/v1/api/accounts/directory-sources/"
USER = "urn:ietf:params:scim:schemas:core:2.0:User"
GROUP = "urn:ietf:params:scim:schemas:core:2.0:Group"
PATCH = "urn:ietf:params:scim:api:messages:2.0:PatchOp"
ERROR = "urn:ietf:params:scim:api:messages:2.0:Error"
MEDIA = "application/scim+json"


class DirectorySyncSmoke(unittest.TestCase):
    def scim(self, port, method, path, token, expected=200, body=None, spoof=False, accept=MEDIA):
        headers = {"Content-Type": MEDIA}
        if accept:
            headers["Accept"] = accept
        if token:
            headers["Authorization"] = "Bearer " + token
        if spoof:
            headers["X-Gateway-Web-Session"] = "forged"
        with closing(http.client.HTTPConnection(HOST, port, timeout=15)) as conn:
            conn.request(method, BASE + path, json.dumps(body) if body is not None else None, headers)
            with conn.getresponse() as response:
                data = response.read()
                statuses = expected if isinstance(expected, tuple) else (expected,)
                self.assertIn(response.status, statuses, (method, path, response.status, data[:220]))
                if response.status == 204:
                    self.assertFalse(data)
                    return None
                self.assertEqual(accept if response.status < 400 and accept else MEDIA, response.getheader("Content-Type", "").split(";")[0])
                payload = json.loads(data)
                self.assertNotIn("code", payload)
                if response.status >= 400:
                    self.assertEqual([ERROR], payload["schemas"])
                    self.assertEqual(str(response.status), payload["status"])
                if response.status == 429:
                    self.assertEqual("60", response.getheader("Retry-After"))
                if response.status == 201:
                    self.assertEqual(payload["meta"]["location"], response.getheader("Location"))
                return payload

    def test_embedded_control_uses_scim_status_and_machine_bearer(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            db, _, _ = stack.enter_context(postgres())
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            collisions = {name:prefix+secrets.token_urlsafe(32) for name,prefix in
                          (("badop","lgo_"),("badportal","lgs_"),("badkey","sk-"))}
            env = {**db, "GATEWAY_CONTROL_MODE":"embedded", "GATEWAY_CONTROL_EMBEDDED_PORT":"0",
                   "CONTROL_ACCOUNTS_ADMIN_TOKEN":admin, "ZOOWAY_IDP_SECRET_SCIM_HR":token,
                   "CONTROL_SCIM_FAILURES_PER_MINUTE":"2",
                   **{"ZOOWAY_IDP_SECRET_SCIM_"+name.upper():value for name,value in collisions.items()},
                   "ZOOWAY_LOG_DIR":str(root / "jsonl")}
            port = stack.enter_context(service("gateway",env,root,real_catalog=True))
            self.configure(port,admin,"hr")
            self.scim(port,"GET","hr/Users",fixture_session(admin),401)
            item = self.scim(port,"POST","hr/Users",token,201,{"schemas":[USER],"userName":"embedded-directory-user"})
            self.scim(port,"DELETE","hr/Users/"+item["id"],token,204)
            for name, value in collisions.items():
                self.configure(port,admin,name)
                self.scim(port,"GET",name+"/Users",value,(401,429))
            for _ in range(6):
                failure = self.scim(port,"GET","hr/Users","invalid-machine-token",(401,429))
                if failure["status"] == "429":
                    break
            self.assertEqual("429",failure["status"])
            for _ in range(3):
                self.scim(port,"GET","hr/Users",token)

    @staticmethod
    def configure(port, admin, name):
        call(port, "PUT", "/admin/v1/api/accounts/identity-providers/" + name, admin,
             {"name":name, "kind":"oidc", "enabled":True, "portalEnabled":True})
        call(port, "PUT", MANAGE + name, admin, {"kind":"scim", "identityProviderId":name, "enabled":True,
             "authoritativeForDisable":name == "hr", "secretEnv":"ZOOWAY_IDP_SECRET_SCIM_" + name.upper()})

    def test_two_gateways_share_resources_and_enforce_the_machine_credential(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            db, container, cli = stack.enter_context(postgres())
            admin, internal, hr, peer = (secrets.token_urlsafe(32) for _ in range(4))
            env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal,
                   "CONTROL_CATALOG_SERVICE_TOKEN": internal, "ZOOWAY_LOG_REPORT_TOKEN": internal,
                   "ZOOWAY_IDP_SECRET_SCIM_HR": hr, "ZOOWAY_IDP_SECRET_SCIM_PEER": peer,
                   "ZOOWAY_IDP_SECRET_SCIM_HRDUP": hr}
            def launch(role, name, values):
                folder = root / (role + "-" + name)
                folder.mkdir()
                return stack.enter_context(service(role, {**values, "ZOOWAY_INSTANCE_ID": role + "-" + name,
                           "ZOOWAY_LOG_DIR": str(folder / "jsonl")}, folder, real_catalog=True))
            def pair(name):
                control = launch("control", name, env)
                gateway = launch("gateway", name, {**control_connection(control, internal), "ZOOWAY_LOG_REPORT_TOKEN": internal})
                return gateway, control
            a, control = pair("a")
            b, _ = pair("b")
            fixture_operator(control, admin)
            def query(sql):
                return cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql).strip()
            for name in ("hr","peer"):
                self.configure(a,admin,name)
            self.scim(a, "GET", "hr/Users", None, 401)
            self.scim(a, "GET", "hr/Users", fixture_session(admin), 401)
            self.scim(a, "GET", "hr/Users", peer, 401, spoof=True)
            self.scim(a, "PUT", "hr/Schemas", hr, 405)
            self.scim(b, "GET", "hr/Users/extra", hr, 404)
            call(b, "GET", "/admin/v1/api/auth/session", hr, expect=401)
            call(b, "GET", "/portal/v1/api/account/me", hr, expect=401)
            self.assertTrue(self.scim(b, "GET", "hr/ServiceProviderConfig", hr)["patch"]["supported"])
            self.scim(a, "GET", "hr/ServiceProviderConfig", hr, accept="application/json")
            self.scim(a, "GET", "hr/ServiceProviderConfig", hr, accept=None)
            self.assertEqual(2, self.scim(b, "GET", "hr/ResourceTypes", hr)["totalResults"])
            self.assertEqual(USER, self.scim(a, "GET", "hr/Schemas/" + USER, hr)["id"])
            self.check_resources(a,b,admin,hr,peer,query)
            self.check_source_capacity(a,b,hr,peer,query)
            self.assertEqual("0", query("""SELECT count(*) FROM directory_sync_run r LEFT JOIN operator_audit a
                ON a.id=r.audit_id AND a.create_time=r.audit_time WHERE a.id IS NULL"""))
            self.assertGreater(int(query("SELECT count(*) FROM directory_sync_run WHERE source_id='hr'")), 3)
            self.configure(a,admin,"hrdup")
            self.scim(b,"GET","hr/Users",hr,401)
            self.scim(a,"GET","hrdup/Users",hr,401)
            call(b,"PUT",MANAGE+"hrdup",admin,{"enabled":False})
            self.scim(a,"GET","hrdup/Users",hr,401)
            self.scim(b,"GET","hr/Users",hr,200)
            for file in (*root.glob("control-*/*.log"), *root.glob("gateway-*/*.log")):
                logs = file.read_text(encoding="utf-8", errors="replace")
                self.assertFalse(any(token in logs for token in (hr,peer,internal)), f"Machine credential in {file.name}")

    def check_resources(self, a, b, admin, hr, peer, query):
        user = {"schemas":[USER], "userName":"directory-worker", "externalId":"employee-314", "active":True}
        person = self.scim(a, "POST", "hr/Users", hr, 201, user)
        uid = person["id"]
        path = "hr/Users/" + uid
        self.scim(b, "POST", "hr/Users", hr, 409, user)
        self.scim(b, "GET", "peer/Users/" + uid, peer, 404)
        self.assertEqual(uid, self.scim(b, "GET", path, hr)["id"])
        search = urlencode({"filter":'userName eq "directory-worker"', "startIndex":1, "count":1})
        self.assertEqual([uid],[x["id"] for x in self.scim(b, "GET", "hr/Users?"+search, hr)["Resources"]])
        self.assertEqual(0, self.scim(a, "GET", "hr/Users?count=0", hr)["itemsPerPage"])
        self.scim(b, "GET", "hr/Users?"+urlencode({"filter":"active pr"}), hr, 400)
        group = self.scim(a,"POST","hr/Groups",hr,201,{"schemas":[GROUP],"externalId":"team","displayName":"Directory team",
                          "members":[{"value":uid}]})
        group_path = "hr/Groups/" + group["id"]
        self.assertEqual([uid], [x["value"] for x in self.scim(b,"GET",group_path,hr)["members"]])
        def patch(port, path, operations, status=200):
            return self.scim(port,"PATCH",path,hr,status,{"schemas":[PATCH],"Operations":operations})
        self.assertEqual("mutability",patch(b,path,[{"op":"replace","path":"userName","value":"somebody-else"}],400)["scimType"])
        self.assertEqual("mutability",self.scim(a,"PUT",path,hr,400,{**user,"userName":"somebody-else"})["scimType"])
        self.assertEqual(user["userName"],patch(a,path,[{"op":"replace","path":"userName","value":"DIRECTORY-WORKER"}])["userName"])
        remove = {"op":"remove","path":f'members[value eq "{uid}"]'}
        self.assertEqual([],patch(b,group_path,[remove])["members"])
        patch(a,group_path,[{"op":"add","path":"members","value":[{"value":uid}]}])
        patch(b,path,[{"op":"replace","path":"displayName","value":"do not persist"},
                      {"op":"replace","path":"permissions","value":["security"]}],400)
        self.assertNotEqual("do not persist",self.scim(a,"GET",path,hr).get("displayName"))
        self.assertEqual("Changed",self.scim(b,"PUT",path,hr,200,{**user,"displayName":"Changed"})["displayName"])
        patch(a,path,[{"op":"replace","path":"active","value":False}])
        self.assertEqual("disabled",query(f"SELECT status FROM account_user WHERE id='{uid}'"))
        call(b,"PUT","/admin/v1/api/accounts/users/"+uid+"/status",admin,{"status":"active"})
        patch(a,path,[{"op":"replace","value":{"displayName":"After local restore","emails":[{"value":"restored@example.test"}]}}])
        self.assertEqual("active|After local restore|restored@example.test",query(
            f"SELECT status,display_name,email FROM account_user WHERE id='{uid}'"))
        self.assertEqual("After local restore",self.scim(b,"GET",path,hr)["displayName"])
        for kind, name, key in (("Users","AFTER LOCAL RESTORE",uid),("Groups","DIRECTORY TEAM",group["id"])):
            params = urlencode({"filter":f'displayName eq "{name}"'})
            rows = self.scim(b,"GET","hr/"+kind+"?"+params,hr)
            self.assertEqual((1,[key]),(rows["totalResults"],[row["id"] for row in rows["Resources"]]))
        self.scim(b,"DELETE",group_path,hr,204)
        self.scim(a,"DELETE",path,hr,204)
        self.assertEqual("disabled",query(f"SELECT status FROM account_user WHERE id='{uid}'"))
        self.scim(b,"GET",path,hr,404)
        plain = self.scim(b,"POST","peer/Users",peer,201,{"schemas":[USER],"userName":"directory-local-only"})
        self.assertNotIn("externalId",plain)
        local = plain["id"]
        self.assertEqual("0",query(f"SELECT count(*) FROM external_identity WHERE user_id='{local}'"))
        self.scim(a,"DELETE","peer/Users/"+local,peer,204)
        self.assertEqual("active",query(f"SELECT status FROM account_user WHERE id='{local}'"))

    def check_source_capacity(self, a, b, hr, peer, query):
        # Seed genuine resources in this private empty database, then exercise the final slot over HTTP.
        query("""WITH people AS (
            INSERT INTO account_user(id,login,password_hash,local_password_enabled)
            SELECT gen_random_uuid(),'scim-cap-seed-'||i,'',false FROM generate_series(1,19999) i RETURNING id,login
        ), resources AS (
            INSERT INTO directory_sync_object(source_id,object_type,external_id,local_id,payload)
            SELECT 'peer','user','~scim-local:'||id,id,jsonb_build_object('username',login,'displayName','',
                'email','','active',true,'groups','[]'::jsonb) FROM people RETURNING source_id
        ) UPDATE directory_sync_source SET scim_object_count=scim_object_count+(SELECT count(*) FROM resources)
          WHERE id='peer'""")
        def size():
            return query("""SELECT scim_object_count,(SELECT count(*) FROM directory_sync_object
                WHERE source_id='peer' AND NOT deleted) FROM directory_sync_source WHERE id='peer'""")
        self.assertEqual("19999|19999",size())
        choices = [(a,"Users",{"schemas":[USER],"userName":"scim-last-user"}),
                   (b,"Groups",{"schemas":[GROUP],"displayName":"Last department"})]
        gate = Barrier(2)
        def create(choice):
            port,kind,body = choice
            gate.wait(timeout=10)
            return self.scim(port,"POST","peer/"+kind,peer,(201,409),body)
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(pool.map(create,choices))
        self.assertEqual(1,sum("id" in reply for reply in replies))
        self.assertEqual(1,sum(reply.get("status") == "409" for reply in replies))
        self.assertEqual("20000|20000",size())
        self.scim(a,"GET","peer/Users?startIndex=20002",peer,400)
        page = self.scim(b,"GET","peer/Users?startIndex=20001&count=1",peer)
        self.assertEqual((20001,0,[]),(page["startIndex"],page["itemsPerPage"],page["Resources"]))
        independent = self.scim(b,"POST","hr/Users",hr,201,{"schemas":[USER],"userName":"scim-independent"})
        self.scim(a,"DELETE","hr/Users/"+independent["id"],hr,204)
        winner = 0 if "id" in replies[0] else 1
        winner_path = "peer/"+choices[winner][1]+"/"+replies[winner]["id"]
        self.scim(a,"DELETE",winner_path,peer,204)
        self.scim(b,"DELETE",winner_path,peer,404)
        self.scim(a,"POST","peer/Users",peer,400,{"schemas":[USER]})
        self.assertEqual("19999|19999",size())
        port,kind,body = choices[1-winner]
        self.scim(port,"POST","peer/"+kind,peer,201,body)
        self.assertEqual("20000|20000",size())


if __name__ == "__main__":
    unittest.main(verbosity=2)
