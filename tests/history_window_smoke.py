"""Run the public history API against a real PostgreSQL and preserve the query plans and timings."""
import json
import os
import secrets
import statistics
import subprocess
import time
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlencode

from accounts_smoke import call, postgres
from chat_chain_smoke import ROOT, service
from postgres_bench_storage import native_database
from trace_transition_smoke import identity, send, traced


def bounds(start, end, **extra):
    return urlencode({"from": start.isoformat(), "to": end.isoformat(), **extra})


def plan_relations(node):
    names = {node["Relation Name"]} if "Relation Name" in node and node.get("Actual Loops", 1) else set()
    for child in node.get("Plans", []):
        names.update(plan_relations(child))
    return names


def last_search_plan(log):
    result = None
    decoder = json.JSONDecoder()
    sections = log.split(" plan:")
    for before, part in zip(sections,sections[1:]):
        try:
            plan, _ = decoder.raw_decode(part.lstrip())
        except ValueError:
            continue
        query = plan.get("Query Text", "")
        if "SELECT count(*) FROM report_model_request r WHERE" in query and "string_agg" in query:
            millis = float(before.rsplit("duration: ",1)[1].split(" ms",1)[0])
            result = plan, millis
    if result is None:
        raise AssertionError("PostgreSQL auto_explain did not log the actual API count query")
    return result


class HistoryWindows(unittest.TestCase):
    def test_public_dates_partition_pruning_and_pg_search(self):
        root = Path(os.getenv("HISTORY_RESULTS_DIR", ROOT / "logs/history-windows")) / uuid.uuid4().hex[:10]
        root.mkdir(parents=True)
        print("History checks and EXPLAIN plans:", root, flush=True)
        with ExitStack() as stack:
            if pg := os.getenv("CAPTURE_TEST_PG_BIN"):
                db, sql, read_pg_log = stack.enter_context(native_database(root, Path(pg)))
            else:
                db, pg, cli = stack.enter_context(postgres(retain_on_failure=root))
                def sql(statement):
                    return cli("exec","-i",pg,"psql","-XAtq","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway",input=statement)
                def read_pg_log():
                    return cli("logs",pg,stderr=subprocess.STDOUT)
            sql("""ALTER DATABASE llm_gateway SET session_preload_libraries='auto_explain';
                ALTER DATABASE llm_gateway SET auto_explain.log_format='json';
                ALTER DATABASE llm_gateway SET auto_explain.log_analyze='on';
                ALTER DATABASE llm_gateway SET auto_explain.log_buffers='on';
                ALTER DATABASE llm_gateway SET auto_explain.log_timing='off';""")
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            ctl = stack.enter_context(service("control", dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,
                CONTROL_ACCOUNTS_SERVICE_TOKEN=token, ZOOWAY_LOG_REPORT_TOKEN=token), root))
            owner, session = identity(ctl, admin)
            team = owner["teamId"]
            call(ctl,"PUT","/portal/v1/api/account/me/inference-visibility",session,{"visible":True},expect=204)
            public = "/admin/v1/api"
            portal = f"/portal/v1/api/account/teams/{team}"
            requests = public + "/observability/requests"
            audits = public + "/observability/events"
            paths = [(requests,admin),(audits,admin),(public+"/observability/archives",admin),
                     (public+"/accounts/operator-audit",admin),(public+"/billing/requests",admin),
                     (public+"/billing/tasks",admin),(public+f"/billing/wallets/{team}/entries",admin),
                     (portal+"/wallet/entries",session),(portal+"/wallet/reservations",session),
                     (portal+"/billing/requests",session),(portal+"/billing/statement",session),
                     (portal+"/tasks",session),(portal+"/inference-logs",session),(portal+"/archives",session)]
            day = datetime.now(timezone.utc).replace(hour=0,minute=0,second=0,microsecond=0)
            for path, auth in paths:
                self.assertIn("from 和 to",call(ctl,"GET",path,auth,expect=400)["message"],path)
                self.assertIn("from 和 to",call(ctl,"GET",path+"?to="+day.date().isoformat()+"T00:00:00Z",auth,expect=400)["message"],path)
            for days, detail in ((0,"早于"),(-1,"早于"),(32,"最多")):
                self.assertIn(detail,call(ctl,"GET",requests+"?"+bounds(day,day+timedelta(days=days)),admin,expect=400)["message"])
            for target, days in ((requests+"?keyword=x&",8),(public+"/billing/requests?",94)):
                self.assertIn("最多",call(ctl,"GET",target+bounds(day,day+timedelta(days=days)),admin,expect=400)["message"])
            call(ctl,"GET",portal+"/wallet/reservations?state=held",session)
            call(ctl,"GET",public+"/billing/pending",admin)
            start = day - timedelta(seconds=10)
            finish = day + timedelta(seconds=3)
            rid = str(uuid.UUID(int=(int(start.timestamp()*1000)<<80) | (7<<76) | (2<<62) | 123))
            routes, end, _ = traced(rid,owner,start,selected="east",ttft=20,status=200)
            end["timestamp"] = finish.isoformat()
            send(ctl,token,"gateway",routes+[end],"history-start-utc")
            send(ctl,token,"gateway",[end],"history-replay")
            self.assertEqual("1",sql("SELECT count(*) FROM report_request_day_link"))
            self.assertEqual([rid],[r["requestId"] for r in call(ctl,"GET",requests+"?"+bounds(finish,finish+timedelta(microseconds=1)),admin)["items"]])
            self.assertEqual([],call(ctl,"GET",requests+"?"+bounds(start,finish),admin)["items"])
            call(ctl,"GET",requests+"/"+rid,admin)
            # A source timestamp in the last nanosecond belongs to the day that is ending.
            before = day - timedelta(microseconds=1)
            edge_id = str(uuid.UUID(int=(int(start.timestamp()*1000)<<80) | (7<<76) | (2<<62) | 124))
            _, edge, _ = traced(edge_id,owner,start,selected="east",ttft=20,status=200)
            edge["timestamp"] = before.strftime("%Y-%m-%dT%H:%M:%S") + ".999999999Z"
            send(ctl,token,"gateway",[edge],"history-last-nanosecond")
            self.assertEqual([edge_id],[r["requestId"] for r in call(ctl,"GET",requests+"?"+bounds(before,day),admin)["items"]])
            # Previously ingested PG trace rows could store midnight in occurred_at, with the correct event_day.
            sql(f"UPDATE report_trace_event SET occurred_at='{day.isoformat()}' WHERE request_id='{edge_id}'")
            events_path = public + "/observability/events?"
            self.assertEqual([edge_id],[e["requestId"] for e in call(ctl,"GET",events_path+bounds(before,day),admin)["events"]])
            sample_at = day - timedelta(hours=8)
            seed = f"""WITH samples AS (SELECT i,d, '{sample_at.isoformat()}'::timestamptz - d*interval '1 day' + i*interval '1 second' AS at
                FROM generate_series(0,959) i CROSS JOIN generate_series(0,4) d)
                INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api)
                SELECT 'sample-'||d||'-'||i,floor(extract(epoch FROM at)/10)::bigint,'a',at,'messages' FROM samples;
                INSERT INTO report_inference_piece(request_id,attempt_id,event_name,event_index,piece,occurred_at,complete,body,stored_bytes)
                SELECT request_id,'a','chat_requesting',0,0,occurred_at,true,raw,octet_length(raw)
                FROM report_model_request CROSS JOIN LATERAL (SELECT convert_to(
                    CASE WHEN right(request_id,2)='11' THEN '支付 Gateway 连接超时' ELSE '短文本 hello world' END,'UTF8') AS raw) body
                WHERE public_model='' AND request_id LIKE 'sample-%';
                ANALYZE report_inference_piece; ANALYZE report_model_request;"""
            sql(seed)
            to = sample_at + timedelta(minutes=15)
            phrase = requests+"?"+bounds(sample_at,to,keyword="付")
            timings = []
            for run in range(8):
                begin = time.perf_counter()
                found = call(ctl,"GET",phrase,admin)
                elapsed = (time.perf_counter()-begin)*1000
                self.assertEqual(9,found["total"])
                if run: timings.append(round(elapsed,2))
            self.assertEqual(9,call(ctl,"GET",requests+"?"+bounds(sample_at,to,keyword="Gateway 连"),admin)["total"])
            self.assertEqual(0,call(ctl,"GET",requests+"?"+bounds(sample_at,to,keyword="不存在"),admin)["total"])
            # Same-protocol large prompts retain one inbound body plus the verified outbound change.
            # Go past the transition reader's cap of 128 historical fragments on the regular PG path.
            large_at = sample_at + timedelta(hours=2)
            original = '{"model":"public","prompt":"' + ('语境' * 1800) + '"}'
            sql(f"""WITH s AS (SELECT i,'{large_at.isoformat()}'::timestamptz+i*interval '1 second' AS at FROM generate_series(0,299) i)
                INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api)
                SELECT 'large-'||i,floor(extract(epoch FROM at)/10)::bigint,'a',at,'messages' FROM s;
                WITH bodies AS (SELECT request_id,occurred_at,'{original}' AS input,
                    CASE WHEN request_id='large-299' THEN 'rare-outbound' ELSE 'ordinary' END AS model
                    FROM report_model_request WHERE request_id LIKE 'large-%'),
                wires AS (SELECT *,replace(input,'"public"',to_json(model)::text) AS wire FROM bodies)
                INSERT INTO report_inference_piece(request_id,attempt_id,event_name,event_index,piece,occurred_at,complete,body,stored_bytes)
                SELECT request_id,'a',event,0,0,occurred_at,true,convert_to(content,'UTF8'),octet_length(content)
                FROM wires CROSS JOIN LATERAL (VALUES ('chat_requesting',input),('send_to_provider_delta',
                    json_build_object('sourceAttemptId','a','outboundModel',model,'bytes',octet_length(wire),
                    'sha256',encode(sha256(convert_to(wire,'UTF8')),'hex'),'fields',ARRAY['model','prompt'],
                    'removed','[]'::json,'set',json_build_object('model',model))::text)) AS events(event,content);
                ANALYZE report_inference_piece; ANALYZE report_model_request;""")
            out_search = requests+"?"+bounds(large_at,large_at+timedelta(minutes=5),keyword="rare-outbound")
            large_times = []
            for run in range(6):
                begin = time.perf_counter()
                ids = [row["requestId"] for row in call(ctl,"GET",out_search,admin)["items"]]
                elapsed = (time.perf_counter()-begin)*1000
                self.assertEqual(["large-299"],ids)
                if run: large_times.append(round(elapsed,2))
            # Enable plan logging only after timing the normal HTTP path, on this disposable cluster.
            sql("ALTER SYSTEM SET auto_explain.log_min_duration='0';")
            sql("SELECT pg_reload_conf()")
            self.assertEqual(9,call(ctl,"GET",phrase,admin)["total"])
            plan, sql_ms = last_search_plan(read_pg_log())
            leaves = sorted(plan_relations(plan["Plan"]))
            self.assertEqual(1,sum(n.startswith("report_request_d_") for n in leaves), leaves)
            self.assertEqual(1,sum(n.startswith("report_inference_d_") for n in leaves), leaves)
            (root/"keyword-explain.json").write_text(json.dumps(plan,indent=2))
            result = dict(pg=sql("SHOW server_version"),shortFixtureRequests=4800,minutes=15,candidates=900,matches=9,
                          httpMs=timings,medianHttpMs=statistics.median(timings),countSqlMs=sql_ms,leaves=leaves,
                          largePromptBytes=len(original.encode()),largeCandidates=300,largeHttpMs=large_times,
                          largeMedianMs=statistics.median(large_times))
            (root/"results.json").write_text(json.dumps(result,indent=2))
            print(json.dumps(result),flush=True)


if __name__ == "__main__":
    unittest.main()
