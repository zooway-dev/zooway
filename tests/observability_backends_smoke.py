"""Exercise Control's three reporting destinations with disposable PostgreSQL, Elasticsearch and Prometheus."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import subprocess
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from datetime import datetime, timezone, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from threading import Event, Thread
from urllib.parse import urlencode

from accounts_smoke import call, history_bounds, issue_model_key, postgres
from archive_checks import original, wire
from chat_chain_smoke import HOST, ROOT, fake_deepseek, post, service, service_directory
from control_modes_smoke import unused_port
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection


def docker(*args):
    return subprocess.check_output(["docker", *args], encoding="utf-8", timeout=90).strip()


def container(stack, port, image, *options, arguments=()):
    ident = docker("run", "-d", "--rm", "-p", f"127.0.0.1::{port}", *options, image, *arguments)
    stack.callback(docker, "stop", "-t", "3", ident)
    return int(docker("port", ident, str(port)).splitlines()[0].rsplit(":", 1)[1])


def ready(port, path, headers=None):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        try:
            with closing(http.client.HTTPConnection(HOST, port, timeout=2)) as con:
                con.request("GET", path, headers=headers or {})
                with con.getresponse() as res:
                    if res.status == 200:
                        return
        except OSError:
            pass
        time.sleep(.4)
    raise AssertionError(f"Local test service did not start on {port}")


def rate_index(prefix, key):
    # The test Control JVM inherits this host's time zone.
    at = datetime.fromtimestamp(int(key.rsplit(":", 1)[1]), timezone.utc).astimezone()
    return f"{prefix}-customer-rates-{at.date().isoformat()}"


def rate_documents(es, prefix, keys):
    docs = [{"_index": rate_index(prefix, key), "_id": key} for key in keys]
    def read():
        rows = call(es, "POST", "/_mget", body={"docs": docs})["docs"]
        for row in rows:
            error = row.get("error", {})
            if error.get("type") == "no_shard_available_action_exception":
                return None  # A newly created daily index can still be allocating its primary.
            if error and error.get("type") != "index_not_found_exception":
                raise AssertionError(error)
        return rows
    return wait_for(read, lambda rows: rows is not None, "daily rate index primary available", timeout=12)


class SlowElastic(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        if not self.authorized():
            return
        if "/_mapping/field/" in self.path:
            self.reply({})  # This fixture starts without a previous daily mapping.
        else:
            self.send_error(404)

    def do_PUT(self):
        if not self.authorized():
            return
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        self.reply({})

    def do_POST(self):
        if not self.authorized():
            return
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path.startswith("/_bulk"):
            if self.server.hold.is_set():
                self.server.arrivals.put(True)
                self.server.release.wait(10)
            self.reply({"errors": False, "items": [{"create": {"status": 201}}]})
        else:
            self.reply({})

    def authorized(self):
        if self.headers.get_all("Authorization") == [self.server.authorization]:
            return True
        self.send_error(401)
        return False

    def reply(self, value):
        body = json.dumps(value).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class ReportIsolation(unittest.TestCase):
    def test_two_slow_external_writes_leave_billing_available_and_retry_the_original_offset(self):
        with ExitStack() as stack:
            db, _, _ = stack.enter_context(postgres())
            es = stack.enter_context(ThreadingHTTPServer((HOST, 0), SlowElastic))
            password = secrets.token_urlsafe(24) + ":test"
            es.authorization = "Basic " + base64.b64encode(("collector:" + password).encode()).decode()
            es.arrivals, es.hold, es.release = Queue(), Event(), Event()
            Thread(target=es.serve_forever, daemon=True).start()
            stack.callback(es.shutdown)
            token = secrets.token_urlsafe(32)
            control = stack.enter_context(service("control", {**db, "CONTROL_ACCOUNTS_SERVICE_TOKEN": token,
                "CONTROL_ACCOUNTS_ADMIN_TOKEN": secrets.token_urlsafe(32), "CONTROL_OBSERVABILITY_MODE": "elk",
                "CONTROL_ELASTICSEARCH_URL": f"http://{HOST}:{es.server_port}", "CONTROL_ELASTICSEARCH_USERNAME": "collector",
                "CONTROL_ELASTICSEARCH_PASSWORD": password}, stack.enter_context(service_directory())))
            at = datetime.now(timezone.utc).isoformat()

            def segment(node, stream):
                millis = int(datetime.fromisoformat(at).timestamp() * 1000)
                event_id = str(uuid.UUID(int=(millis << 80) | (7 << 76) | (2 << 62) | (uuid.uuid4().int & ((1 << 62) - 1))))
                event = dict(schemaVersion=2, service="gateway", timestamp=at, requestId=event_id, attemptId="first")
                if stream == "billing":
                    event.update(event="request_outcome", delivery="undelivered", httpStatus=400, dispatched=False)
                else:
                    event.update(event="chat_requesting", eventIndex=0, piece=0, complete=True, body="e30=")
                data = json.dumps(event).encode() + b"\n"
                return f"/internal/observability/logs/gateway/{node}/{stream}/" + hashlib.sha256(data).hexdigest(), data

            def send(item):
                path, data = item
                return transfer(control, "PUT", path, token, 0, data)

            full = segment("third", "inference")
            billing = segment("wallet", "billing")
            warmup = segment("warmup", "inference")
            self.assertEqual((204, len(warmup[1])), send(warmup))
            es.hold.set()
            with ThreadPoolExecutor(max_workers=2) as pool:
                pending = [pool.submit(send, segment(node, "inference")) for node in ("first", "second")]
                try:
                    for _ in pending:
                        es.arrivals.get(timeout=8)
                    self.assertEqual((503, None), send(full))
                    self.assertEqual((404, None), transfer(control, "HEAD", full[0], token))
                    self.assertEqual((204, len(billing[1])), send(billing))
                finally:
                    es.release.set()
                self.assertTrue(all(future.result()[0] == 204 for future in pending))
            self.assertEqual((204, len(full[1])), send(full))
            self.assertEqual((204, len(full[1])), send(full))


class ObservationDestinations(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        resources = ExitStack()
        cls.addClassCleanup(resources.close)
        cls.tmp = Path(resources.enter_context(service_directory()))
        cls.artifacts = ROOT / "logs" / "observation-backends" / uuid.uuid4().hex[:12]
        cls.artifacts.mkdir(parents=True)
        print("Observation artifacts:", cls.artifacts, flush=True)
        # This suite pauses its ES during rate-export recovery. Use only a dedicated disposable fixture.
        cls.es_name = os.environ.get("OBSERVABILITY_TEST_ES_CONTAINER")
        if cls.es_name:
            cls.es = int(docker("port", cls.es_name, "9200/tcp").splitlines()[0].rsplit(":", 1)[1])
        else:
            cls.es_name = "llmgw-test-es-" + uuid.uuid4().hex[:12]
            cls.es = container(resources, 9200, "docker.elastic.co/elasticsearch/elasticsearch:9.5.5",
                               "--name", cls.es_name, "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                               "-e", "ES_JAVA_OPTS=-Xms384m -Xmx384m")
        cls.metrics_token = secrets.token_urlsafe(32)
        config = cls.tmp / "scrape"
        config.mkdir()
        cls.targets = config / "targets.json"
        cls.targets.write_text("[]", encoding="utf-8")
        cls.rate_targets = config / "customer-rates.json"
        cls.rate_targets.write_text("[]",encoding="utf-8")
        (config / "prometheus.yml").write_text(
            "global:\n  scrape_interval: 1s\n  scrape_timeout: 900ms\nscrape_configs:\n"
            "  - job_name: gateway\n    metrics_path: /internal/metrics\n"
            f"    authorization:\n      credentials: {cls.metrics_token}\n"
            "    file_sd_configs:\n      - files: [/fixtures/targets.json]\n        refresh_interval: 1s\n"
            "  - job_name: customer-rates\n    scrape_interval: 3s\n    scrape_timeout: 2s\n    metrics_path: /internal/metrics/customer-rates\n"
            f"    authorization:\n      credentials: {cls.metrics_token}\n"
            "    file_sd_configs:\n      - files: [/fixtures/customer-rates.json]\n        refresh_interval: 1s\n", encoding="utf-8")
        cls.prom = container(resources, 9090, "prom/prometheus:v3.15.0", "-v", f"{config}:/fixtures:ro",
                             arguments=("--config.file=/fixtures/prometheus.yml",))
        ready(cls.es, "/_cluster/health?wait_for_status=yellow")
        ready(cls.prom, "/-/ready")

    def test_daily_identity_and_per_key_metrics(self):
        work = self.artifacts / "customer-rates"
        work.mkdir()
        with ExitStack() as stack:
            env, database, pg = stack.enter_context(postgres(retain_on_failure=work))
            token, admin = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            prefix = "rate-" + uuid.uuid4().hex[:12]
            config = dict(env, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                          CONTROL_OBSERVABILITY_MODE="elk", CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{self.es}",
                          CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix, ZOOWAY_METRICS_TOKEN=self.metrics_token)
            def sql(statement):
                return pg("exec",database,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway","-c",statement)
            controls = []
            for name in ("one","two"):
                logdir = work / name
                logdir.mkdir()
                if name == "one":
                    port, retiring = stack.enter_context(service("control",config,logdir,controlled_shutdown=True))
                    controls.append(port)
                else:
                    controls.append(stack.enter_context(service("control",config,logdir)))
            call(controls[0],"GET","/internal/metrics/customer-rates",expect=401)
            key = str(uuid.UUID(sql("SELECT id FROM account_api_key WHERE NOT deleted LIMIT 1")))
            missing = 1000-int(sql("SELECT count(*) FROM account_api_key"))
            sql(f"""INSERT INTO account_api_key(id,digest,name,user_id,team_id)
                SELECT gen_random_uuid(),md5('idle-'||i)||md5('rate-'||i),'idle',k.user_id,k.team_id
                FROM account_api_key k,generate_series(1,{missing}) i WHERE k.id='{key}'""")
            registered = int(sql("SELECT count(*) FROM account_api_key"))
            self.assertEqual(1000,registered)
            self.rate_targets.write_text(json.dumps([{"targets":[f"host.docker.internal:{controls[0]}"]}]),encoding="utf-8")
            stack.callback(self.rate_targets.write_text,"[]",encoding="utf-8")
            day = datetime.now(timezone.utc).replace(hour=0,minute=0,second=0,microsecond=0)
            issued = day-timedelta(milliseconds=1)
            def request_id(at):
                random = uuid.uuid4().int
                return str(uuid.UUID(int=(int(at.timestamp()*1000)<<80) | (7<<76) |
                                     (random & (((1<<76)-1) ^ (3<<62))) | (2<<62)))
            rid = request_id(issued)
            def send(port, node, rid, at, status, key_id=key):
                event = dict(schemaVersion=2,event="gateway_request_finished",service="gateway",requestId=rid,
                             attemptId="original",timestamp=at.isoformat(),api="messages",keyId=key_id,httpStatus=status,durationMs=20)
                line = json.dumps(event).encode()+b"\n"
                path = f"/internal/observability/logs/gateway/{node}/trace/"+hashlib.sha256(line).hexdigest()
                self.assertEqual((204,len(line)),transfer(port,"PUT",path,token,0,line))
            with ThreadPoolExecutor(max_workers=2) as workers:
                jobs = [workers.submit(send,port,f"pod-{i}",rid,issued+timedelta(seconds=i*3),200) for i,port in enumerate(controls)]
                for job in jobs: job.result()
            send(controls[0],"late",rid,datetime.now(timezone.utc),200)
            expected = "report_request_d_"+issued.strftime("%Y%m%d")
            self.assertEqual("1|"+expected,sql(f"SELECT count(*),min(tableoid::regclass::text) FROM report_model_request WHERE request_id='{rid}'"))
            start = day-timedelta(seconds=10)
            path = "/admin/v1/api/analytics/customer-rates/"+key+"?"+urlencode({"from":start.isoformat(),"to":day.isoformat()})
            call(controls[0],"GET",path,expect=401)
            point, = call(controls[1],"GET",path,admin)["points"]
            self.assertEqual((1,1),(point["requests"],point["pendingTokenItems"]))
            index = "/"+prefix+"-customer-rates-*"
            doc = key+":"+str(int(start.timestamp()))
            def elastic():
                return rate_documents(self.es,prefix,[doc])[0].get("_source",{})
            wait_for(elastic,lambda p:p.get("pendingTokenItems")==1,"ES sees the single pending request",timeout=85)
            logs = {path:path.stat().st_size for path in work.glob("*/control.log")}
            minute = int(time.time()) // 60 * 6
            ids = [f"{key}:{b*10}" for b in range(minute,minute+6)]
            # Simulate one bulk item reaching ES before its batch checkpoint. Recovery must replace it.
            call(self.es,"PUT","/"+rate_index(prefix,ids[0])+"/_doc/"+ids[0],body={"keyId":key,
                 "windowStart":datetime.fromtimestamp(minute*10,timezone.utc).isoformat(),"allocatedRequests":99,"allocatedTokens":9900},expect=201)
            # Record six distinct allocations in the PG fixture while ES cannot answer any requests.
            docker("pause",self.es_name)
            try:
                sql(f"""INSERT INTO customer_rate_epoch(bucket,owners,quotas)
                    SELECT b,'{{}}',jsonb_build_object('grants',jsonb_build_object('key/{key}',
                    jsonb_build_object('rpm',b-{minute}+1,'tpm',100*(b-{minute}+1))))
                    FROM generate_series({minute},{minute+5}) b""")
                team = sql(f"SELECT team_id FROM account_api_key WHERE id='{key}'")
                common = dict(schemaVersion=2, requestId=rid, attemptId="original", publicModel="rate-model",
                              startedAt=issued.isoformat(),timestamp=datetime.now(timezone.utc).isoformat())
                outcome = dict(common,event="request_outcome",service="gateway",keyId=key,teamId=team,
                               delivery="delivered",deliveredAttemptId="original",dispatched=True)
                terminal = dict(common,event="attempt_finished",service="protocol",endpointId="rate-endpoint",
                                providerId="rate-provider",usageFinal=True,reconciliation=dict(status="consistent",
                                cacheHitTokens=4,cacheMissTokens=6,inputTokens=10,outputTokens=5,totalTokens=15))
                for event in (outcome,terminal):
                    line = json.dumps(event).encode()+b"\n"
                    target = f"/internal/observability/logs/{event['service']}/late-usage/billing/"+hashlib.sha256(line).hexdigest()
                    self.assertEqual((204,len(line)),transfer(controls[0],"PUT",target,token,0,line))
                fixed, = call(controls[0],"GET",path,admin)["points"]
                self.assertEqual((15,0),(fixed["knownTokens"],fixed["pendingTokenItems"]))
                def saw_retry():
                    for logfile, offset in logs.items():
                        with logfile.open("rb") as source:
                            source.seek(offset)
                            if b"customer_rate_export_retry" in source.read(): return True
                    return False
                wait_for(saw_retry,bool,"ES is offline while the PG-backed API already shows corrected tokens",timeout=90)
            finally:
                docker("unpause",self.es_name)
            ready(self.es,"/_cluster/health?wait_for_status=yellow")
            wait_for(elastic,lambda p:p.get("knownTokens")==15 and p["pendingTokenItems"]==0,
                     "ES corrects the original document after cross-day billing",timeout=85)
            def recovered():
                docs = rate_documents(self.es,prefix,ids)
                return [d.get("_source",{}).get("allocatedRequests") for d in docs]
            wait_for(recovered,lambda amounts:amounts==list(range(1,7)),"all six allocations after ES recovery",timeout=85)
            # Replaying a source and running two exporters must leave one original chargeable window and six allocations.
            send(controls[1],"replay-after-recovery",rid,datetime.now(timezone.utc),200)
            rows = rate_documents(self.es,prefix,[doc,*ids])
            self.assertEqual(7,len({r["_id"] for r in rows if r["found"]}))
            self.assertEqual((1,15,0),tuple(rows[0]["_source"][k] for k in ("requests","knownTokens","pendingTokenItems")))
            self.assertEqual(2100,sum(r["_source"]["allocatedTokens"] for r in rows[1:]))
            call(self.es,"POST",index+"/_refresh")
            search = call(self.es,"POST",index+"/_search",body={"size":0,"query":{"bool":{"filter":[
                {"term":{"keyId":key}},{"range":{"windowStart":{"gte":minute*10000,"lt":(minute+6)*10000}}}]}},
                "aggs":{"requests":{"sum":{"field":"allocatedRequests"}},"tokens":{"sum":{"field":"allocatedTokens"}}}})
            self.assertEqual(6,search["hits"]["total"]["value"])
            self.assertEqual((21,2100),tuple(search["aggregations"][f]["value"] for f in ("requests","tokens")))
            recent = datetime.now(timezone.utc)-timedelta(seconds=12)
            send(controls[0],"recent",request_id(recent),recent,429)
            promql = f'zooway_customer_rate_http_429_last_minute{{key_id="{key}"}}'
            def sample():
                series = call(self.prom,"GET","/api/v1/query?"+urlencode({"query":promql}))["data"]["result"]
                return [float(s["value"][1]) for s in series]
            wait_for(sample,lambda values: values==[1.0],"Prometheus scrapes this Key ID",timeout=35)
            def series_count():
                q = 'count({job="customer-rates",key_id!=""})'
                result = call(self.prom,"GET","/api/v1/query?"+urlencode({"query":q}))["data"]["result"]
                return int(float(result[0]["value"][1])) if result else 0
            self.assertEqual(12*registered,series_count())
            # Keep the peer running. Only the retiring standalone Control can flush before this minute ends.
            second = time.time()%60
            if not 14 <= second <= 35:
                time.sleep((15-second)%60)
            closed_at = (int(time.time())//10-1)*10
            at = datetime.fromtimestamp(closed_at+1,timezone.utc)
            idle = sql("SELECT id FROM account_api_key WHERE name='idle' LIMIT 1")
            send(controls[0],"standalone-drain",request_id(at),at,429,idle)
            def standalone_point():
                docs = rate_documents(self.es,prefix,[f"{idle}:{closed_at}"])
                return docs[0].get("_source",{}).get("requests",0)
            self.assertEqual(0,standalone_point())
            retiring.stdin.close()
            wait_for(standalone_point,lambda count:count==1,"standalone Control flushes a partial minute",timeout=8)
            self.assertEqual(0,retiring.wait(timeout=25))
            (work/"result.json").write_text(json.dumps({"partition":expected,"historyRows":1,"knownTokens":15,
                "pendingTokenItems":0,"recoveredWindows":6,"allocatedTokens":2100,
                "standaloneShutdownRequests":1,"prometheus429":1,"registeredKeys":registered,"series":12*registered}),encoding="utf-8")

    def test_embedded_rate_export_batches_until_host_shutdown(self):
        work = self.artifacts / "rate-drain"
        work.mkdir()
        with ExitStack() as stack:
            env, database, pg = stack.enter_context(postgres(retain_on_failure=work))
            upstream = stack.enter_context(fake_deepseek())
            admin = secrets.token_urlsafe(32)
            prefix = "drain-" + uuid.uuid4().hex[:12]
            url = f"http://{HOST}:{upstream.server_port}"
            config = dict(env, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=secrets.token_urlsafe(32),
                          CONTROL_OBSERVABILITY_MODE="elk", CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{self.es}",
                          CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix, GATEWAY_CONTROL_EMBEDDED_PORT=str(unused_port()),
                          CONTROL_CATALOG_REFRESH_INTERVAL="250ms", GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL="1s",
                          DEEPSEEK_BASE_URL=url, DEEPSEEK_API_KEY="loopback-only")
            gw, process = stack.enter_context(service("gateway",config,work,controlled_shutdown=True,real_catalog=True))
            call(gw,"PUT","/admin/catalog/providers/deepseek-official",admin,
                 {"name":"Loopback","baseUrl":url,"apiKeyEnv":"DEEPSEEK_API_KEY"},expect=204)
            key = issue_model_key(gw,admin,["deepseek-flash"])
            def sql(statement):
                return pg("exec",database,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway","-c",statement)
            owner = str(uuid.UUID(sql("SELECT id FROM account_api_key WHERE NOT deleted ORDER BY create_time LIMIT 1")))
            now = int(time.time())
            first = now//60*6 if now%60 < 24 else (now//60+1)*6
            # The fixture puts evidence in ten known windows. Only complete windows may become visible.
            sql(f"""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,api,occurred_at,key_id,http_status)
                SELECT 'rate-test-'||b,b,'one','messages',to_timestamp(b*10),'{owner}',429
                FROM generate_series({first},{first+9}) b""")
            ids = [f"{owner}:{b*10}" for b in range(first,first+10)]
            def visible():
                docs = rate_documents(self.es,prefix,ids)
                return [d["_id"] for d in docs if d.get("found") and d["_source"]["responses429"]==1]
            time.sleep(max(0,(first+3)*10+1-time.time()))
            self.assertEqual([],visible(),"three finished windows should still be buffered")
            wait_for(visible,lambda rows:rows==ids[:6],"six separate points in the first minute",timeout=50)
            time.sleep(max(0,(first+7)*10+1-time.time()))
            self.assertEqual(ids[:6],visible(),"the next partial minute should still be buffered")
            upstream.stream.allow_usage.clear()
            delivered = []
            try:
                with post(gw,"/gateway/v1/chat/completions",{"model":"deepseek-flash","stream":True,
                          "messages":[{"role":"user","content":"hold during shutdown"}]},{"api-key":key}) as sse:
                    self.assertIn(b"first token",sse.readline())
                    process.stdin.close()
                    for length in (7,8,9):
                        # A regular tick just before a window closes can only publish it on the following tick.
                        closes_at = (first+length)*10
                        timeout = 8 if length==7 else max(1,closes_at+14-time.time())
                        # A poll can publish two newly closed windows. Every earlier ID must already be present.
                        rows = wait_for(visible,lambda rows:rows[:length]==ids[:length],f"{length} windows while SSE is open",timeout=timeout)
                        self.assertEqual(ids[:len(rows)],rows)
                        delivered.append({"windows":length,"visibleWindows":len(rows),"secondsAfterWindowClosed":round(time.time()-closes_at,2)})
                        self.assertIsNone(process.poll())
            finally:
                upstream.stream.allow_usage.set()
            self.assertEqual(0,process.wait(timeout=45))
            (work/"result.json").write_text(json.dumps({"whileRunning":[0,6],"whileDraining":delivered}),encoding="utf-8")

    def check_elk_cursor(self, control, token, database, pg, path, body, *, confirmed):
        # A failed external write reserves these exact bytes without acknowledging them.
        # After both replays only one committed range should exist and the reservation must be gone.
        size = len(body)
        digest = hashlib.sha256(body).hexdigest()
        self.assertEqual(path.rsplit("/", 1)[1], digest)
        self.assertEqual((200, size if confirmed else 0), transfer(control, "HEAD", path, token))
        sql = f"""SELECT json_build_array(s.confirmed_offset, s.external_end, encode(s.external_sha256, 'hex'),
                                        b.start_offset, b.end_offset, encode(b.sha256, 'hex'))
                   FROM report_source s LEFT JOIN report_batch b ON b.source_id = s.id AND NOT b.deleted
                   WHERE s.stream = 'inference' AND s.segment = '{digest}' AND NOT s.deleted"""
        result = pg("exec", database, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                    "-d", "llm_gateway", "-c", sql)
        row, = result.splitlines()
        expected = [size, 0, "", 0, size, digest] if confirmed else [0, size, digest, None, None, None]
        self.assertEqual(expected, json.loads(row))

    def check_mode(self, mode):
        work = self.artifacts / mode
        work.mkdir()
        with ExitStack() as stack:
            env, database, pg = stack.enter_context(postgres(retain_on_failure=work))
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            prefix = f"test-{mode}-{self.artifacts.name}"
            settings = dict(env, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                            CONTROL_OBSERVABILITY_MODE=mode, CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix,
                            CONTROL_INFERENCE_KEYWORD_SEARCH="true")
            if mode != "control":
                settings["CONTROL_ELASTICSEARCH_URL"] = f"http://{HOST}:{self.es}"
            if mode == "elk-prometheus":
                settings["CONTROL_PROMETHEUS_URL"] = f"http://{HOST}:{self.prom}"
            control = stack.enter_context(service("control", settings, work))
            gateway = stack.enter_context(service("gateway", {**control_connection(control, token),
                    "ZOOWAY_METRICS_TOKEN": self.metrics_token}, work))
            at = datetime.now(timezone.utc).isoformat()
            request = secrets.token_hex(16)
            base = dict(schemaVersion=2, requestId=request, attemptId="first", timestamp=at)
            finish = dict(base, event="gateway_request_finished", service="gateway", api="messages",
                          publicModel="sample", httpStatus=200, durationMs=81)
            route = dict(base, event="gateway_route_selected", service="gateway", publicModel="sample", endpointId="sample-a")
            measured = dict(base, event="upstream_attempt_finished", service="protocol", streaming=True, ttftMs=46,
                            usageFinal=True, reconciliation=dict(status="consistent", inputTokens=10, cacheHitTokens=6,
                                                                cacheMissTokens=4, outputTokens=5, totalTokens=15))
            raw = "data: 原始回答 [*?]".encode()
            # Split inside the first Chinese character. Both byte-for-byte reconstruction and literal search must survive.
            pieces = [dict(base, event="sse_chunk", service="protocol", eventIndex=0, piece=i, complete=i == 1,
                           body=base64.b64encode(part).decode()) for i, part in enumerate((raw[:7], raw[7:]))]
            for stream, role, events in (("trace", "gateway", [route, finish]), ("trace", "protocol", [measured]),
                                         ("inference", "protocol", pieces)):
                batch = b"".join(json.dumps(row).encode() + b"\n" for row in events)
                path = f"/internal/observability/logs/{role}/test-node/{stream}/" + hashlib.sha256(batch).hexdigest()
                if mode == "elk" and stream == "inference":
                    # The day's template applies on first creation, including when ES is write-blocked before receipt.
                    target = f"/{prefix}-inference-{datetime.now().date().isoformat()}"
                    call(self.es, "PUT", target, body={})
                    settings_path = target+"/_settings"
                    call(self.es, "PUT", settings_path, body={"index.blocks.write": True})
                    try:
                        self.assertEqual((503, None), transfer(control, "PUT", path, token, 0, batch))
                        self.check_elk_cursor(control, token, database, pg, path, batch, confirmed=False)
                    finally:
                        call(self.es, "PUT", settings_path, body={"index.blocks.write": False})
                for _ in range(2):
                    self.assertEqual((204, len(batch)), transfer(control, "PUT", path, token, 0, batch))
                if mode == "elk" and stream == "inference":
                    self.check_elk_cursor(control, token, database, pg, path, batch, confirmed=True)
            page = call(gateway, "GET", f"/admin/observability/requests/{request}/inference", admin)
            frame, = page["events"]
            self.assertTrue(frame["complete"])
            self.assertEqual(raw.decode(), frame["logText"])
            if mode != "control":
                call(self.es, "POST", f"/{prefix}-*/_refresh")
                index = call(self.es, "GET", f"/{prefix}-inference-*/_count")
                self.assertEqual(2, index["count"])
                counts = pg("exec", database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
                            "SELECT (SELECT count(*) FROM report_inference_piece),(SELECT count(*) FROM report_trace_event),"
                            "(SELECT count(*) FROM report_model_request WHERE request_id='"+request+"')")
                self.assertEqual("0|0|1", counts)
            found = call(gateway, "GET", "/admin/observability/requests?" + urlencode(history_bounds() | {"keyword": "原始回答 [*?]"}), admin)
            self.assertEqual([request], [row["requestId"] for row in found["items"]])
            stats = "/admin/analytics/overview?range=15m"
            filtered = call(gateway, "GET", stats + "&publicModel=sample", admin)
            model, = filtered["byModel"]
            self.assertEqual(("sample", 15, 46), (model["id"], model["tokens"], model["ttftMs"]))
            self.assertEqual(0.6, filtered["summary"]["cacheHitRate"])
            self.assertEqual([request], [row["requestId"] for row in filtered["slowRequests"]])
            diagnosis = filtered["diagnosis"]
            self.assertEqual(("gateway-audit", "no_errors", 1, 1),
                             (diagnosis["source"], diagnosis["scope"], diagnosis["platform"]["count2xx"], diagnosis["selected"]["count2xx"]))
            (work / "diagnosis.json").write_text(json.dumps(diagnosis, ensure_ascii=False, indent=2), encoding="utf-8")
            if mode == "elk":
                summary = call(gateway, "GET", stats, admin)
                self.assertEqual(("elasticsearch", 1), (summary["source"], summary["summary"]["count2xx"]))
            elif mode == "control":
                self.assertEqual(1, call(gateway, "GET", stats, admin)["summary"]["count2xx"])
            # The 401s below push both trace and inference. They can legitimately occupy
            # both ES slots. ReportIsolation tests that backpressure independently.
            self.check_archived_file(mode, prefix, control, gateway, token, admin, database, pg)
            if mode == "elk-prometheus":
                self.targets.write_text(json.dumps([{"targets": [f"host.docker.internal:{gateway}"]}]), encoding="utf-8")
                call(gateway, "POST", "/gateway/v1/chat/completions", body={}, expect=401)
                def series():
                    return call(self.prom, "GET", "/api/v1/query?" + urlencode({"query": "zooway_request_duration_seconds_count"}))["data"]["result"]
                wait_for(series, bool, "Prometheus scraping the real Gateway", timeout=45)
                time.sleep(1.2)
                for _ in range(4):
                    call(gateway, "POST", "/gateway/v1/chat/completions", body={}, expect=401)
                observed = wait_for(lambda: call(gateway, "GET", stats, admin), lambda row: row["summary"]["count4xx"] >= 1,
                                    "Control reading the Prometheus counter", timeout=25)
                self.assertEqual("prometheus", observed["source"])

    def check_archived_file(self, mode, prefix, control, gateway, token, admin, database, pg):
        identity = {key: str(uuid.uuid4()) for key in ("archiveId", "keyId", "userId", "teamId", "attemptId", "requestId")}
        header = dict(identity, schemaVersion=2, service="gateway", event="archive_piece", kind="batch_upload", api="files",
                      filename="fixture.jsonl", contentType="application/octet-stream", timestamp="2020-01-01T00:00:00Z")
        raw = bytes(range(256)) * 1050
        def batch(index, part, complete):
            data = json.dumps(dict(header, piece=index, complete=complete, body=base64.b64encode(part).decode())).encode() + b"\n"
            path = "/internal/observability/logs/gateway/file-node/inference/" + hashlib.sha256(data).hexdigest()
            return path, data
        first, last = batch(0, raw[:192 * 1024], False), batch(1, raw[192 * 1024:], True)
        archive = "/admin/observability/requests/" + identity["requestId"] + "/archives"
        def send(segment, expected):
            path, data = segment
            self.assertEqual(expected, transfer(control, "PUT", path, token, 0, data)[0])
        send(last, 204)
        partial, = call(gateway, "GET", archive, admin)["items"]
        self.assertEqual((False, 0), (partial["complete"], partial["bytes"]))
        self.assertEqual(header["timestamp"], partial["timestamp"])
        # ES can return nanoseconds; Python 3.10's ISO parser accepts at most six fractional digits.
        def utc_instant(value):
            whole, _, fraction = value.removesuffix("Z").partition(".")
            return datetime.fromisoformat(whole + "+00:00"), fraction.ljust(9, "0")
        accepted, subsecond = utc_instant(partial["archivedAt"])
        expiry, end_subsecond = utc_instant(partial["expiresAt"])
        self.assertEqual((timedelta(days=30), subsecond), (expiry - accepted, end_subsecond))
        headers, body = wire(gateway, "GET", archive + "/" + identity["archiveId"] + "/content", admin)
        self.assertEqual(("false", b""), (headers["X-Archive-Complete"], body))
        if mode == "elk":
            settings = f"/{prefix}-archive-*/_settings"
            call(self.es, "PUT", settings, body={"index.blocks.write": True})
            try:
                send(first, 503)
                self.check_elk_cursor(control, token, database, pg, *first, confirmed=False)
            finally:
                call(self.es, "PUT", settings, body={"index.blocks.write": False})
        send(first, 204)
        send(first, 204)
        if mode == "elk":
            self.check_elk_cursor(control, token, database, pg, *first, confirmed=True)
        send(batch(0, b"conflicting body", False), 422)
        item, = call(gateway, "GET", archive, admin)["items"]
        self.assertEqual(raw, original(gateway, admin, item))
        self.assertEqual((len(raw), 2), (item["bytes"], item["pieces"]))
        stored = pg("exec", database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
                    "SELECT (SELECT count(*) FROM report_archive),(SELECT count(*) FROM report_archive_piece)")
        self.assertEqual("1|2" if mode == "control" else "0|0", stored)

    def test_control(self):
        self.check_mode("control")

    def test_elk(self):
        self.check_mode("elk")

    def test_elk_prometheus(self):
        self.check_mode("elk-prometheus")


if __name__ == "__main__":
    unittest.main()
