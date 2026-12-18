"""Two real Control processes share one PG while only the external process writes audit details to ES."""
import hashlib
import json
import os
import secrets
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timezone, timedelta
from urllib.parse import urlencode

from accounts_smoke import call, history_bounds, postgres
from chat_chain_smoke import HOST, ROOT, service
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from observability_backends_smoke import docker, ready


def send(control, token, role, events, node):
    data = b"".join(json.dumps(e,ensure_ascii=False).encode()+b"\n" for e in events)
    path = f"/internal/observability/logs/{role}/{node}/trace/" + hashlib.sha256(data).hexdigest()
    if transfer(control,"PUT",path,token,0,data) != (204,len(data)):
        raise AssertionError(f"{role} trace did not commit")


def identity(port, admin):
    login, password = secrets.token_hex(8), secrets.token_urlsafe(24)
    user = call(port,"POST","/admin/accounts/users",admin,{"login":login,"password":password},expect=201)["id"]
    team = call(port,"POST","/admin/accounts/teams",admin,{"name":login,"billingMode":"POSTPAID"},expect=201)["id"]
    call(port,"PUT",f"/admin/accounts/teams/{team}/members/{user}",admin,expect=204)
    session = call(port,"POST","/portal/v1/api/account/login",body={"login":login,"password":password})["sessionToken"]
    key = call(port,"POST","/portal/v1/api/account/keys",session,{"teamId":team,"name":"trace-fixture"},expect=201)["id"]
    return {"userId":user,"teamId":team,"keyId":key},session


def traced(rid, owner, at, *, selected, ttft, status, retry=False):
    base = dict(schemaVersion=2,api="messages",publicModel="example",requestId=rid,attemptId="final",timestamp=at.isoformat())
    routes = [dict(base,**owner,event="gateway_route_selected",service="gateway",endpointId=selected,businessId="blue")]
    if retry:
        routes.insert(0,dict(routes[0],attemptId="first",endpointId="failover-a"))
    finished = dict(base,**owner,event="gateway_request_finished",service="gateway",httpStatus=status,durationMs=ttft+15)
    measured = dict(base,event="upstream_attempt_finished",service="protocol",providerId="provider-b",endpointId=selected,
                    ttftMs=ttft,streaming=True,usageFinal=True,reconciliation={"status":"consistent","inputTokens":7,
                    "cacheHitTokens":2,"cacheMissTokens":5,"outputTokens":3,"totalTokens":10})
    return routes,finished,measured


class TraceTransition(unittest.TestCase):
    def test_projection_ownership_alerts_and_mixed_history(self):
        work = ROOT/"logs"/"trace-es-transition"/uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Trace evidence:",work,flush=True)
        existing = os.getenv("TRACE_TEST_ES_PORT")
        es_id = ""
        if existing:
            es = int(existing)
        else:
            es_id = docker("run","-d","-p","127.0.0.1::9200","-e","discovery.type=single-node","-e",
                           "xpack.security.enabled=false","-e","ES_JAVA_OPTS=-Xms384m -Xmx384m",
                           "docker.elastic.co/elasticsearch/elasticsearch:9.5.5")
            es = int(docker("port",es_id,"9200/tcp").splitlines()[0].rsplit(":",1)[1])
            (work/"es-container.txt").write_text(es_id)
        ready(es,"/_cluster/health?wait_for_status=yellow")
        with ExitStack() as stack:
            db, pgid, cli = stack.enter_context(postgres(retain_on_failure=work))
            def sql(statement):
                return cli("exec",pgid,"psql","-U","postgres","-d","llm_gateway","-Atc",statement)
            admin,token = secrets.token_urlsafe(32),secrets.token_urlsafe(32)
            prefix = "trace-"+uuid.uuid4().hex[:12]
            env = dict(db,CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                       CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix,CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}",
                       CONTROL_ALERTS_INTERVAL="PT1S",CONTROL_ALERTS_DELIVERY_INTERVAL="PT1H")
            for path in ("pg","es"): (work/path).mkdir()
            local = stack.enter_context(service("control",dict(env,CONTROL_OBSERVABILITY_MODE="control"),work/"pg"))
            remote = stack.enter_context(service("control",dict(env,CONTROL_OBSERVABILITY_MODE="elk"),work/"es"))
            owner,session = identity(remote,admin)
            team = owner["teamId"]
            colleague,other_session = identity(remote,admin)
            call(remote,"PUT",f"/admin/accounts/teams/{team}/members/{colleague['userId']}",admin,expect=204)
            at = datetime.now(timezone.utc)-timedelta(seconds=4)
            ids = [str(uuid.uuid4()) for _ in range(2)]
            first = traced(ids[0],owner,at,selected="legacy",ttft=20,status=200)
            second = traced(ids[1],owner,at+timedelta(seconds=1),selected="ES-B",ttft=87,status=503,retry=True)
            send(local,token,"gateway",[*first[0],first[1]],"legacy")
            send(local,token,"protocol",[first[2]],"legacy")
            original_count = int(sql("SELECT count(*) FROM report_trace_event"))
            send(remote,token,"protocol",[second[2]],"external")
            self.assertEqual("f",sql(f"SELECT finished FROM report_model_request WHERE request_id='{ids[1]}'"))
            with_params = "/admin/observability/requests?" + urlencode(history_bounds()) + "&"
            self.assertEqual(1,call(remote,"GET",with_params+"includeEvents=false",admin)["total"])
            send(remote,token,"gateway",[second[1]],"external")
            before_route = call(remote,"GET","/admin/analytics/overview?range=15m&endpointId=ES-B",admin)
            self.assertEqual(1,before_route["summary"]["count5xx"])
            self.assertEqual(1,before_route["diagnosis"]["affectedEndpoints"])
            send(remote,token,"gateway",second[0],"external")
            # A copied source reruns the PG merge and ES create/summary against the identical receipt.
            send(remote,token,"gateway",second[0],"resend")
            send(remote,token,"protocol",[second[2]],"resend")
            call(es,"POST",f"/{prefix}-*/_refresh")
            self.assertEqual(original_count,int(sql("SELECT count(*) FROM report_trace_event")))
            self.assertEqual("2|2",sql("SELECT count(*),count(*) FILTER (WHERE finished) FROM report_model_request"))
            for process in (local,remote):
                found = call(process,"GET",with_params+"sort=ttft_desc&includeEvents=true",admin)
                self.assertEqual(list(reversed(ids)),[r["requestId"] for r in found["items"]])
                self.assertEqual(7,len(found["events"]))
                for params, expected in [({"endpointId":"failover-a"},[ids[1]]),({"businessId":"BluE"},ids),
                                         ({"stream":"true","publicModel":"example"},ids),({"stream":"false"},[])]:
                    items = call(process,"GET",with_params+urlencode(params),admin)["items"]
                    self.assertCountEqual(expected,[i["requestId"] for i in items])
                for rid,t in zip(ids,(20,87)):
                    timing = call(process,"GET",f"/portal/v1/api/account/teams/{team}/analytics/requests/{rid}/timing",session)
                    self.assertEqual({"ready":True,"ttftMs":t},timing)
                    other = call(process,"GET",f"/portal/v1/api/account/teams/{team}/analytics/requests/{rid}/timing",other_session)
                    self.assertEqual({"ready":False,"ttftMs":-1},other)
                    rows = call(process,"GET",f"/admin/observability/requests/{rid}",admin)["events"]
                    self.assertEqual(t,next(e["ttftMs"] for e in rows if e["event"]=="upstream_attempt_finished"))
                observed = call(process,"GET","/admin/observability/events?"+urlencode(history_bounds() | {"teamId":team,"endpointId":"ES-B"}),admin)
                self.assertEqual({"gateway_route_selected","upstream_attempt_finished"},{e["event"] for e in observed["events"]})
                analytics = call(process,"GET","/admin/analytics/overview?range=15m",admin)
                self.assertEqual(2,analytics["summary"]["totalRequests"])
                self.assertEqual(20,analytics["summary"]["totalTokens"])
                self.assertEqual("single_observation",analytics["diagnosis"]["scope"])
                self.assertEqual(set(ids),{r["requestId"] for r in analytics["slowRequests"]})
                endpoints = {r["id"]:r for r in analytics["byEndpoint"]}
                self.assertEqual(1,endpoints["ES-B"]["s5xx"])
                self.assertEqual(1,endpoints["failover-a"]["failoverOut"])
            # Dispatch prepares an actual alert in the ordinary worker. Delivery is deliberately postponed.
            sql("""INSERT INTO alert_channel(id,name,kind,encrypted_target,display_target,enabled)
                VALUES ('fixture','fixture','webhook','\\x','fixture',true);
                UPDATE alert_rule SET enabled=true,last_scan_minute=-1,threshold=10,channel_ids=ARRAY['fixture']
                WHERE id='rule-5xx'""")
            wait_for(lambda:sql("SELECT count(*) FROM alert_delivery WHERE event_key LIKE 'rule-5xx/ES-B/%'"),
                     lambda n:n=="1","per-endpoint 5xx alert from ES-only traces")
            self.assertEqual("0",sql("SELECT count(*) FROM alert_delivery WHERE event_key LIKE 'rule-5xx/legacy/%'"))

            midnight = datetime.now().astimezone().replace(hour=0,minute=0,second=0,microsecond=0)
            started = midnight-timedelta(milliseconds=20)
            # The ID's millisecond timestamp stays on the first local date after the final event crosses midnight.
            date_request = str(uuid.UUID(int=(int(started.timestamp()*1000)<<80) | (7<<76) | (2<<62) | secrets.randbits(62)))
            routes,end,attempt = traced(date_request,owner,started,selected="midnight",ttft=36,status=200)
            end["timestamp"] = (midnight+timedelta(milliseconds=80)).isoformat()
            attempt["timestamp"] = (midnight+timedelta(milliseconds=65)).isoformat()
            send(remote,token,"gateway",[end],"midnight")
            send(remote,token,"protocol",[attempt],"midnight")
            send(remote,token,"gateway",routes,"midnight")
            call(es,"POST",f"/{prefix}-*/_refresh")
            for family,count in (("audit",3),("requests",1)):
                rows = call(es,"POST",f"/{prefix}-{family}-*/_search",
                            body={"query":{"term":{"requestId":date_request}}})["hits"]["hits"]
                self.assertEqual(count,len(rows))
                self.assertEqual({f"{prefix}-{family}-{started.date().isoformat()}"},{i["_index"] for i in rows})
            self.assertEqual("1",sql(f"SELECT count(*) FROM report_model_request WHERE request_id='{date_request}' AND finished"))
            self.assertEqual(3,len(call(local,"GET",f"/admin/observability/requests/{date_request}",admin)["events"]))
            inflight = str(uuid.uuid4())
            r,_,p = traced(inflight,owner,at,selected="mid-flight-switch",ttft=11,status=200)
            send(local,token,"gateway",r,"switch-before-end")
            send(remote,token,"protocol",[p],"switch-after-route")
            feed = "/admin/observability/events?" + urlencode(history_bounds() | {"teamId":team,"endpointId":"mid-flight-switch"})
            for expected_path in ("small","large"):
                if expected_path=="large":
                    sql(f"""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,team_id)
                         SELECT 'past-fixture-'||i,floor(extract(epoch FROM now())/10)::bigint,'one',now(),'messages','{team}'
                         FROM generate_series(1,520) i""")
                events = call(remote,"GET",feed,admin)["events"]
                self.assertEqual({"gateway_route_selected","upstream_attempt_finished"},{e["event"] for e in events})
            (work/"result.json").write_text(json.dumps({"requests":ids,"localTraceRows":original_count,
                "esAddedPgTraceRows":0,"failoverOut":1,"perEndpointAlert":"ES-B","midnightRequest":date_request}))
        if es_id:
            docker("stop","-t","3",es_id)
            docker("rm","-v",es_id)


if __name__ == "__main__":
    unittest.main()
