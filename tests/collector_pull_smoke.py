"""Run the pull logging contract with real producer JVMs, Filebeat, Logstash, Elasticsearch and PostgreSQL."""
import base64
import hashlib
import json
from decimal import Decimal
import os
import secrets
import subprocess
import time
import unittest
import uuid
from unittest.mock import patch
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timezone, timedelta
from pathlib import Path

from urllib.parse import urlencode
from accounts_smoke import call, history_bounds, postgres, wait_for_model_key
from archive_checks import original
from chat_chain_smoke import (HOST, PUBLIC_MODEL, ROOT, STREAM_USAGE, VENDOR_MODEL, PendingListener, fake_deepseek, jsonl_rows,
                              post, read_sse_frame, service, service_directory)
from http_report_smoke import report_proxy, transfer
from local_mode_smoke import wait_for
from observability_backends_smoke import docker, ready
from postgres_bench_storage import native_database
from runtime_catalog_fixture import FIXTURE_CREDENTIALS


class PullProducer(unittest.TestCase):
    def test_embedded_protocol_uses_the_gateway_volume(self):
        with service_directory() as directory, fake_deepseek() as mock:
            work = Path(directory)
            config = {"GATEWAY_PROTOCOL_MODE": "embedded", "GATEWAY_CHAT_MODEL": PUBLIC_MODEL,
                      "DEEPSEEK_API_KEY": secrets.token_urlsafe(32), "DEEPSEEK_MODEL": VENDOR_MODEL,
                      "DEEPSEEK_BASE_URL": f"http://{HOST}:{mock.server_port}", "ZOOWAY_LOG_REPORT_MODE": "pull",
                      "ZOOWAY_LOG_DIR": str(work / "volume"), "ZOOWAY_INSTANCE_ID": "embedded"}
            with service("gateway", config, work, controlled_shutdown=True) as (port, process):
                wait_for_model_key(port, FIXTURE_CREDENTIALS[port], [PUBLIC_MODEL])
                # JDK's JSON dump includes virtual threads. In pull mode only billing and usage have senders.
                dump = work / "sender-threads.json"
                jcmd = str(Path(os.environ["JAVA_HOME"]) / "bin" / "jcmd") if "JAVA_HOME" in os.environ else "jcmd"
                subprocess.run([jcmd, str(process.pid), "Thread.dump_to_file", "-format=json", str(dump)],
                               check=True, capture_output=True, timeout=10)
                containers = json.loads(dump.read_bytes())["threadDump"]["threadContainers"]
                names = [t["name"] for c in containers for t in c["threads"]]
                self.assertCountEqual([n for n in names if n.startswith("log-report-")],
                                      ["log-report-gateway-usage", *[f"log-report-gateway-billing-{i}" for i in range(4)]])
                self.assertCountEqual([n for n in names if n.startswith(("AsyncAppender-Worker-", "billing-spool-writer"))],
                                      ["billing-spool-writer", "AsyncAppender-Worker-USAGE",
                                       "AsyncAppender-Worker-TRACE", "AsyncAppender-Worker-INFERENCE"])
                with post(port, "/gateway/v1/chat/completions", {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "local"}]}) as res:
                    self.assertEqual(200, res.status)
                    request = res.getheader("X-Request-Id")
                    res.read()
                process.stdin.close()
                self.assertEqual(0, process.wait(timeout=12))
            root = work / "volume"
            rows = [e for e in jsonl_rows(root / "gateway" / "embedded", "billing") if e.get("requestId") == request]
            self.assertEqual(1, sum(e["service"] == "gateway" and e["event"] == "request_outcome" for e in rows))
            self.assertEqual(1, sum(e["service"] == "protocol" and e["event"] == "attempt_finished" for e in rows))
            self.assertFalse((root / "protocol").exists())
            self.assertFalse((root / "pull" / "protocol").exists())
            self.assertFalse(list((root / "pull").rglob("billing*.jsonl")))
            self.assertTrue(any(e.get("requestId") == request for e in jsonl_rows(root / "pull", "trace")))

    def test_detached_usage_survives_shutdown_without_a_collector(self):
        with ExitStack() as stack:
            work = Path(stack.enter_context(service_directory()))
            mock = stack.enter_context(fake_deepseek())
            spool = work / "volume"
            old = spool / "pull" / "protocol" / "previous" / f"trace.{uuid.uuid4()}.jsonl"
            pushed = spool / "protocol" / "previous" / old.name
            fresh = old.with_name(f"trace.{uuid.uuid4()}.jsonl")
            for path in (pushed, old, fresh):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"{}\n")
            for directory in (pushed.parent, old.parent):
                (directory / ".llm-writer").touch()
            unconfirmed = pushed.with_name(f"billing.{uuid.uuid4()}.jsonl")
            unconfirmed.write_bytes(json_lines([dict(schemaVersion=2, service="protocol", event="attempt_started",
                requestId="retained-before-shutdown", attemptId="first", timestamp=datetime.now(timezone.utc).isoformat())]))
            for path in (old, pushed, unconfirmed):
                os.utime(path, (time.time() - 172800,) * 2)
            offline = stack.enter_context(report_proxy(0))
            config = {"ZOOWAY_LOG_REPORT_MODE": "pull", "ZOOWAY_LOG_DIR": str(spool),
                      "ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{offline.server_port}", "ZOOWAY_LOG_REPORT_INTERVAL": "100ms",
                      "ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT": "1s", "ZOOWAY_INSTANCE_ID": "current"}
            protocol, pp = stack.enter_context(service("protocol", {**config, "DEEPSEEK_BASE_URL": f"http://{HOST}:{mock.server_port}",
                "DEEPSEEK_API_KEY": secrets.token_urlsafe(32), "DEEPSEEK_MODEL": VENDOR_MODEL}, work, controlled_shutdown=True))
            gateway, gp = stack.enter_context(service("gateway", {**config, "GATEWAY_CHAT_MODEL": PUBLIC_MODEL,
                "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"},
                work, controlled_shutdown=True))
            self.assertTrue(offline.unavailable.wait(5))
            stack.callback(mock.stream.allow_usage.set)
            wait_for_model_key(gateway, FIXTURE_CREDENTIALS[gateway], [PUBLIC_MODEL])
            with post(gateway, "/gateway/v1/chat/completions", {"model": PUBLIC_MODEL, "stream": True,
                      "messages": [{"role": "user", "content": "pull collector offline"}]}) as res:
                self.assertEqual(200, res.status)
                self.assertIn(b"first token", read_sse_frame(res))
                request = res.getheader("X-Request-Id")
            mock.calls.get(timeout=2)
            def detached():
                return any(row.get("event") == "sse_downstream_detached" and row.get("requestId") == request
                           for row in jsonl_rows(spool / "pull" / "protocol", "trace"))
            wait_for(detached, bool, "Protocol observing the client disconnect")
            gp.stdin.close()
            pp.stdin.close()
            self.assertEqual(0, gp.wait(timeout=12))
            self.assertIsNone(pp.poll())
            mock.stream.allow_usage.set()
            self.assertEqual(0, pp.wait(timeout=12))
            self.assertTrue(mock.calls.empty())
            root = spool / "pull"
            for location, stream, event in ((root, "trace", "upstream_attempt_finished"), (spool, "billing", "attempt_finished")):
                row, = [e for e in jsonl_rows(location / "protocol" / "current", stream)
                        if e.get("requestId") == request and e.get("event") == event]
                self.assertEqual(STREAM_USAGE["total_tokens"], row["reconciliation"]["totalTokens"])
            self.assertTrue(any(e.get("requestId") == request for e in jsonl_rows(root / "gateway", "inference")))
            self.assertTrue(any(e.get("requestId") == request for e in jsonl_rows(root / "protocol", "inference")))
            self.assertFalse(old.exists() or pushed.exists())
            self.assertTrue(fresh.exists() and unconfirmed.exists())
            # The next owner can change diagnostic modes and still finish the original billing volume.
            recovered = {**config, "ZOOWAY_LOG_REPORT_MODE": "push", "ZOOWAY_INSTANCE_ID": "replacement"}
            del recovered["ZOOWAY_LOG_REPORT_URL"]
            with service("protocol", recovered, work):
                wait_for(lambda: unconfirmed.exists(), lambda present: not present, "aged billing removed after Control acknowledges")


def start_collectors(stack, spool, es, password, *, capture="full", prefix="pull-observe", keyword=True, shards=2,
                     es_container=None):
    # Executable JARs can live in a staging directory. Mount the collector and template from this checkout.
    checkout = Path(__file__).resolve().parents[1]
    config = checkout / "deploy/collector"
    project = "pull-test-" + uuid.uuid4().hex
    network = project + "_default"
    args = ["docker", "compose", "-p", project, "-f", str(config / "compose.yaml")]
    settings = dict(os.environ, COLLECTOR_PULL_DIR=str(spool), COLLECTOR_ELASTICSEARCH_URL=f"http://host.docker.internal:{es}",
                    COLLECTOR_ELASTICSEARCH_USERNAME="elastic" if password else "", COLLECTOR_ELASTICSEARCH_PASSWORD=password,
                    COLLECTOR_ELASTIC_AUTHORIZATION="", CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix, TZ="Asia/Shanghai",
                    CONTROL_INFERENCE_CAPTURE=capture,
                    CONTROL_ELASTICSEARCH_INFERENCE_SHARDS="3", CONTROL_ELASTICSEARCH_AUDIT_SHARDS=str(shards),
                    CONTROL_INFERENCE_KEYWORD_SEARCH=str(keyword).lower(),
                    LS_JAVA_OPTS="-Xms256m -Xmx256m -XX:ActiveProcessorCount=2")
    es_container = es_container or os.environ.get("COLLECTOR_TEST_ES_CONTAINER")
    evidence = spool.parent.parent
    attached = False

    def remove_project():
        # Even a partial compose up can allocate a network. Stop alone leaks it.
        try:
            if attached:
                subprocess.run(["docker", "network", "disconnect", network, es_container], check=True, timeout=60)
        finally:
            subprocess.run([*args, "down", "--volumes", "--timeout", "3"], env=settings, check=True, timeout=90)
        remaining = docker("network", "ls", "-q", "--filter", "label=com.docker.compose.project=" + project)
        if remaining:
            raise RuntimeError(f"Collector network still active for {project}: {remaining}")

    def finish(exc_type, _exc, _tb):
        try:
            if exc_type:
                (evidence / "collector-compose-project.txt").write_text(project + "\n", encoding="ascii")
            with (evidence / "logstash-filebeat.log").open("wb") as log:
                try:
                    subprocess.run([*args, "logs", "--no-color"], env=settings, stdout=log,
                                   stderr=subprocess.STDOUT, timeout=60)
                except subprocess.TimeoutExpired:
                    log.write(b"\nDocker timed out collecting logs.\n")
        finally:
            try:
                remove_project()
            except (OSError, subprocess.SubprocessError, RuntimeError) as error:
                (evidence / "collector-recovery.txt").write_text(f"Inspect compose project {project}: {error}\n", encoding="utf-8")
                if not exc_type:
                    raise
    stack.push(finish)
    if es_container:
        # Keep test ingestion inside the Docker bridge, including when Desktop's host DNS is unavailable.
        subprocess.run([*args,"create"],env=settings,check=True,timeout=180)
        subprocess.run(["docker","network","connect",network,es_container],check=True,timeout=60)
        attached = True
        inspected = json.loads(subprocess.check_output(["docker","network","inspect",network],timeout=60))
        entry = next(item for item in inspected[0]["Containers"].values() if item["Name"] == es_container)
        settings["COLLECTOR_ELASTICSEARCH_URL"] = "http://" + entry["IPv4Address"].split("/")[0] + ":9200"
    subprocess.run([*args, "up", "-d"], env=settings, check=True, timeout=180)
    # A running Logstash container may still be starting its JVM and persistent queue.
    # Start the delivery deadline only once the Beats input accepts connections.
    beats_ready = (
        "for i in {1..150}; do "
        "if (exec 3<>/dev/tcp/127.0.0.1/5044) 2>/dev/null; then exit 0; fi; "
        "sleep 2; done; exit 1"
    )
    subprocess.run([*args, "exec", "-T", "logstash", "bash", "-c", beats_ready],
                   env=settings, check=True, timeout=315)


def json_lines(rows):
    return "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows).encode()


def write_segment(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(json_lines(rows))


def member(control, admin, team):
    name, password = secrets.token_hex(8), secrets.token_urlsafe(24)
    user = call(control, "POST", "/admin/accounts/users", admin, {"login": name, "password": password}, expect=201)["id"]
    call(control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", admin, expect=204)
    session = call(control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": password})["sessionToken"]
    call(control, "PUT", "/portal/v1/api/account/me/inference-visibility", session, {"visible": True}, expect=204)
    return user, session


class PullCollector(unittest.TestCase):
    def test_split_replay_accounting_and_authorized_search(self):
        with ExitStack() as stack:
            work = Path(stack.enter_context(service_directory()))
            if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
                db, sql, _ = stack.enter_context(native_database(work, Path(pg_bin)))
            else:
                db, database, pg = stack.enter_context(postgres(retain_on_failure=work))
                def sql(statement):
                    return pg("exec", database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", statement)

            elastic = "pull-es-" + uuid.uuid4().hex
            password = secrets.token_urlsafe(32)
            with patch.dict(os.environ, ELASTIC_PASSWORD=password):
                docker("run", "-d", "--name", elastic, "-p", "127.0.0.1::9200", "-e", "discovery.type=single-node",
                       "-e", "ELASTIC_PASSWORD", "-e", "xpack.security.enabled=true", "-e", "xpack.security.http.ssl.enabled=false",
                       "-e", "xpack.security.transport.ssl.enabled=false", "-e", "ES_JAVA_OPTS=-Xms384m -Xmx384m -XX:ActiveProcessorCount=2",
                       "docker.elastic.co/elasticsearch/elasticsearch:9.5.5")
            def finish_elastic(exc_type, _exc, _tb):
                if exc_type:
                    (work / "elasticsearch-container.txt").write_text(elastic, encoding="ascii")
                    try:
                        (work / "elasticsearch.log").write_text(docker("logs", elastic), encoding="utf-8")
                        docker("stop", "-t", "3", elastic)
                    except subprocess.SubprocessError as error:
                        (work / "elasticsearch-recovery.txt").write_text(f"Docker did not return its logs: {error}\n", encoding="utf-8")
                else:
                    docker("rm", "-f", "-v", elastic)
            stack.push(finish_elastic)
            es = int(docker("port", elastic, "9200").splitlines()[0].rsplit(":", 1)[1])
            auth = "Basic " + base64.b64encode(("elastic:" + password).encode()).decode()
            ready(es, "/_cluster/health?wait_for_status=yellow", {"Authorization": auth})
            call(es, "GET", "/_cluster/health", expect=401)
            token, admin = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            config = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": secrets.token_urlsafe(32),
                      "ZOOWAY_LOG_REPORT_TOKEN": token, "ZOOWAY_LOG_REPORT_MODE": "pull", "CONTROL_OBSERVABILITY_MODE": "elk",
                      "CONTROL_INFERENCE_KEYWORD_SEARCH": "true","CONTROL_ELASTICSEARCH_INFERENCE_SHARDS":"3",
                      "CONTROL_ELASTICSEARCH_AUDIT_SHARDS":"2",
                      "CONTROL_ELASTICSEARCH_URL": f"http://{HOST}:{es}", "CONTROL_ELASTICSEARCH_USERNAME": "elastic",
                      "CONTROL_ELASTICSEARCH_PASSWORD": password, "CONTROL_ELASTICSEARCH_INDEX_PREFIX":"pull-observe",
                      "CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL":"1s", "JAVA_TOOL_OPTIONS":"-Xms64m -Xmx320m -Duser.timezone=Asia/Shanghai"}
            control_listener = PendingListener(stack)
            volume = work / "volume"
            spool = volume / "pull"
            spool.mkdir(parents=True)
            start_collectors(stack, spool, es, password, es_container=elastic)
            producer = {"ZOOWAY_LOG_REPORT_MODE": "pull", "ZOOWAY_LOG_DIR": str(volume), "JAVA_TOOL_OPTIONS":"-Xms64m -Xmx320m",
                        "ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{control_listener.port}", "ZOOWAY_LOG_REPORT_TOKEN": token,
                        "ZOOWAY_LOG_REPORT_INTERVAL": "100ms"}
            protocol_port = stack.enter_context(service("protocol", {**producer, "ZOOWAY_INSTANCE_ID": "protocol-pod"}, work))
            stack.enter_context(service("gateway", {**producer, "ZOOWAY_INSTANCE_ID": "gateway-pod", "GATEWAY_PROTOCOL_MODE": "remote",
                "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol_port}"}, work))

            first = dict(schemaVersion=2, service="gateway", attemptId="first", timestamp=datetime.now(timezone.utc).isoformat())
            cold = [dict(first, requestId=f"offline-bill-{i}", event="request_outcome", delivery="undelivered",
                         httpStatus=400, dispatched=False) for i in range(144)]
            # The live reporter scans its own instance. Use a separate recoverable lane
            # so appending the next 16 receipts cannot collide with the later billing.jsonl.
            billing_file = volume / "gateway/gateway-pod/billing-4.jsonl"
            write_segment(billing_file, cold[:128])
            wait_for(lambda: (work / "gateway.log").read_text(encoding="utf-8", errors="replace"),
                     lambda log: "instance=gateway-pod stream=billing" in log, "billing retry while Control is offline")
            traces = [dict(first, requestId=f"before-control-{i}", event="gateway_request_finished", httpStatus=400,
                           api="chat/completions") for i in range(16)]
            bodies = [dict(first, requestId=row["requestId"], event="chat_requesting", eventIndex=0,
                           piece=0, complete=True, body="e30=") for row in traces]
            with billing_file.open("ab") as pending:
                pending.write(json_lines(cold[128:]))
            for stream, rows in (("trace", traces), ("inference", bodies)):
                write_segment(spool / "gateway" / "collector-first" / (stream + ".jsonl"), rows)
            def collected_count(family, query):
                path = f"/pull-observe-{family}-*/_count?ignore_unavailable=true&allow_no_indices=true"
                try:
                    return call(es,"POST",path,body={"query":query},headers={"Authorization":auth})["count"]
                except AssertionError as error:
                    if "got 503" not in str(error): raise
                    return -1  # The new index is visible before its first primary is ready.
            def wait_for_event(family, rid, kind):
                condition = {"bool": {"filter": [{"term": {"requestId": rid}}, {"term": {"event": kind}}]}}
                wait_for(lambda: collected_count(family,condition), lambda count: count == 1,
                         f"Filebeat delivering {kind} after Elasticsearch resumes", timeout=150, interval=0.5)
            for index in ("audit", "inference"):
                condition = {"prefix": {"requestId": "before-control-"}}
                wait_for(lambda: collected_count(index,condition), lambda n: n == 16,
                         f"all {index} records while billing is retrying", timeout=120, interval=0.5)
            # Exercise all five daily families on first housekeeping, including migration of the fixed rate cursor.
            prefix = "pull-observe-"
            elastic_headers = {"Authorization":auth}
            old = datetime.now(timezone.utc) - timedelta(days=91)
            for family in ("audit","requests","inference","archive","customer-rates"):
                call(es,"PUT",f"/{prefix}{family}-{old.date()}/_doc/expired?refresh=true",headers=elastic_headers,
                     body={"event":"fixture","timestamp":old.isoformat(),"seenAt":old.isoformat(),"windowStart":old.isoformat()},expect=201)
            # This synthetic expired day has already been consumed. The offline current day below
            # exercises genuine projection. Manual rejection on an unconsumed day has its own regression.
            old_audit = f"{prefix}audit-{old.date()}"
            archived_stats = call(es,"GET",f"/{old_audit}/_stats/docs?level=shards",headers=elastic_headers)["indices"][old_audit]
            for number,copies in archived_stats["shards"].items():
                latest = next(copy for copy in copies if copy["routing"]["primary"])["seq_no"]["max_seq_no"]
                if latest >= 0:
                    cursor_path = f"/{prefix}state/_doc/pull-{archived_stats['uuid']}-{number}"
                    call(es,"PUT",cursor_path,headers=elastic_headers,body={"through":latest},expect=201)
            def seed_archive(age_days, prior=None, manifest=True, family="archive", aid=None):
                captured = datetime.now(timezone.utc) - timedelta(days=age_days)
                index = f"{prefix}{family}-{captured.date()}"
                aid = aid or uuid.uuid4().hex
                doc = {"archiveId":aid,"timestamp":captured.isoformat()}
                if manifest:
                    signature = json.dumps(["manifest",aid],separators=(",",":")).encode()
                    body = dict(doc,event="archive_manifest")
                    if prior: body["previouslyArchivedAt"] = prior.isoformat()
                    call(es, "PUT", f"/{index}/_create/{hashlib.sha256(signature).hexdigest()}?refresh=true",
                         body=body, headers=elastic_headers, expect=201)
                call(es, "PUT", f"/{index}/_create/late-piece?refresh=true", body=dict(doc,event="archive_piece"),
                     headers=elastic_headers, expect=201)
                return index
            expired_archive = seed_archive(90, prior=old)
            first_received = seed_archive(89)
            orphan = seed_archive(88, manifest=False)
            legacy_orphan = seed_archive(87, manifest=False, family="inference")
            moved_id = uuid.uuid4().hex
            old_manifest = seed_archive(86, prior=old, family="inference", aid=moved_id)
            replayed_manifest = seed_archive(86, aid=moved_id)
            legacy_cursor = int(time.time() / 10) + 8640
            call(es,"PUT",f"/{prefix}customer-rates/_doc/cursor?refresh=true",body={"nextBucket":legacy_cursor},headers=elastic_headers,expect=201)
            call(es, "PUT", f"/{prefix}requests", headers=elastic_headers,
                 body={"mappings":{"properties":{"requestId":{"type":"keyword"},"attemptId":{"type":"keyword"},
                       "seenAt":{"type":"date"},"timestamp":{"type":"date"},"finished":{"type":"boolean"}}}})
            call(es, "PUT", f"/{prefix}requests/_doc/legacy-summary?refresh=true", headers=elastic_headers,
                 body={"requestId":"before-control-0","attemptId":"first","seenAt":first["timestamp"]}, expect=201)
            control = stack.enter_context(service("control", config, work, port=control_listener.handoff()))
            def retirement():
                rows = call(es,"GET",f"/_resolve/index/{prefix}*",headers=elastic_headers)["indices"]
                return [row["name"] for row in rows if row["name"].endswith(str(old.date())) or
                        row["name"] in (prefix+"customer-rates",expired_archive)]
            wait_for(retirement,lambda names:not names,"remove five daily indices and retire legacy rate index",timeout=50)
            for keep in (first_received, orphan, legacy_orphan, old_manifest, replayed_manifest):
                self.assertGreater(call(es, "GET", f"/{keep}/_count", headers=elastic_headers)["count"], 0)
            cursor=call(es,"GET",f"/{prefix}state/_doc/customer-rates",headers=elastic_headers)
            self.assertEqual(legacy_cursor, cursor["_source"]["nextBucket"])
            audit_shards = call(es, "GET", f"/{prefix}audit-*/_stats/docs?level=shards", headers=elastic_headers)["indices"]
            def populated_primaries(index):
                primaries = (next(copy for copy in copies if copy["routing"]["primary"])
                             for copies in index["shards"].values())
                return sum(primary["docs"]["count"] > 0 for primary in primaries)
            self.assertIn(2, [populated_primaries(index) for index in audit_shards.values()])
            wait_for(lambda: sql("SELECT count(*) FROM report_model_request WHERE request_id LIKE 'before-control-%' AND finished"),
                     lambda n:n == "16", "independent shard checkpoints recover all 16 requests after Control restarts")
            wait_for(lambda: sql("SELECT count(*) FROM billing_request WHERE request_id LIKE 'offline-bill-%' AND octet_length(outcome_fingerprint)=32"),
                     lambda n: n == "144", "Control catching up every deferred receipt", timeout=60)
            early = "/admin/observability/requests/before-control-0/inference"
            wait_for(lambda: call(control, "GET", early, admin)["events"], bool, "Control indexing an existing ELK record")
            def legacy_projection():
                return call(es, "POST", f"/{prefix}requests,{prefix}requests-*/_search", headers=elastic_headers,
                            body={"query":{"term":{"requestId":"before-control-0"}}})["hits"]["hits"]
            legacy_hits = wait_for(legacy_projection, lambda hits:any(h["_source"].get("finished") for h in hits),
                                   "historical request summary receives its last event")
            self.assertEqual(["legacy-summary"], [row["_id"] for row in legacy_hits])
            team = call(control, "POST", "/admin/accounts/teams", admin, {"name": "pull", "billingMode": "POSTPAID"}, expect=201)["id"]
            user, owner = member(control, admin, team)
            _, other = member(control, admin, team)
            model, endpoint = "deepseek-flash", "ds-flash"
            card = {"currency": "CNY", "rates": {"cacheHit": "1000000", "cacheMiss": "2000000", "output": "4000000"}}
            call(control, "POST", "/admin/pricing/cards?id=pull", admin, card, expect=201)
            call(control, "POST", "/admin/pricing/models?id=" + model, admin,
                 {"rules": [{"id": "sale", "mode": "FIXED_LIST", "cardId": "pull"}]}, expect=201)
            at = datetime.now(timezone.utc).isoformat()
            request, attempt = str(uuid.uuid4()), str(uuid.uuid4())
            base = dict(schemaVersion=2, requestId=request, attemptId=attempt, timestamp=at, startedAt=at,
                        publicModel=model, api="chat/completions", httpStatus=200)
            key_id = call(control, "POST", "/portal/v1/api/account/keys", owner, {"teamId": team, "name": "pull"}, expect=201)["id"]
            gateway = dict(base, teamId=team, userId=user, keyId=key_id, service="gateway")
            protocol = dict(base, providerId="deepseek-official", endpointId=endpoint, service="protocol")
            usage = dict(protocol, event="attempt_finished", usageFinal=True, reconciliation=dict(status="consistent",
                         inputTokens=10, cacheHitTokens=6, cacheMissTokens=4, outputTokens=5, totalTokens=15))
            delivery = dict(gateway, event="request_outcome", delivery="delivered", deliveredAttemptId=attempt)
            text = "一条来自文件的 SSE"
            raw = b"data: " + text.encode()
            bodies = [dict(protocol, event="sse_chunk", eventIndex=0, piece=0, complete=True,
                           body=base64.b64encode(raw).decode(), output=base64.b64encode(text.encode()).decode())]
            archived = bytes(range(256))
            archive = dict(gateway, event="archive_piece", archiveId=str(uuid.uuid4()), kind="batch_upload", api="files",
                           piece=0, complete=True, body=base64.b64encode(archived).decode())
            files = {("gateway", "billing"): [delivery], ("protocol", "billing"): [usage],
                     ("gateway", "trace"): [dict(gateway, event="gateway_request_finished", durationMs=91)],
                     ("protocol", "trace"): [dict(usage, event="upstream_attempt_finished", ttftMs=46)],
                     ("gateway", "inference"): [archive], ("protocol", "inference"): bodies}
            docker("pause", elastic)
            try:
                for (role, stream), rows in files.items():
                    folder = (volume if stream == "billing" else spool) / role / (role + "-pod")
                    write_segment(folder / (stream + ".jsonl"), rows)
                    write_segment(folder / f"{stream}.{uuid.uuid4()}.jsonl", rows)
                settled = f"SELECT sale_amount FROM billing_request WHERE request_id='{request}'"
                wait_for(lambda: sql(settled), lambda amount: bool(amount) and Decimal(amount) == 34,
                         "both producers settle the bill while Elasticsearch is paused")
                bill = call(control, "GET", "/admin/billing/requests/" + request, admin)
                self.assertEqual(34, Decimal(bill["sale_amount"]))
                self.assertFalse(bill["evidenceExpired"])
                self.assertEqual({"attempt_finished","request_outcome"}, {row["event"] for row in bill["evidence"]})
            finally:
                docker("unpause", elastic)
            self.assertEqual("2", sql(f"SELECT count(*) FROM billing_evidence WHERE request_id='{request}'"))
            page = "/admin/observability/requests/" + request
            wait_for_event("inference",request,"sse_chunk")
            wait_for_event("archive",request,"archive_manifest")
            wait_for_event("archive",request,"archive_piece")
            wait_for_event("audit",request,"upstream_attempt_finished")
            wait_for_event("audit",request,"gateway_request_finished")
            frames = wait_for(lambda: call(control, "GET", page + "/inference", admin)["events"], bool, "inference pointers", timeout=45)
            self.assertEqual(raw.decode(), frames[0]["logText"])
            wait_for(lambda: call(control, "GET", page, admin)["events"], lambda events:any(r.get("ttftMs")==46 for r in events),
                     "audit records in Elasticsearch",timeout=45)
            wait_for(lambda: sql("SELECT count(*) FROM report_model_request WHERE request_id='" + request + "'"),
                     lambda n:n=="1", "one gateway completion projected to PostgreSQL",timeout=45)
            found = call(control, "GET", "/admin/observability/requests?" + urlencode(history_bounds() | {"keyword": "SSE"}), admin)
            self.assertEqual([request], [item["requestId"] for item in found["items"]])
            stats = wait_for(lambda: call(control, "GET", "/admin/analytics/overview?range=15m", admin),
                             lambda data: data["summary"]["count2xx"] == 1, "deduplicated Elasticsearch statistics")
            self.assertEqual("elasticsearch", stats["source"])
            personal = f"/portal/v1/api/account/teams/{team}/inference-logs/{request}"
            self.assertEqual(text, call(control, "GET", personal, owner)["events"][0]["sseDelta"])
            call(control, "GET", personal, other, expect=404)
            item, = wait_for(lambda: call(control, "GET", page + "/archives", admin)["items"], bool, "indexed archive")
            self.assertEqual(archived, original(control, admin, item))
            data = json_lines([usage])
            path = "/internal/observability/logs/protocol/protocol-pod/billing/" + hashlib.sha256(data).hexdigest()
            self.assertEqual((401, None), transfer(control, "PUT", path, "", 0, data))
            replica_dir = work / "replica"
            replica_dir.mkdir()
            replica = stack.enter_context(service("control", dict(config, CONTROL_OBSERVABILITY_MODE="elk-prometheus",
                CONTROL_PROMETHEUS_URL=f"http://{HOST}:1"), replica_dir))
            replica_bill = call(replica, "GET", "/admin/billing/requests/" + request, admin)
            self.assertEqual({"attempt_finished","request_outcome"}, {row["event"] for row in replica_bill["evidence"]})
            with ThreadPoolExecutor(max_workers=2) as pool:
                replies = [pool.submit(transfer, node, "PUT", path, token, 0, data) for node in (control, replica)]
                for reply in replies:
                    self.assertEqual((204, len(data)), reply.result())
            first_line = json_lines([dict(delivery, requestId="rolled-back")])
            rejected = first_line + json_lines([dict(usage, requestId="zz-invalid", event="sse_chunk")])
            rejected_path = "/internal/observability/logs/gateway/gateway-pod/billing/" + hashlib.sha256(first_line).hexdigest()
            self.assertEqual((422, None), transfer(control, "PUT", rejected_path, token, 0, rejected))
            bill = call(replica, "GET", "/admin/billing/requests/" + request, admin)
            self.assertEqual((34, 2, 1), (Decimal(bill["sale_amount"]), len(bill["evidence"]), len(bill["attempts"])))
            self.assertEqual("0|0|0|0|0", sql("SELECT (SELECT count(*) FROM report_source WHERE stream <> 'billing'), "
                "(SELECT count(*) FROM report_inference_piece),(SELECT count(*) FROM report_archive),"
                "(SELECT count(*) FROM report_archive_piece),(SELECT count(*) FROM report_trace_event)"))
            originals = call(es,"POST",f"/{prefix}inference-*,{prefix}archive-*/_search",body={"version":True,
                "query":{"term":{"requestId":request}}},headers=elastic_headers)["hits"]["hits"]
            self.assertEqual({"sse_chunk","archive_manifest","archive_piece"},{h["_source"]["event"] for h in originals})
            for hit in originals:
                family = "inference" if hit["_source"]["event"] == "sse_chunk" else "archive"
                self.assertTrue(hit["_index"].startswith(prefix + family + "-"))
            self.assertEqual([1,1,1], [h["_version"] for h in originals])
            self.assertTrue(all("collectorState" not in h["_source"] for h in originals))
            collected, = [h["_source"] for h in originals if h["_source"]["event"] == "sse_chunk"]
            self.assertIn("logText",collected)
            self.assertNotIn("body",collected)
            # Route selection before local midnight and a delayed finish after it update the same daily summary.
            local = timezone(timedelta(hours=8))
            today = datetime.now(local).replace(hour=0, minute=0, second=0, microsecond=0)
            started = today-timedelta(seconds=1)
            digits = f"{int(started.timestamp()*1000):012x}"
            v7 = f"{digits[:8]}-{digits[8:]}-7000-8000-000000000005"
            for rid in (v7, "legacy-midnight-" + uuid.uuid4().hex):
                shape = dict(gateway,requestId=rid)
                shape.pop("startedAt")
                before = dict(shape,event="gateway_route_selected",timestamp=started.isoformat(),endpointId=endpoint)
                after = dict(shape,event="gateway_request_finished",timestamp=(today+timedelta(seconds=2)).isoformat())
                folder = spool/"gateway"/"gateway-pod"
                def summary():
                    return call(es,"POST",f"/{prefix}requests-*/_search",headers=elastic_headers,
                                body={"query":{"term":{"requestId":rid}}})["hits"]["hits"]
                write_segment(folder/f"trace.{uuid.uuid4()}.jsonl",[before])
                wait_for_event("audit",rid,"gateway_route_selected")
                wait_for(summary,lambda hits:len(hits)==1 and hits[0]["_source"].get("endpointId")==endpoint,
                         "collect a pending route",timeout=45)
                write_segment(folder/f"trace.{uuid.uuid4()}.jsonl",[after,before,after])
                wait_for_event("audit",rid,"gateway_request_finished")
                hits=wait_for(summary,lambda hits:len(hits)==1 and hits[0]["_source"].get("finished") is True,
                              "late finish updates the original day without replaying raw documents",timeout=45)
                self.assertEqual(f"{prefix}requests-{started.date()}",hits[0]["_index"])
                wait_for(lambda: sql(f"SELECT count(*) FROM report_model_request WHERE request_id='{rid}'"),
                         lambda count: count == "1", "one committed PG summary for the cross-midnight request")
            self.assertEqual("0", sql("SELECT count(*) FROM billing_evidence WHERE request_id='rolled-back'"))


if __name__ == "__main__":
    unittest.main()
