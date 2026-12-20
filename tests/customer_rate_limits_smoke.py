"""Two real Gateways sharing customer RPM and TPM with PostgreSQL and a gated loopback provider."""
import json
import secrets
import threading
import time
import traceback
import unittest
import uuid
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from contextlib import ExitStack
from datetime import datetime, timezone
from urllib.parse import urlencode

from accounts_smoke import call, postgres, wait_for_model_key
from channel_routing_smoke import Cluster, supplier
from chat_chain_smoke import ROOT, post
from local_mode_smoke import wait_for


class CustomerRateLimits(unittest.TestCase):
    def test_shared_team_and_member(self):
        root = ROOT / "logs" / "customer-rate-limits" / (time.strftime("%Y%m%d-%H%M%S")+"-"+uuid.uuid4().hex[:6])
        root.mkdir(parents=True)
        print("Artifacts:", root, flush=True)
        try:
            with postgres(retain_on_failure=root) as (db, container, cli), supplier(root) as mock, ExitStack() as stack:
                def query(sql):
                    return cli("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)
                self.c = Cluster(root, stack, db, query, mock)
                self.prepare()
                for check in (self.midnight_members, self.rpm, self.tpm, self.only_key):
                    check()
                    with (root/"results.jsonl").open("a", encoding="utf-8") as result:
                        print(json.dumps({"check": check.__name__, "result": "passed"}), file=result)
        except BaseException:
            (root/"failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
            raise

    def team(self, name):
        c = self.c
        team = call(c.control, "POST", "/admin/accounts/teams", c.admin, {"name":name, "billingMode":"POSTPAID"}, expect=201)["id"]
        c.put("accounts/teams/"+team+"/models", {"models":["route-fast"]})
        return team

    def user(self, name):
        password = secrets.token_urlsafe(24)
        user = call(self.c.control, "POST", "/admin/accounts/users", self.c.admin, {"login":name, "password":password}, expect=201)["id"]
        session = call(self.c.control, "POST", "/portal/v1/api/account/login", body={"login":name,"password":password})["sessionToken"]
        return user, session

    def key(self, team, session, name):
        return call(self.c.control, "POST", "/portal/v1/api/account/keys", session, {"name":name, "teamId":team}, expect=201)["apiKey"]

    def prepare(self):
        c = self.c
        c.put("catalog/models/native", {"vendorId":"test","displayName":"Rate fixture","category":"chat","contextWindow":128,"maxOutputTokens":16})
        self.main = self.team("limited")
        other = self.team("other")
        user, session = self.user("rate-member")
        colleague, theirs = self.user("rate-colleague")
        for team, member in ((self.main,user), (self.main,colleague), (other,user)):
            c.put(f"accounts/teams/{team}/members/{member}", None)
        self.login_session=session
        self.member=user
        self.first = self.key(self.main, session, "one")
        self.second = self.key(self.main, session, "two")
        self.colleague = self.key(self.main, theirs, "three")
        self.team_limits = f"/admin/v1/api/accounts/teams/{self.main}/customer-rate-limits"
        self.member_limits = f"/admin/v1/api/accounts/teams/{self.main}/members/{user}/customer-rate-limits"
        self.assertEqual({"rpmLimit":-1, "tpmLimit":-1}, call(c.a, "GET", self.team_limits, c.admin))
        call(c.a, "PUT", self.member_limits, session, {"rpmLimit":6}, expect=401)
        # The page envelope exposes the violated rule and field in message, with a numeric business code.
        invalid = call(c.b, "PUT", self.member_limits, c.admin, {"rpmLimit":0}, expect=400)
        self.assertEqual("每分钟限额须为正数，填 -1 可移除限制。（rpmLimit）", invalid["message"])
        english = call(c.b, "PUT", self.member_limits, c.admin, {"rpmLimit":0}, headers={"Accept-Language":"en"}, expect=400)
        self.assertEqual("Use a positive limit per minute or -1 to remove it (rpmLimit)", english["message"])
        self.assertEqual({"rpmLimit":-1, "tpmLimit":-1}, call(c.a, "GET", self.member_limits, c.admin))
        self.set_rule(self.team_limits, rpmLimit=12)
        self.set_rule(self.member_limits, rpmLimit=6)
        self.other_team=other
        self.outside = self.key(other, session, "refresh-barrier")
        for port in (c.a,c.b):
            wait_for_model_key(port,self.outside)

    def set_rule(self, path, **patch):
        call(self.c.a, "PUT", path, self.c.admin, patch, expect=204)

    def midnight_members(self):
        query = self.c.query
        wait_for(lambda: query("SELECT count(DISTINCT boot_id) FROM customer_rate_node WHERE NOT deleted AND "
                               "last_update_time>clock_timestamp()-interval '25 seconds'"),
                 lambda count: count == "2", "both Gateway rate heartbeats")
        start = int(query("SELECT floor(extract(epoch FROM clock_timestamp())/10)::bigint"))
        query("""INSERT INTO customer_rate_node(boot_id,heartbeat_day,callback_url,last_update_time)
            SELECT boot_id,heartbeat_day-1,callback_url,clock_timestamp() FROM customer_rate_node
            WHERE heartbeat_day=(SELECT max(heartbeat_day) FROM customer_rate_node)
            ON CONFLICT(boot_id,heartbeat_day) DO UPDATE SET last_update_time=excluded.last_update_time""")
        owners = wait_for(lambda: query(f"SELECT cardinality(owners) FROM customer_rate_epoch WHERE bucket>{start} "
                                        "ORDER BY bucket LIMIT 1"), bool, "first allocation with both heartbeat days")
        self.assertEqual("2", owners)

    def invoke(self, port, key, tag):
        body = {"model":"route-fast","messages":[{"role":"user","content":tag}],"max_tokens":16}
        sent_at = time.time()
        with post(port, "/gateway/v1/chat/completions", body, {"Authorization":"Bearer "+key}) as reply:
            status, rid = reply.status, reply.getheader("X-Request-Id")
            issued = uuid.UUID(rid)
            self.assertEqual(7,issued.version)
            issued_at = (issued.int >> 80)/1000
            self.assertTrue(sent_at-1 <= issued_at <= time.time()+1)
            raw = reply.read()
            if status == 429:
                self.assertIn(json.loads(raw)["error"]["message"], {"Customer request rate limit reached", "Customer token limit reached"})
        return status, rid

    def fresh_bucket(self):
        elapsed = float(self.c.query("SELECT mod(extract(epoch FROM clock_timestamp()),10)"))
        if elapsed > 1:
            time.sleep(10.1 - elapsed)

    def last_slot(self, keys, tag):
        self.fresh_bucket()
        gate = self.c.mock.gates[tag] = threading.Event()
        start = threading.Barrier(2)
        def invoke(port, key):
            start.wait(timeout=5)
            return self.invoke(port, key, tag)
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures = [pool.submit(invoke, port, key) for port,key in zip((self.c.a,self.c.b),keys)]
            try:
                early,_ = wait(futures, timeout=6, return_when=FIRST_COMPLETED)
                self.assertEqual([429],[f.result()[0] for f in early])
                self.c.wait_calls(tag)
                self.assertEqual(["fast"], self.c.seen(tag))
            finally:
                gate.set()
            results = [f.result() for f in futures]
        self.assertEqual([200,429],sorted(status for status,_ in results))
        return next((rid,port) for (status,rid),port in zip(results,(self.c.a,self.c.b)) if status==200)

    def rule(self, scope, metric, value):
        sql=(f"SELECT coalesce(quotas->'grants'->'{scope}'->>'{metric}','') FROM customer_rate_epoch "
             "WHERE bucket=floor(extract(epoch FROM clock_timestamp())/10)::bigint AND cardinality(owners)=2")
        wait_for(lambda:self.c.query(sql),lambda actual:actual==str(value//6),"two Gateways have the requested rate rule",timeout=30)

    def rpm(self):
        self.rule("member/"+self.main+"/"+self.member,"rpm",6)
        _,winner=self.last_slot((self.first,self.second), "member-rpm")
        other=self.c.a if winner==self.c.b else self.c.b
        self.assertEqual(200,self.invoke(other,self.colleague,"team-last")[0])
        self.assertEqual(429,self.invoke(winner,self.colleague,"team-full")[0])
        self.assertEqual(200,self.invoke(self.c.b,self.outside,"different-team")[0])
        self.assertEqual([],self.c.seen("team-full"))
        self.set_rule(self.team_limits,rpmLimit=-1,tpmLimit=1764)
        self.set_rule(self.member_limits,rpmLimit=-1,tpmLimit=1764)
        self.set_rule(self.team_limits,tpmLimit=None)
        self.assertEqual({"rpmLimit":-1,"tpmLimit":1764},call(self.c.b,"GET",self.team_limits,self.c.admin))

    def tpm(self):
        c=self.c
        self.rule("team/"+self.main,"tpm",1764)
        self.fresh_bucket()
        start_bucket=c.query("SELECT floor(extract(epoch FROM clock_timestamp())/10)")
        tag="held-estimates"
        gate=c.mock.gates[tag]=threading.Event()
        ports=[c.a,c.a,c.b,c.b]
        with ThreadPoolExecutor(max_workers=4) as pool:
            futures=[pool.submit(self.invoke,port,key,tag) for port,key in zip(ports,[self.first,self.second,self.first,self.second])]
            try:
                wait_for(lambda:sum(f.done() for f in futures),lambda n:n==2,"one refusal on each Gateway")
                self.assertEqual([429,429],[f.result()[0] for f in futures if f.done()])
                wait_for(lambda:len(c.seen(tag)),lambda n:n==2,"one provider call from each Gateway")
            finally:
                gate.set()
            results=[f.result() for f in futures]
        self.assertEqual([200,200,429,429],sorted(status for status,_ in results))
        rid=next(rid for status,rid in results if status==200)
        query=lambda:c.query(f"SELECT estimated||','||actual FROM customer_rate_token_window WHERE request_id='{rid}'")
        wait_for(query,lambda value:value=="144,3","estimated input and output replaced by actual supplier tokens")
        call(c.b,"POST",f"/admin/v1/api/billing/requests/{rid}/recheck",c.admin,expect=204)
        self.assertEqual("144,3",query())
        wait_for(lambda:self.invoke(c.a,self.colleague,"actual-frees-space")[0],lambda code:code==200,"same-window actual frees the local share")
        self.assertEqual(start_bucket,c.query("SELECT floor(extract(epoch FROM clock_timestamp())/10)"))

    def only_key(self):
        c=self.c
        credentials=call(c.control,"POST","/portal/v1/api/account/keys",self.login_session,
                         {"teamId":self.other_team,"name":"key-cap","rpmLimit":12,"tpmLimit":1704},expect=201)
        key=credentials["apiKey"]
        self.rule("key/"+credentials["id"],"tpm",1704)
        self.fresh_bucket()
        # Each Pod owns one RPM and 142 tokens. A 144-token request is too large even at zero use.
        rejected = {}
        for port in (c.a,c.b):
            for tag, reason in (("too-large", "tpm_exhausted"), ("depleted-rpm", "rpm_exhausted")):
                status, request = self.invoke(port,key,tag)
                self.assertEqual(429,status)
                rejected[request] = reason
        self.assertEqual([],c.seen("too-large"))
        self.assertEqual(200,self.invoke(c.a,self.outside,"no-key-limit")[0])
        key_id = str(uuid.UUID(credentials["id"]))
        def history():
            end = int(time.time()) // 10 * 10
            period = urlencode({label: datetime.fromtimestamp(value, timezone.utc).isoformat()
                                for label, value in (("from", end - 3600), ("to", end))})
            return call(c.a,"GET",f"/admin/v1/api/analytics/customer-rates/{key_id}?{period}",c.admin)["points"]
        points = wait_for(history,lambda rows:sum(p["responses429"] for p in rows)==4,
                          "two TPM and two local RPM rejections attributed to the same Key",timeout=25)
        self.assertEqual(4,sum(p["requests"] for p in points))
        self.assertEqual(4, len(rejected))
        for request, reason in rejected.items():
            stored = call(c.control, "GET", "/admin/observability/requests/" + request, c.admin)
            error, = [event for event in stored["events"] if event["event"] == "gateway_request_error"]
            self.assertEqual(("customer_rate", reason, 429),
                             (error["failureStage"], error["failureCode"], error["httpStatus"]))


if __name__ == "__main__":
    unittest.main()
