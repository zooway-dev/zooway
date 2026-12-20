"""Four real JVMs share one disposable PG. No external model or telemetry service is contacted."""
import http.client
import secrets
import unittest
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode
from uuid import uuid4
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from pathlib import Path

from accounts_smoke import call, issue_model_key, postgres
from chat_chain_smoke import HOST, fake_deepseek, post, service, service_directory
from control_modes_smoke import unused_port
from local_mode_smoke import wait_for


class RuntimeNodeSmoke(unittest.TestCase):
    def test_real_jvms_private_sampling_across_topologies_and_tenant_publications(self):
        with ExitStack() as stack:
            directory = Path(stack.enter_context(service_directory()))
            env, _, _ = stack.enter_context(postgres(retain_on_failure=directory))
            upstream = stack.enter_context(fake_deepseek())
            admin, token, metrics = (secrets.token_urlsafe(32) for _ in range(3))
            base = dict(env, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                        JAVA_TOOL_OPTIONS="-Duser.timezone=America/Los_Angeles",
                        ZOOWAY_NODE_SAMPLE_INTERVAL="1s", ZOOWAY_METRICS_TOKEN=metrics,
                        GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL="1s",
                        CONTROL_CATALOG_REFRESH_INTERVAL="250ms", DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}",
                        DEEPSEEK_API_KEY="loopback-only")

            def launch(module, name, controlled_shutdown=False, **options):
                root = directory / name
                root.mkdir()
                return stack.enter_context(service(module, dict(base, ZOOWAY_INSTANCE_ID=name, **options), root,
                                                   real_catalog=True, controlled_shutdown=controlled_shutdown))

            private = unused_port()
            # Distinguish the embedded override from the standalone Control default in the same node report.
            embed = launch("gateway", "all-in-one", GATEWAY_CONTROL_EMBEDDED_PORT=str(private),
                           CONTROL_ACCOUNTS_MAX_POOL_SIZE="8")
            first = wait_for(lambda: call(embed,"GET","/admin/cluster/nodes",admin),
                             lambda page: page["deployMode"] == "embedded", "one embedded JVM")
            full = first["nodes"][0]
            self.assertEqual("America/Los_Angeles",first["timeZone"])
            self.assertEqual(first["timeZone"],call(embed,"GET","/admin/v1/api/auth/session",admin)["timeZone"])
            self.assertTrue(full["series"][0]["t"].endswith(("-08:00","-07:00")))
            self.assertEqual(["gateway","protocol","control"],full["modules"])
            self.assertEqual(8, full["control"]["hikariMain"]["max"])
            self.assertGreater(full["control"]["hikariMain"]["acquireSamples"],0)
            self.assertGreaterEqual(full["control"]["hikariMain"]["acquireP99Ms"],0)
            self.assertEqual(3, full["control"]["hikariGrant"]["max"])

            ctrl = launch("control","standalone-control")
            control_url = f"http://{HOST}:{ctrl}"
            call(ctrl,"PUT","/admin/catalog/providers/deepseek-official",admin,
                 {"name":"Loopback", "baseUrl":base["DEEPSEEK_BASE_URL"], "apiKeyEnv":"DEEPSEEK_API_KEY"},expect=204)
            publication = call(ctrl,"GET","/admin/catalog/publications/deepseek-flash",admin)
            call(ctrl,"PUT","/admin/provider-concurrency/loopback",admin,
                 {"endpoints":[e["endpointId"] for e in publication["endpoints"]],"total":100},expect=204)
            protocol = launch("protocol","standalone-protocol",CONTROL_BASE_URL=control_url)
            gateway, process = launch("gateway","standalone-gateway",controlled_shutdown=True,GATEWAY_CONTROL_MODE="remote",GATEWAY_CONTROL_BASE_URL=control_url,
                             GATEWAY_PROTOCOL_MODE="remote",GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}",
                             # The live view exposes only the last sample. Deliver four samples before the 3s pool timeout.
                             ZOOWAY_NODE_SAMPLE_INTERVAL="500ms",
                             ZOOWAY_HTTP_INTERNAL_MAX_CONNECTIONS="1")
            key = issue_model_key(gateway, admin, ["deepseek-flash"])
            reply = call(gateway,"POST","/gateway/v1/chat/completions",key,{"model":"deepseek-flash","messages":[{"role":"user","content":"fixture"}]})
            self.assertEqual("hello",reply["choices"][0]["message"]["content"])
            self.assertFalse(upstream.calls.empty())
            def observed(page):
                rows = {r["instance"]:r for r in page["nodes"]}
                return len(rows) == 4 and len(rows["standalone-protocol"]["series"]) > 1 and rows["standalone-protocol"]["netty"]["clientPools"]
            page = wait_for(lambda: call(embed,"GET","/admin/cluster/nodes",admin),observed,"separate JVMs and real Netty pool")
            self.assertEqual("hybrid",page["deployMode"])
            nodes = {r["instance"]:r for r in page["nodes"]}
            self.assertEqual(4,len({node["bootId"] for node in nodes.values()}))
            self.assertEqual(["gateway"],nodes["standalone-gateway"]["modules"])
            self.assertEqual(["protocol"],nodes["standalone-protocol"]["modules"])
            self.assertEqual(["control"],nodes["standalone-control"]["modules"])
            self.assertEqual(16, nodes["standalone-control"]["control"]["hikariMain"]["max"])
            for item in nodes.values():
                self.assertGreater(item["jvm"]["threads"]["live"],0)
                self.assertGreater(item["jvm"]["heapUsedMb"],0)
                self.assertTrue(item["jvm"]["namedPools"])
            self.assertTrue(page["prometheusExposed"])
            self.assertEqual(set(nodes),{n["instance"] for n in call(gateway,"GET","/admin/cluster/nodes",admin)["nodes"]})
            call(ctrl,"PUT","/internal/observability/nodes",admin,{},expect=401)
            call(gateway,"PUT","/internal/observability/nodes",token,{},expect=404)
            for port in (ctrl,gateway,protocol,embed):
                with closing(http.client.HTTPConnection(HOST,port,timeout=5)) as conn:
                    conn.request("GET","/internal/metrics",headers={"Authorization":"Bearer "+metrics})
                    with conn.getresponse() as response:
                        self.assertEqual(200,response.status)
                        text = response.read()
                        self.assertIn(b"zooway_node_jvm_heap_used_mb ",text)
                        if port == protocol:
                            self.assertIn(b'zooway_node_netty_client_pools_active{pool="',text)
            self.check_stream_count(gateway,embed,admin,key,upstream)
            self.check_retired_node(ctrl, token, (embed, gateway), admin)
            self.check_publication_paths(embed,gateway,admin)
            self.check_shutdown_samples(gateway,process,embed,admin,key,upstream)

    def check_shutdown_samples(self, gateway, process, observer, admin, key, upstream):
        def count():
            page = call(observer,"GET","/admin/v1/api/cluster/nodes",admin)
            node = next(n for n in page["nodes"] if n["instance"] == "standalone-gateway")
            return len(node["series"])
        upstream.stream.allow_usage.clear()
        body = {"model":"deepseek-flash","stream":True,"messages":[{"role":"user","content":"draining"}]}
        try:
            with post(gateway,"/gateway/v1/chat/completions",body,{"Authorization":"Bearer "+key}) as stream:
                self.assertIn(b"first token",stream.readline())
                before = count()
                process.stdin.close()
                current = wait_for(count,lambda n:n>before,"first report during graceful shutdown")
                for _ in range(3):
                    observed = wait_for(count,lambda n:n>current,"next single sample while SSE is open")
                    self.assertEqual(current+1,observed)
                    current = observed
                self.assertIsNone(process.poll())
        finally:
            upstream.stream.allow_usage.set()
        self.assertEqual(0,process.wait(timeout=45))

    def check_retired_node(self, control, token, gateways, admin):
        incident = (datetime.now(timezone.utc) - timedelta(days=2)).replace(microsecond=0)
        boot = str(uuid4())
        sample = {"bootId":boot, "sampledAt":incident.isoformat(), "modules":["protocol"],
                  "data":{"instance":"retired-protocol", "hostMetrics":{"cpuPct":94}, "jvm":{"heapUsedMb":108}}}
        for _ in range(2):
            call(control, "PUT", "/internal/observability/nodes", token, sample, expect=204)
        path = "/admin/v1/api/cluster/nodes"
        window = urlencode({"from":(incident-timedelta(minutes=5)).isoformat(), "to":(incident+timedelta(minutes=5)).isoformat()})
        for gateway in gateways:
            overview = call(gateway, "GET", path, admin)
            retired = next(row for row in overview["nodes"] if row["bootId"] == boot)
            self.assertEqual(("offline", 94), (retired["status"], retired["series"][0]["cpu"]))
            history = call(gateway, "GET", path+"?"+window, admin)
            self.assertEqual((72, "raw"), (history["retentionHours"], history["seriesMode"]))
            row, = history["nodes"]
            point, = row["series"]
            self.assertEqual((boot, 94, 108), (row["bootId"], point["cpu"], point["heapMb"]))

    def check_stream_count(self,gateway,observer,admin,key,upstream):
        def gateways_and_protocols():
            page = call(gateway,"GET","/admin/cluster/nodes",admin)
            return {r["instance"]:r["netty"] for r in page["nodes"] if r.get("netty")}
        def streams():
            return {name:n["httpServer"]["sseStreams"] for name,n in gateways_and_protocols().items()}
        def pools():
            return gateways_and_protocols()["standalone-gateway"]["clientPools"]
        def provider_usage():
            return call(observer,"GET","/admin/provider-concurrency",admin)["loopback"]["liveUsage"]
        body = {"model":"deepseek-flash","stream":True,"messages":[{"role":"user","content":"stream"}]}
        with ThreadPoolExecutor(max_workers=1) as worker:
            try:
                with post(gateway,"/gateway/v1/chat/completions",body,{"Authorization":"Bearer "+key}) as response:
                    self.assertEqual(200,response.status)
                    self.assertIn(b"first token",response.readline())
                    measured = wait_for(provider_usage,lambda u:u["inFlight"]==1 and u["pods"]==2,"provider sample across gateways")
                    self.assertIsNotNone(measured["sampledAt"])
                    wait_for(streams, lambda counts: counts.get("standalone-protocol")==1 and counts.get("standalone-gateway")==1,
                             "a committed SSE on each wire")
                    queued = worker.submit(call,gateway,"POST","/gateway/v1/chat/completions",key,dict(body,stream=False))
                    wait_for(pools,lambda items:any((p.get("pending") or 0) > 0 for p in items),"a real queued connection")
            finally:
                upstream.stream.allow_usage.set()
            self.assertEqual("hello",queued.result()["choices"][0]["message"]["content"])
        wait_for(pools,lambda items:any((p.get("acquireP99Ms") or 0) > 0 for p in items),"recorded connection acquisition P99")
        wait_for(streams, lambda counts: all(v == 0 for v in counts.values()), "SSE release after disconnect")
        wait_for(provider_usage,lambda u:u["inFlight"]==0,"provider sample after final usage")

    def check_publication_paths(self, embed, remote, admin):
        a = {"title":"Public","content":"Initial public notice","level":"info","scope":"all","active":True}
        banner = call(embed,"PUT","/admin/announcements",admin,a)["id"]
        call(embed,"PUT","/admin/announcements",admin,dict(a,title="Signed-in",scope="authenticated"))
        self.assertEqual([banner],[item["id"] for item in call(remote,"GET","/portal/v1/api/announcements/active")["items"]])
        team = call(embed,"POST","/admin/accounts/teams",admin,{"name":"studio"},expect=201)["id"]
        password = secrets.token_urlsafe(22)
        user = call(embed,"POST","/admin/accounts/users",admin,{"login":"fixture","password":password},expect=201)["id"]
        call(embed,"PUT",f"/admin/accounts/teams/{team}/members/{user}",admin,expect=204)
        session = call(remote,"POST","/portal/v1/api/account/login",body={"login":"fixture","password":password})["sessionToken"]
        self.assertEqual("America/Los_Angeles",call(remote,"GET","/portal/v1/api/account/me",session)["timeZone"])
        self.assertEqual(2,call(remote,"GET","/portal/v1/api/announcements/active",session)["total"])
        voucher = call(embed,"POST","/admin/redemptions/batch",admin,{"amount":"9","prefix":"T","label":"Test","count":1})[0]["code"]
        for port in (embed,remote):
            call(port,"POST",f"/portal/v1/api/account/teams/{team}/redemptions/redeem",session,{"code":voucher})
        self.assertEqual("9",call(remote,"GET",f"/portal/v1/api/account/teams/{team}/wallet",session)["balance"])
        mail = call(embed,"POST","/admin/inbox/send",admin,{"category":"ops","title":"Ops","content":"Team","targetScope":"team:"+team})
        self.assertEqual(2,call(remote,"GET","/portal/v1/api/account/inbox/unread-count",session)["unread"])
        call(remote,"POST",f"/portal/v1/api/account/inbox/{mail['id']}/read",session,expect=204)
        sent = call(embed,"GET","/admin/inbox",admin)["items"]
        self.assertEqual(1,next(c["readCount"] for c in sent if c["id"] == mail["id"]))
        release = {"title":"Feature","date":"2026-11-26","summary":"Runtime","category":"feature","version":"1","published":False}
        rid = call(embed,"PUT","/admin/changelog",admin,release)["id"]
        self.assertEqual(0,call(remote,"GET","/portal/v1/api/catalog/changelog")["total"])
        call(embed,"PUT","/admin/changelog",admin,dict(release,id=rid,published=True))
        self.assertEqual(rid,call(remote,"GET","/portal/v1/api/catalog/changelog?category=feature")["items"][0]["id"])


if __name__ == "__main__":
    unittest.main()
