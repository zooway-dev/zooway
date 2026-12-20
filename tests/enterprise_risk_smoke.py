"""Two real Gateway JVMs, isolated PostgreSQL, and a gated HTTP provider. Keep the entire scene on failure."""
import json
import http.client
import secrets
import threading
import time
import traceback
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED
from contextlib import ExitStack, closing
from pathlib import Path

from accounts_smoke import call, history_url, postgres, provision_operator, raw_call, wait_for_model_key, wait_for_key_rate
from channel_routing_smoke import Cluster, supplier
from chat_chain_smoke import HOST, ROOT, post
from local_mode_smoke import wait_for

MODEL = "route-fast"


class EnterpriseRisk(unittest.TestCase):
    def test_two_gateways(self):
        self.run_cluster((self.permissions, self.credit, self.tpm, self.source_ips))

    def test_audit_and_user_revocation(self):
        self.run_cluster((self.audit_sources_and_team_scope, self.cached_portal_after_restore,
                          self.user_revocation, self.public_login_budget), login_limit=2)

    def test_organization_import(self):
        self.run_cluster((self.import_departments, self.import_operator_identity))

    def import_departments(self):
        c = self.cluster
        # Sequence increments survive a dry-run rollback. Count only business enrichment,
        # separately from the interceptor's one attempt and one HTTP outcome per request.
        c.query("""CREATE SEQUENCE import_audit_writes;
            CREATE FUNCTION count_import_audit_write() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('import_audit_writes'); RETURN NULL; END; $$;
            CREATE TRIGGER import_audit_counter AFTER UPDATE OF action ON operator_audit FOR EACH ROW
            WHEN (NEW.route LIKE '%/import') EXECUTE FUNCTION count_import_audit_write()""")
        self.clerk = provision_operator(c.control, c.admin, "org-clerk", ["accounts"])["sessionToken"]
        parent, child = str(uuid.uuid4()), str(uuid.uuid4())
        path = "/admin/v1/api/accounts/org/import"
        rows = [{"type": "team", "teamId": child, "name": "Platform", "parentTeamId": parent},
                {"type": "team", "teamId": parent, "name": "Engineering"}]
        call(c.a, "POST", path, self.clerk, {"items": rows})
        self.assertEqual("0", c.query(f"SELECT count(*) FROM account_team WHERE id IN ('{parent}','{child}')"))
        self.assertEqual(0, self.import_audit_writes())
        with closing(http.client.HTTPConnection(HOST, c.b, timeout=15)) as conn:
            csv = f"type,teamId,name,parentTeamId\r\nteam,{child},Platform,{parent}\r\nteam,{parent},Engineering,\r\n"
            conn.request("POST", path + "?dryRun=false", csv.encode(),
                         {"Content-Type": "text/csv", "Authorization": "Bearer " + self.clerk})
            with conn.getresponse() as reply:
                self.assertEqual(200, reply.status)
                self.assertEqual(200, json.loads(reply.read())["code"])
        self.assertEqual(1, self.import_audit_writes())
        call(c.a, "POST", path + "?dryRun=false", self.clerk, {"items": rows})
        self.assertEqual(2, self.import_audit_writes())
        self.assertEqual(f"/{parent}/|1|PREPAID|CNY|0", c.query(f"""SELECT t.org_path,t.org_depth,t.billing_mode,
            w.currency,w.balance::float8 FROM account_team t JOIN billing_wallet w ON t.id=w.team_id WHERE t.id='{child}'"""))
        call(c.a, "POST", path + "?dryRun=false", self.clerk, {"items": [
            {"type": "team", "teamId": str(uuid.uuid4()), "name": "Credit", "billingMode": "POSTPAID"}]}, expect=403)
        costs = call(c.b, "GET", "/admin/v1/api/analytics/cost?orgTeamId=" + parent, c.admin)
        self.assertEqual("historical", costs["orgAttribution"])
        self.assertEqual(parent, costs["orgTeamId"])
        return {"teams": 2, "depth": 1, "defaultCurrency": "CNY", "costAttribution": costs["orgAttribution"],
                "previewAuditEnrichments": 0, "applyAuditEnrichmentsPerRequest": 1}

    def import_audit_writes(self):
        return int(self.cluster.query("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM import_audit_writes"))

    def import_operator_identity(self):
        c = self.cluster
        base = "/admin/v1/api/accounts"
        metadata = {"name": "Staff directory", "kind": "oidc", "portalEnabled": True, "adminEnabled": True}
        path = base + "/identity-providers/staff"
        call(c.a, "PUT", path, self.clerk, metadata, expect=403)
        call(c.b, "PUT", path, c.admin, metadata, expect=204)
        data = {"items": [{"login": "directory-auditor", "userId": self.user, "localPasswordEnabled": False,
                           "permissions": ["audit"], "providerId": "staff", "externalSubject": "auditor-1",
                           "adminLoginApproved": True}]}
        path = base + "/operators/import"
        initial = self.import_audit_writes()
        call(c.a, "POST", path + "?dryRun=false", self.clerk, data, expect=403)
        call(c.a, "POST", path, c.admin, data)
        self.assertEqual(initial, self.import_audit_writes())
        self.assertEqual("0", c.query("SELECT count(*) FROM external_identity WHERE provider_id='staff'"))
        for port in (c.a, c.b):
            call(port, "POST", path + "?dryRun=false", c.admin, data)
        self.assertEqual(initial + 2, self.import_audit_writes())
        state = c.query(f"""SELECT o.local_password_enabled,e.admin_login_approved,
            (SELECT count(*) FROM account_api_key k WHERE k.user_id=o.user_id AND k.diagnostic AND NOT k.deleted)
            FROM operator_account o JOIN external_identity e USING(user_id)
            WHERE o.user_id='{self.user}' AND e.provider_id='staff' AND e.external_subject='auditor-1'""")
        self.assertEqual("f|t|1", state)
        return {"operatorLocalPassword": False, "explicitApproval": True, "activeDiagnosticKeys": 1}

    def run_cluster(self, actions, login_limit=None):
        root = ROOT / "logs" / "enterprise-risk" / (time.strftime("%Y%m%d-%H%M%S")+"-"+uuid.uuid4().hex[:6])
        root.mkdir(parents=True)
        print("Artifacts:",root,flush=True)
        try:
            with postgres(retain_on_failure=root) as (db,container,cli), supplier(root) as mock, ExitStack() as stack:
                def query(sql):
                    return cli("exec",container,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway","-c",sql)
                if login_limit is not None:
                    db = {**db, "CONTROL_LOGIN_FAILURES_PER_MINUTE": str(login_limit)}
                self.cluster = Cluster(root,stack,db,query,mock,remote_gateway={"GATEWAY_ACCOUNTS_TRUSTED_PROXIES":"127.0.0.1/32"})
                self.prepare()
                for action in actions:
                    evidence = action()
                    with (root/"results.jsonl").open("a",encoding="utf-8") as out:
                        print(json.dumps({"check":action.__name__,"result":"passed", **(evidence or {})}),file=out)
        except BaseException:
            (root/"failure.txt").write_text(traceback.format_exc(),encoding="utf-8")
            raise

    def prepare(self):
        c = self.cluster
        c.put("catalog/models/native",{"vendorId":"test","displayName":"Fixture","category":"chat","contextWindow":128,"maxOutputTokens":16})
        self.user,self.session = self.new_user("customer")
        self.team = call(c.control,"POST","/admin/accounts/teams",c.admin,{"name":"enterprise","billingMode":"POSTPAID"},expect=201)["id"]
        c.put("accounts/teams/"+self.team+"/members/"+self.user,None)
        c.put("accounts/teams/"+self.team+"/models",{"models":[MODEL]})
        self.keyinfo=call(c.control,"POST","/portal/v1/api/account/keys",self.session,
                          {"name":"workload","teamId":self.team,"tpmLimit":None,"allowedIps":None,"retryEnabled":None},expect=201)
        self.key=self.keyinfo["apiKey"]
        self.wallet="/admin/billing/wallets/"+self.team
        for port in (c.a,c.b): wait_for_model_key(port,self.key)
        rates={"currency":"CNY","rates":{"cacheHit":"0","cacheMiss":"0","output":"1000000"}}
        call(c.control,"POST","/admin/pricing/cards?id=enterprise",c.admin,rates,expect=201)
        call(c.control,"POST","/admin/pricing/models?id="+MODEL,c.admin,{"rules":[{"id":"r","mode":"FIXED_LIST","cardId":"enterprise"}]},expect=201)

    def new_user(self,name):
        c=self.cluster
        pw=secrets.token_urlsafe(24)
        user=call(c.control,"POST","/admin/accounts/users",c.admin,{"login":name,"password":pw},expect=201)["id"]
        login={"login":name,"password":pw}
        if name=="customer":
            return user,call(c.control,"POST","/portal/v1/api/account/login",body=login)["sessionToken"]
        return user,provision_operator(c.control,c.admin,name,[name],user)["sessionToken"]

    def permissions(self):
        c=self.cluster
        self.finance_id,self.finance=self.new_user("finance")
        _,audit=self.new_user("audit")
        pricing_id,pricing=self.new_user("pricing")
        _,catalog=self.new_user("catalog")
        for port in (c.a,c.b):
            raw_call(port,"GET",self.wallet,c.admin,expect=401)
            call(port,"GET",self.wallet,audit)
            call(port,"PUT",self.wallet,audit,{"billingMode":"POSTPAID"},expect=403)
            call(port,"PUT",self.wallet,catalog,{"billingMode":"POSTPAID"},expect=403)
            call(port,"POST","/admin/pricing/cards?id=forbidden",self.finance,{},expect=403)
            call(port,"PUT","/admin/catalog/vendors/forbidden",pricing,{"name":"forbidden"},expect=403)
            call(port,"PUT","/admin/accounts/operators/"+self.finance_id+"/security",self.finance,{"enabled":True},expect=403)
        call(c.a,"PUT","/admin/catalog/vendors/rbac-fixture",catalog,{"name":"RBAC fixture"},expect=204)
        call(c.b,"POST","/admin/pricing/cards?id=published-by-pricing",pricing,
             {"currency":"CNY","rates":{"cacheHit":"1","cacheMiss":"2","output":"3"}},expect=200)
        call(c.a,"GET","/admin/catalog/vendors/rbac-fixture",audit)
        self.assertEqual("200|pricing.version_published", c.query(f"""SELECT http_status,action FROM operator_audit
            WHERE user_id='{pricing_id}' AND target='id=published-by-pricing'"""))
        raw_call(c.a,"GET",self.wallet,self.session,expect=401)
        self.assertEqual("0",c.query("SELECT count(*) FROM catalog_vendor WHERE id='forbidden'"))
        self.assertGreaterEqual(int(c.query(f"SELECT count(*) FROM operator_audit WHERE user_id='{self.finance_id}' AND http_status=403")),4)

    def set_cap(self,n):
        call(self.cluster.control,"PUT",self.wallet,self.finance,{"billingMode":"POSTPAID","currency":"CNY","creditLimit":str(n)},expect=204)

    def invoke(self,port,tag,headers=None):
        body={"model":MODEL,"max_tokens":16,"messages":[{"role":"user","content":tag}]}
        with post(port,"/gateway/v1/chat/completions",body,{"Authorization":"Bearer "+self.key,**(headers or {})}) as reply:
            status,rid=reply.status,reply.getheader("X-Request-Id")
            reply.read()
            return status,rid

    def race(self,tag,refusal,headers=None):
        c=self.cluster
        gate=c.mock.gates[tag]=threading.Event()
        start=threading.Barrier(2)
        def invoke(port):
            start.wait(timeout=5)
            return self.invoke(port,tag,headers)
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures=[pool.submit(invoke,port) for port in (c.a,c.b)]
            try:
                early,_=wait(futures,timeout=8,return_when=FIRST_COMPLETED)
                self.assertEqual([refusal],[f.result()[0] for f in early])
                c.wait_calls(tag)
                self.assertEqual(["fast"],c.seen(tag))
            finally:
                gate.set()
            replies=[f.result() for f in futures]
        self.assertEqual([200,refusal],sorted(s for s,_ in replies))
        return next(rid for status,rid in replies if status==200)

    def credit(self):
        c=self.cluster
        c.query(f"""INSERT INTO billing_request(request_id,first_seen_at,team_id,sale_currency,sale_amount)
                    VALUES ('existing-usd-sale',now(),'{self.team}','USD',2)""")
        call(c.a,"PUT",self.wallet,self.finance,{"billingMode":"POSTPAID","currency":"CNY","creditLimit":"16"},expect=409)
        call(c.b,"PUT",self.wallet+"/receipts/"+str(uuid.uuid4()),self.finance,
             {"amount":"2","currency":"USD","reason":"settle existing USD invoice"},expect=204)
        self.set_cap(16)
        for update in ({"billingMode":"POSTPAID","currency":None}, {"billingMode":None,"creditLimit":None}):
            call(c.a,"PUT",self.wallet,self.finance,update,expect=204)
            self.assertEqual("16",call(c.b,"GET",self.wallet,self.finance)["creditLimit"])
        call(c.a,"PUT",self.wallet,self.finance,{"billingMode":"PREPAID"},expect=204)
        call(c.b,"PUT",self.wallet,self.finance,{"billingMode":"POSTPAID"},expect=204)
        self.assertEqual("16",call(c.a,"GET",self.wallet,self.finance)["creditLimit"])
        rid=self.race("last-credit",402)
        wait_for(lambda: c.query(f"SELECT sale_amount FROM billing_request WHERE request_id='{rid}'"),
                 lambda v: v and float(v)==1,"posted receivable")
        self.assertEqual(402,self.invoke(c.b,"out-of-credit")[0])
        ref=str(uuid.uuid4())
        for _ in range(2):
            call(c.b,"PUT",self.wallet+"/receipts/"+ref,self.finance,{"amount":"1","currency":"CNY","reason":"payment"},expect=204)
        self.assertEqual(self.finance_id,c.query(f"SELECT operator_id FROM billing_credit_receipt WHERE reference='{ref}'"))
        self.assertEqual(200,self.invoke(c.a,"paid")[0])
        correction=str(uuid.uuid4())
        path="/admin/billing/requests/"+rid+"/adjustments/"+correction
        call(c.a,"PUT",path,self.finance,{"currency":"CNY","amount":"-1","reason":"contract correction"},expect=204)
        self.assertEqual(self.finance_id,c.query(f"SELECT operator_id FROM billing_adjustment WHERE id='{correction}'"))
        bill = call(c.b,"GET","/admin/billing/requests/"+rid,self.finance,
                    headers={"Accept":"application/vnd.llmgateway.control.v1+json"})
        self.assertEqual(self.finance_id,bill["adjustments"][0]["operatorId"])
        call(c.a,"PUT",self.wallet,self.finance,{"creditLimit":"0"},expect=204)
        self.assertEqual(402,self.invoke(c.b,"zero-credit")[0])
        call(c.b,"PUT",self.wallet,self.finance,{"creditLimit":"-1"},expect=204)
        self.assertEqual("-1",call(c.a,"GET",self.wallet,self.finance)["creditLimit"])
        self.set_cap(10000)

    def policy(self,**rules):
        call(self.cluster.control,"PUT","/portal/v1/api/account/keys/"+self.keyinfo["id"]+"/guardrails",self.session,rules,expect=204)

    def tpm(self):
        c=self.cluster
        # Pod A receives the socket directly. Pod B trusts that peer as a proxy and needs its forwarded client.
        allowed=["127.0.0.1","198.51.100.17"]
        proxy={"X-Forwarded-For":"198.51.100.17"}
        with ThreadPoolExecutor(max_workers=2) as pool:
            tpm=pool.submit(self.policy,tpmLimit=1764)
            ips=pool.submit(self.policy,allowedIps=allowed)
            tpm.result()
            ips.result()
        self.policy(rpmLimit=9999,budgetPeriod="monthly",budgetLimit="100000",budgetCurrency="CNY",allowedModels=[])
        self.policy(tpmLimit=None,allowedIps=None)
        def own_key():
            return next(k for k in call(c.b,"GET","/portal/v1/api/account/keys",self.session) if k["id"]==self.keyinfo["id"])
        self.policy(expiresAt="2099-01-01T00:00:00Z")
        self.policy(expiresAt=None)
        key=own_key()
        self.assertEqual(1764,key["tpmLimit"])
        self.assertEqual(set(allowed),set(key["allowedIps"]))
        self.assertIsNotNone(key["expiresAt"])
        self.policy(neverExpires=True)
        self.assertIsNone(own_key()["expiresAt"])
        # At 1,764 TPM each Pod has 147 tokens. The fixture reserves 144 and reports three.
        wait_for_key_rate(c.query, self.keyinfo["id"], "tpm", 294)
        tag = "last-tokens"
        gate = c.mock.gates[tag] = threading.Event()
        with ThreadPoolExecutor(max_workers=2) as workers:
            futures = [workers.submit(self.invoke, port, tag, proxy) for port in (c.a,c.b)]
            try:
                c.wait_calls(tag, 2)
                for port in (c.a,c.b):
                    self.assertEqual(429, self.invoke(port, "quota-in-flight", proxy)[0])
                self.assertFalse(c.seen("quota-in-flight"))
            finally:
                gate.set()
            results = [f.result() for f in futures]
        for status, rid in results:
            self.assertEqual(200, status)
            query = lambda: c.query(f"SELECT estimated||','||actual FROM customer_rate_token_window WHERE request_id='{rid}'")
            wait_for(query, lambda v: v=="144,3", "realized token use of each call")
        for port in (c.a, c.b):
            wait_for(lambda: self.invoke(port, "spare-tokens", proxy)[0], lambda status: status==200,
                     "each owner can reuse 144 tokens after billing receives the actual usage")
        self.assertFalse(c.seen("quota-in-flight"))
        self.policy(tpmLimit=-1,rpmLimit=-1,budgetLimit="-1",allowedIps=[])
        key=own_key()
        self.assertEqual((-1,-1,"-1",[]),(key["tpmLimit"],key["rpmLimit"],key["budgetLimit"],key["allowedIps"]))

    def source_ips(self):
        c=self.cluster
        wait_for_key_rate(c.query, self.keyinfo["id"], "tpm", "unset")
        self.policy(allowedIps=["198.51.100.16/28","2001:db8::1"])
        self.policy(rpmLimit=204,allowedIps=None)
        wait_for(lambda:self.invoke(c.a,"untrusted")[0],lambda s:s==403,"both snapshots applied")
        wait_for_key_rate(c.query, self.keyinfo["id"], "rpm", 34)
        h=lambda chain: {"X-Forwarded-For":chain}
        self.assertEqual(403,self.invoke(c.a,"direct-spoof",h("198.51.100.17"))[0])
        self.assertEqual(200,self.invoke(c.b,"allowed-v4",h("198.51.100.17"))[0])
        self.assertEqual(200,self.invoke(c.b,"allowed-v6",h("2001:db8::1, 127.0.0.1"))[0])
        for tag,chain in [("outside","198.51.100.32"),("spoofed-prefix","198.51.100.17, 203.0.113.1"),("bad-hop","example.invalid")]:
            self.assertEqual(403,self.invoke(c.b,tag,h(chain))[0])
            self.assertFalse(c.seen(tag))
        self.assertFalse(c.seen("direct-spoof"))
        for bad in ("localhost","198.51.100.3/33","2001:db8::1/129","031.2.3.4"):
            call(c.control,"PUT","/portal/v1/api/account/keys/"+self.keyinfo["id"]+"/guardrails",self.session,{"allowedIps":[bad]},expect=400)
        self.assertEqual(403,self.invoke(c.a,"still-denied")[0])

    def audit_sources_and_team_scope(self):
        c = self.cluster
        path = "/portal/v1/api/account"
        history = history_url(f"{path}/teams/{self.team}/audit-logs")
        call(c.a, "GET", history, self.session, expect=403)
        call(c.a, "PUT", f"/admin/accounts/teams/{self.team}/members/{self.user}", c.admin, {"teamAdmin": True}, expect=204)
        deep = call(c.a, "GET", history + "&page=10002&size=1", self.session, expect=400)
        self.assertIn("缩短时间范围", deep["message"])
        english = call(c.a, "GET", history + "&page=10002&size=1", self.session,
                       headers={"Accept-Language": "en"}, expect=400)
        self.assertIn("time window", english["message"])
        another_team = call(c.b, "POST", "/admin/accounts/teams", c.admin, {"name": "other-team"}, expect=201)["id"]
        call(c.b, "GET", history_url(f"{path}/teams/{another_team}/audit-logs"), self.session, expect=403)

        for port, expected in ((c.a, HOST), (c.b, "198.51.100.18")):
            forged = {"X-Forwarded-For": "198.51.100.18", "X-Gateway-Audit-Origin": "unverified"}
            key = call(port, "POST", path + "/keys", self.session, {"name": "private-key-label", "teamId": self.team},
                       headers=forged, expect=201)
            audit = history_url("/admin/v1/api/accounts/operator-audit?targetId=" + key["id"])
            rows = call(port, "GET", audit, c.admin)
            self.assertEqual([(expected, "api_key.created")], [(r["sourceIp"], r["action"]) for r in rows])
            team_rows = call(port, "GET", history, self.session)["items"]
            self.assertTrue(any(row["targetId"] == key["id"] for row in team_rows))
            for row in team_rows:
                self.assertFalse({"sourceIp", "route", "login", "requestId"} & row.keys())
            encoded = json.dumps(team_rows)
            self.assertNotIn(key["apiKey"], encoded)
            self.assertNotIn("private-key-label", encoded)

    def cached_portal_after_restore(self):
        c = self.cluster
        account = "/portal/v1/api/account"
        login = {"login": "portal-restore", "password": secrets.token_urlsafe(24)}
        user = call(c.control, "POST", "/admin/accounts/users", c.admin, login, expect=201)["id"]
        c.put(f"accounts/teams/{self.team}/members/{user}", None)
        old = call(c.control, "POST", account + "/login", body=login)["sessionToken"]
        call(c.control, "PUT", account + "/me/inference-visibility", old, {"visible": True}, expect=204)
        key_input = {"teamId": self.team, "name": "cached-portal"}
        first = call(c.control, "POST", account + "/keys", old, key_input, expect=201)
        key_rows = f"SELECT count(*),count(*) FILTER (WHERE NOT deleted) FROM account_api_key WHERE user_id='{user}' AND NOT diagnostic"
        self.assertEqual("1|1", c.query(key_rows))

        reads = (account + "/me", history_url(f"{account}/teams/{self.team}/inference-logs"),
                 f"/portal/v1/api/catalog/models?teamId={self.team}")
        # Setup above goes straight to Control. Both Gateways first cache this token below.
        warmed = time.monotonic()
        for port in (c.a, c.b):
            for path in reads:
                call(port, "GET", path, old)
        status = f"/admin/v1/api/accounts/users/{user}/status"
        call(c.a, "PUT", status, c.admin, {"status": "disabled", "reason": "portal session test"}, expect=204)
        call(c.b, "PUT", status, c.admin, {"status": "active"}, expect=204)

        rejected = []
        for node, port in (("gateway-a", c.a), ("gateway-b", c.b)):
            create = call(port, "POST", account + "/keys", old, key_input, expect=401)
            denied_reads = [call(port, "GET", path, old, expect=401)["code"] for path in reads]
            rejected.append({"node": node, "issueKey": create["code"], "me": denied_reads[0], "inference": denied_reads[1],
                             "teamCatalog": denied_reads[2]})
        elapsed = time.monotonic() - warmed
        self.assertLess(elapsed, 30, "The old portal session must be exercised inside the 30-second Gateway cache TTL")
        after_reject = c.query(key_rows)
        self.assertEqual("1|0", after_reject)
        fresh = call(c.a, "POST", account + "/login", body=login)["sessionToken"]
        self.assertNotEqual(old, fresh)
        for port in (c.a, c.b):
            for path in reads:
                call(port, "GET", path, fresh)
        issued = call(c.b, "POST", account + "/keys", fresh, key_input, expect=201)
        self.assertNotEqual(first["id"], issued["id"])
        after_new = c.query(key_rows)
        self.assertEqual("2|1", after_new)
        return {"oldSessionCodes": rejected, "cacheAgeUpperBoundSeconds": round(elapsed, 3),
                "totalAndActiveKeysAfterRejections": after_reject, "totalAndActiveKeysAfterNewLogin": after_new}

    def user_revocation(self):
        c = self.cluster
        operator = provision_operator(c.b, c.admin, "customer", ["accounts"], self.user)["sessionToken"]
        users = "/admin/v1/api/accounts/users/" + self.user
        operators = "/admin/v1/api/accounts/operators"
        me = "/portal/v1/api/account/me"
        who = "/admin/v1/api/auth/session"
        def diagnostic_id():
            return next(row["diagnosticKeyId"] for row in call(c.a, "GET", operators, c.admin) if row["userId"] == self.user)
        original = diagnostic_id()
        for port in (c.a, c.b):
            call(port, "GET", me, self.session)
            call(port, "GET", who, operator)
            wait_for_model_key(port, self.key)
        call(c.b, "GET", users, operator, expect=403)
        call(c.b, "PATCH", users, c.admin, {"displayName": "Customer"}, expect=204)
        self.assertEqual("Customer", call(c.a, "GET", users, c.admin)["displayName"])
        call(c.a, "PUT", users + "/status", c.admin, {"status": "disabled", "reason": "test"}, expect=204)

        def rejected(port, path, credential):
            connection = http.client.HTTPConnection(HOST, port, timeout=3)
            try:
                connection.request("GET", path, headers={"Authorization": "Bearer " + credential})
                response = connection.getresponse()
                payload = response.read()
                return (json.loads(payload)["code"] if path != "/gateway/v1/models" else response.status) == 401
            finally:
                connection.close()
        for port in (c.a, c.b):
            self.assertTrue(rejected(port, me, self.session), "disabled profile remained visible")
        for port in (c.a, c.b):
            for path, credential in ((who, operator), ("/gateway/v1/models", self.key)):
                wait_for(lambda: rejected(port, path, credential), bool, "revocation of " + path, timeout=35)
        call(c.a, "PUT", users + "/status", c.admin, {"status": "active"}, expect=204)
        for port in (c.a, c.b):
            self.assertTrue(rejected(port, me, self.session))
            self.assertTrue(rejected(port, who, operator))
            self.assertTrue(rejected(port, "/gateway/v1/models", self.key))
        self.assertIsNone(diagnostic_id())
        call(c.b, "PUT", f"{operators}/{self.user}/status", c.admin, {"enabled": True}, expect=204)
        fresh = diagnostic_id()
        self.assertIsNotNone(fresh)
        self.assertNotEqual(original, fresh)
        owner = "/admin/v1/api/accounts/keys/{}/owner"
        self.assertTrue(call(c.b, "GET", owner.format(original), c.admin)["revoked"])
        self.assertFalse(call(c.b, "GET", owner.format(fresh), c.admin)["revoked"])

    def public_login_budget(self):
        c = self.cluster
        before = c.query("SELECT count(*) FROM operator_audit")
        path = "/portal/v1/api/account/login"
        fields = {"login": "customer", "password": "incorrect-fixture-password"}
        headers = {"X-Forwarded-For": "198.51.100.71"}
        # Crossing a fixed minute boundary during BCrypt opens a new window.
        for _ in range(5):
            conn = http.client.HTTPConnection(HOST, c.b, timeout=5)
            try:
                conn.request("POST", path, json.dumps(fields), {"Content-Type": "application/json", **headers})
                response = conn.getresponse()
                self.assertEqual(200, response.status)
                code = json.loads(response.read())["code"]
            finally:
                conn.close()
            if code == 429:
                break
            self.assertEqual(401, code)
        else:
            self.fail("Expected the per-source budget to return 429")
        call(c.b, "POST", path, body=fields, headers={"X-Forwarded-For": "198.51.100.72"}, expect=401)
        self.assertEqual(before, c.query("SELECT count(*) FROM operator_audit"))


if __name__=="__main__":
    unittest.main()
