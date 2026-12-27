"""Real KRaft + PG15, using the packaged JVMs. Run after mvnw -Pmq-kafka clean package."""
import hashlib
import json
import os
import select
import socket
import secrets
import subprocess
import sys
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from decimal import Decimal
from pathlib import Path
from http.client import HTTPConnection, HTTPException

from accounts_smoke import call, postgres, wait_for_model_key
from benchmarks.capacity_metrics import parse as parse_metrics
from billing_latency_smoke import MODEL, SALE, chat, configure
from chat_chain_smoke import HOST, fake_deepseek, post, service, service_directory
from smoke_cluster import ClusterCase
from control_modes_smoke import unused_port

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from postgres_migrations import migration_sql

TOPIC = "billing-evidence"
GROUP = "billing-smoke"
OBSERVATIONS = TOPIC + ".observability"
IMAGE = os.environ.get("TEST_KAFKA_IMAGE", "apache/kafka:4.1.1")


def wait(read, check, name, seconds=45):
    deadline = time.monotonic() + seconds
    while True:
        value = read()
        if check(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError(f"{name}: {value!r}")
        time.sleep(.25)


class Broker:
    def __init__(self):
        self.port = unused_port()
        self.address = f"{HOST}:{self.port}"
        self.name = "llmgw-mq-" + uuid.uuid4().hex[:12]

    def docker(self, *args, data=None):
        return subprocess.run(["docker", *args], input=data, capture_output=True, text=True, encoding="utf-8",
                              timeout=60, check=True).stdout.strip()

    def cli(self, name, *args, data=None):
        return self.docker("exec", "-i", self.name, "/opt/kafka/bin/kafka-" + name + ".sh",
                           "--bootstrap-server", "localhost:29092", *args, data=data)

    @contextmanager
    def run(self, auto_create=False):
        cfg = {"NODE_ID": "1", "PROCESS_ROLES": "broker,controller",
               "LISTENERS": "INNER://:29092,OUTER://:9092,CONTROLLER://:9093",
               "ADVERTISED_LISTENERS": f"INNER://localhost:29092,OUTER://{self.address}",
               "LISTENER_SECURITY_PROTOCOL_MAP": "INNER:PLAINTEXT,OUTER:PLAINTEXT,CONTROLLER:PLAINTEXT",
               "CONTROLLER_LISTENER_NAMES": "CONTROLLER", "INTER_BROKER_LISTENER_NAME": "INNER",
               "CONTROLLER_QUORUM_VOTERS": "1@localhost:9093", "OFFSETS_TOPIC_REPLICATION_FACTOR": "1",
               "GROUP_INITIAL_REBALANCE_DELAY_MS": "0", "AUTO_CREATE_TOPICS_ENABLE": str(auto_create).lower()}
        env = [item for k, v in cfg.items() for item in ("-e", "KAFKA_" + k + "=" + v)]
        self.docker("run", "-d", "--name", self.name, "-p", f"127.0.0.1:{self.port}:9092", *env, IMAGE)
        try:
            wait(lambda: self.docker("logs", self.name), lambda text: "Kafka Server started" in text, "KRaft startup", 70)
            yield self
        finally:
            self.docker("rm", "-f", "-v", self.name)

    @contextmanager
    def offline(self):
        self.docker("stop", "--time", "3", self.name)
        try:
            yield
        finally:
            self.docker("start", self.name)

    def publish(self, records):
        lines = []
        for event, key, raw in records:
            headers = ["event-id:" + event]
            try:
                body = json.loads(raw)
            except ValueError:
                body = {}
            for header, field in (("request-id", "requestId"), ("attempt-id", "attemptId"), ("service", "service"), ("event-type", "event")):
                if field in body:
                    headers.append(header + ":" + body[field])
            lines.append(",".join(headers) + "|" + key + "|" + raw)
        self.cli("console-producer", "--topic", TOPIC, "--property", "parse.headers=true",
                 "--property", "headers.delimiter=|", "--property", "parse.key=true", "--property", "key.separator=|",
                 data="\n".join(lines) + "\n")

    def records(self, request, topic=TOPIC):
        observed = []
        for part in self.cli("get-offsets", "--topic", topic).splitlines():
            _, partition, end = part.split(":")
            if end == "0":
                continue
            output = self.cli("console-consumer", "--topic", topic, "--partition", partition, "--offset", "earliest",
                              "--max-messages", end, "--property", "print.offset=true", "--property", "print.headers=true",
                              "--property", "print.key=true")
            for line in output.splitlines():
                offset, headers, key, raw = line.split("\t", 3)
                try:
                    obj = json.loads(raw)
                except ValueError:
                    continue
                if obj.get("requestId") == request:
                    fields = dict(x.split(":", 1) for x in headers.split(",") if ":" in x)
                    if topic == TOPIC:
                        assert not fields, fields
                        # Chat receipts have no native item. Check that outbox replay retained the original identity.
                        values = [obj[name] for name in ("requestId", "attemptId", "service", "event")] + [""]
                        tag = hashlib.sha256("".join(f"{len(v)}:{v}" for v in values).encode()).hexdigest()
                    else:
                        tag = fields["llmgw-stream"]
                    observed.append((int(partition), int(offset.split(":")[1]), tag, key, raw))
        return observed

    def members(self):
        text = self.cli("consumer-groups", "--describe", "--group", GROUP, "--members")
        return sum(line.split()[:1] == [GROUP] for line in text.splitlines())


class KafkaBillingSmoke(ClusterCase, unittest.TestCase):
    def setUp(self):
        # No case opts into sharing. Pass failures through to log and PG retention.
        self.stack = self.cluster.stack
        self.tmp = Path(self.stack.enter_context(service_directory()))
        self.pg, self.container, self.docker = self.stack.enter_context(
            postgres(measure_commits=True, retain_on_failure=self.tmp))

    def sql(self, statement, database="llm_gateway"):
        return self.docker("exec", "-i", self.container, "psql", "-U", "postgres", "-d", database,
                           "-XAtq", "-v", "ON_ERROR_STOP=1", input=statement)

    def test_two_pristine_databases(self):
        ddl = migration_sql(ROOT)
        snapshots = []
        for name in ("billing_mq_a", "billing_mq_b"):
            self.sql("CREATE DATABASE " + name, "postgres")
            self.sql(ddl, name)
            def read(query):
                return self.sql(query, name)
            columns = read("""SELECT table_name,column_name,data_type,is_nullable,coalesce(column_default,'')
                FROM information_schema.columns WHERE table_schema='public' AND table_name IN
                (SELECT table_name FROM information_schema.tables WHERE table_schema='public' AND table_type='BASE TABLE')
                ORDER BY table_name,ordinal_position""")
            indices = read("SELECT indexdef FROM pg_indexes WHERE schemaname='public' ORDER BY indexname")
            checks = read("""SELECT conrelid::regclass,conname,pg_get_constraintdef(oid) FROM pg_constraint
                WHERE connamespace='public'::regnamespace ORDER BY conrelid::regclass::text,conname""")
            seqs = read("SELECT sequencename FROM pg_sequences WHERE schemaname='public' ORDER BY sequencename").splitlines()
            initial = [read("SELECT last_value,is_called FROM " + s) for s in seqs]
            self.assertTrue(initial and all(v == "1|f" for v in initial))
            self.assertNotIn("|YES|", columns)
            self.assertIn("billing_mq_outbox_key", indices)
            tables = {line.split("|")[0] for line in columns.splitlines()}
            self.assertEqual({"billing_mq_outbox"},
                             {table for table in tables if table.startswith("billing_mq_")})
            snapshots.append((columns, indices, checks, seqs, initial))
        self.assertEqual(*snapshots)
        print(f"PG15 two clean databases: {len(columns.splitlines())} non-null columns, {len(indices.splitlines())} indexes, "
              f"{len(checks.splitlines())} constraints, {len(seqs)} fresh sequences", flush=True)

    def node(self, stack, role, label, *, port=None, wait_ready=False, **extra):
        path = self.tmp / label
        path.mkdir()
        config = dict(self.settings, **extra, ZOOWAY_INSTANCE_ID=label, ZOOWAY_LOG_DIR=str(path / "logs"))
        return stack.enter_context(service(role, config, path, real_catalog=True, controlled_shutdown=True,
                                           port=port, wait_ready=wait_ready))

    def evidence(self, request):
        return self.sql(f"""SELECT (SELECT count(*) FROM billing_evidence WHERE request_id='{request}' AND NOT deleted),
            count(*),coalesce(sum(amount),0) FROM billing_wallet_entry WHERE kind='sale' AND request_id='{request}' AND NOT deleted""")

    def settled(self, request):
        def correct(row):
            count, entries, amount = row.split("|")
            return count == "3" and entries == "1" and Decimal(amount) == -SALE
        try:
            wait(lambda: self.evidence(request), correct, "3 receipts and one exact sale")
        except AssertionError as exc:
            pending = self.sql(f"SELECT event_type,sent FROM billing_mq_outbox WHERE request_id='{request}' ORDER BY seq")
            waits = self.sql("SELECT wait_event_type,wait_event,count(*) FROM pg_stat_activity GROUP BY 1,2")
            for path in self.tmp.glob("*/*.log"):
                lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
                marks = ("billing_mq_worker_retry", "billing_mq_discarded", "billing_mq_topic_unavailable", "coordinator is unavailable")
                print(path.parent.name, *[v[-320:] for v in lines if any(m in v for m in marks)][-8:], sep="\n", flush=True)
            raise AssertionError(f"{exc}; outbox={pending}; database waits={waits}") from exc

    def business_fixture(self, broker_auto_create=False):
        self.broker = self.stack.enter_context(Broker().run(broker_auto_create))
        upstream = self.stack.enter_context(fake_deepseek())
        upstream.stream.allow_usage.set()
        token, admin = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        self.settings = dict(self.pg, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
            ZOOWAY_LOG_REPORT_TOKEN=token, PROTOCOL_GATEWAY_TOKEN=token, CONTROL_PREPAID_RESERVE_MODE="leased", DEEPSEEK_API_KEY=secrets.token_urlsafe(32),
            CONTROL_CATALOG_REFRESH_INTERVAL="1s", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="1s", GATEWAY_PREPAID_LEASE_IDLE_TIMEOUT="1s",
            ZOOWAY_METRICS_TOKEN=token, ZOOWAY_STORAGE_MODE="mq", ZOOWAY_MQ_BROKERS=self.broker.address, ZOOWAY_MQ_TOPIC=TOPIC,
            ZOOWAY_MQ_GROUP=GROUP, ZOOWAY_MQ_TIMEOUT_MS="1300", ZOOWAY_MQ_INIT_TOPIC="true",
            ZOOWAY_MQ_TOPIC_PARTITIONS="3", ZOOWAY_MQ_HEALTH_INTERVAL="750ms",
            CONTROL_TRACE_CAPTURE="full", CONTROL_INFERENCE_CAPTURE="answer",
            JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx384m")
        return upstream, token, admin

    def test_local_mode_keeps_optional_kafka_dormant(self):
        token = secrets.token_urlsafe(32)
        with socket.socket() as probe:
            probe.bind((HOST, 0))
            probe.listen()
            self.settings = dict(self.pg, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
                ZOOWAY_MQ_BROKERS=f"{HOST}:{probe.getsockname()[1]}", ZOOWAY_MQ_TOPIC=TOPIC,
                JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx384m")
            _, proc = self.node(self.stack, "gateway", "unused-provider", CONTROL_ACCOUNTS_ADMIN_TOKEN=secrets.token_urlsafe(32))
            jdk = os.environ.get("JAVA_HOME")
            jcmd = str(Path(jdk, "bin", "jcmd")) if jdk else "jcmd"
            dump = self.tmp / "threads.json"
            subprocess.run([jcmd, str(proc.pid), "Thread.dump_to_file", "-format=json", str(dump)],
                           capture_output=True, timeout=15, check=True)
            threads = dump.read_text(encoding="utf-8")
            for name in ("billing-mq-", "billing-kafka-send-", "kafka-producer-network-thread", "kafka-consumer-network-thread"):
                self.assertNotIn(name, threads)
            self.assertFalse(select.select([probe], [], [], 1)[0], "disabled provider connected to the broker")
        print("local mode with Kafka on the classpath: no broker connection or MQ worker threads", flush=True)

    def ready(self, port, available, *, catalog_optional=False):
        def read():
            with closing(HTTPConnection(HOST, port, timeout=4)) as conn:
                conn.request("GET", "/readyz")
                with conn.getresponse() as response:
                    return response.status, json.load(response)["missing"]
        return wait(read, lambda value: ((catalog_optional or value[0] == 200) and "billing_mq" not in value[1]) if available
                    else (value[0] == 503 and "billing_mq" in value[1]), "billing MQ readiness")

    def assert_direct(self, request):
        records = self.broker.records(request)
        self.assertEqual(3, len(records))
        self.assertEqual(1, len({r[0] for r in records}))
        keys = {r[3] for r in records}
        self.assertEqual(1, len(keys))
        self.assertNotIn(request, keys)
        bodies = [json.loads(r[4]) for r in records]
        self.assertIn(next(iter(keys)), [v.get("prepaidLeaseId") for v in bodies])
        self.assertEqual({"gateway", "protocol"}, {v["service"] for v in bodies})
        self.assertEqual("0", self.sql("SELECT count(*) FROM billing_mq_outbox"))
        sequence = self.sql("SELECT pg_get_serial_sequence('billing_mq_outbox','seq')")
        self.assertEqual("f", self.sql("SELECT is_called FROM " + sequence))
        return records

    def test_topic_policy(self):
        self.business_fixture(broker_auto_create=True)
        port, _ = self.node(self.stack, "protocol", "validate-only", ZOOWAY_MQ_INIT_TOPIC="false")
        self.ready(port, False)
        logfile = self.tmp / "validate-only" / "protocol.log"
        wait(lambda: logfile.read_text(encoding="utf-8", errors="replace"),
             lambda text: TOPIC in text and "ZOOWAY_MQ_INIT_TOPIC=false" in text, "missing topic diagnosis")
        self.assertNotIn(TOPIC, self.broker.cli("topics", "--list").splitlines())
        # Two processes start independently with the same creation request.
        stacks = [self.stack.enter_context(ExitStack()) for _ in range(2)]
        with ThreadPoolExecutor(max_workers=2) as workers:
            boots = [workers.submit(self.node, stack, "protocol", f"creator-{n}", ZOOWAY_MQ_TOPIC_RETENTION_MS="7200000")
                     for n, stack in enumerate(stacks)]
            for boot in boots:
                self.ready(boot.result()[0], True, catalog_optional=True)
        self.ready(port, True, catalog_optional=True)
        other, _ = self.node(self.stack, "protocol", "preserve-existing", ZOOWAY_MQ_TOPIC_PARTITIONS="7",
                             ZOOWAY_MQ_TOPIC_RETENTION_MS="86400000")
        self.ready(other, True, catalog_optional=True)
        describe = self.broker.cli("topics", "--describe", "--topic", TOPIC)
        self.assertIn("PartitionCount: 3", describe)
        self.assertIn("ReplicationFactor: 1", describe)
        config = self.broker.cli("configs", "--describe", "--entity-type", "topics", "--entity-name", TOPIC)
        self.assertIn("cleanup.policy=delete", config)
        self.assertIn("retention.ms=7200000", config)
        print("topic: validate-only missing -> 503, two creators, existing 3 partitions / RF1 / delete / 7200000ms preserved", flush=True)

    def metrics_page(self, port, token, attempt=None):
        headers = {"Authorization": "Bearer " + token}
        if attempt is not None:
            headers["X-Attempt-Id"] = attempt
        with closing(HTTPConnection(HOST, port, timeout=4)) as connection:
            connection.request("GET", "/internal/metrics", headers=headers)
            response = connection.getresponse()
            self.assertEqual(200, response.status)
            return response.read().decode()

    def assert_mq_metrics(self, port, token, state):
        samples = self.metrics_page(port, token).splitlines()
        self.assertEqual(1, samples.count("zooway_control_mq_" + state + " 1"))
        self.assertEqual(1, sum(line.startswith("zooway_control_mq_daily_max_pending ") for line in samples))

    def assert_diagnostics(self, request):
        expected = {"gateway_request_finished", "gateway_request_started", "gateway_route_selected",
                    "protocol_request_finished", "upstream_attempt_finished", "upstream_attempt_started",
                    "chat_requesting", "send_to_provider", "sse_answer"}
        query = " UNION ".join(f"SELECT event_name FROM {table} WHERE request_id='{request}' AND NOT deleted"
                               for table in ("report_inference_piece", "report_trace_event"))
        wait(lambda: set(self.sql(query).splitlines()), expected.issubset, "nine diagnostic types persisted")
        records = self.broker.records(request, OBSERVATIONS)
        self.assertTrue(expected <= {json.loads(row[4])["event"] for row in records})
        self.assertTrue({"trace", "inference"} <= {row[2] for row in records})
        self.assertTrue(all(row[3] == request for row in records))
        self.assertEqual("0", self.sql("SELECT count(*) FROM report_source"))
        self.assertFalse(any(self.tmp.glob("*/logs/**/*.jsonl")))

    def assert_unattributed_trace(self, protocol, token):
        # Mark a metrics scrape without supplying a request ID. The trace should retain its original identity.
        attempt = str(uuid.uuid4())
        key = ("zooway_mq_observation_dropped_total", (("reason", "send"), ("stream", "trace")))
        before = parse_metrics(self.metrics_page(protocol, token, attempt)).get(key, 0)
        sql = f"""SELECT count(*) FROM report_trace_event WHERE service='protocol' AND event_name='protocol_request_finished'
            AND attempt_id='{attempt}' AND request_id='' AND http_status=200 AND NOT deleted"""
        wait(lambda: self.sql(sql), lambda value: value == "1", "unattributed metrics trace committed once")
        self.assertEqual(before, parse_metrics(self.metrics_page(protocol, token)).get(key, 0))

    def archive_replay(self, request):
        row = self.sql(f"""SELECT team_id,user_id,key_id,attempt_id FROM report_model_request
                            WHERE request_id='{request}' AND NOT deleted""")
        team, user, key, attempt = row.split("|")
        archive = str(uuid.uuid4())
        fields = dict(schemaVersion=2, event="archive_piece", service="gateway", requestId=request,
                      attemptId=attempt, archiveId=archive, teamId=team, userId=user, keyId=key, api="files",
                      kind="batch_upload", timestamp=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()))
        rows = [json.dumps(dict(fields, piece=i, complete=i == 1, body=value)) for i, value in enumerate(("YQ==", "Yg=="))]
        self.broker.cli("console-producer", "--topic", OBSERVATIONS, "--property", "parse.headers=true",
                        "--property", "headers.delimiter=|", "--property", "parse.key=true", "--property", "key.separator=|",
                        data="".join(f"llmgw-stream:inference|{request}|{row}\n" for row in rows + rows))
        sql = f"SELECT string_agg(encode(body,'hex'),'' ORDER BY piece),count(*) FROM report_archive_piece WHERE archive_id='{archive}' AND NOT deleted"
        wait(lambda: self.sql(sql), lambda value: value == "6162|2", "archive replay preserved bytes and order")

    def test_usage_only_token_backfill(self):
        upstream, token, admin = self.business_fixture()
        with ExitStack() as initial:
            control, _ = self.node(initial, "control", "configure-usage", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
            team, key = configure(control, upstream, admin)
            call(control, "PUT", f"/admin/v1/api/accounts/teams/{team}/customer-rate-limits", admin,
                 {"tpmLimit": 120000}, expect=204)
        # Model discovery can precede MQ readiness. Never retry the single SSE.
        gateway, process = self.node(self.stack, "gateway", "usage-only", wait_ready=True,
                                     CONTROL_BILLING_MODE="usage-only", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,
                                     GATEWAY_CONTROL_EMBEDDED_PORT="0")
        wait_for_model_key(gateway, key, [MODEL])
        rid = chat(gateway, key, True)[0]
        # Close immediately after the SSE response. Kafka must retain both reports even across a consumer restart.
        process.stdin.close()
        self.assertEqual(0, process.wait(timeout=50))
        control, _ = self.node(self.stack, "control", "usage-drain", CONTROL_BILLING_MODE="usage-only", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        sql = f"SELECT usage_tokens FROM report_model_request WHERE request_id='{rid}' AND NOT deleted"
        wait(lambda: self.sql(sql), lambda value: value == "112", "usage history backfilled after restart")
        self.assertEqual({rid: 112}, call(control, "POST", "/internal/accounts/customer-rates/actual", token, [rid]))
        data = [json.loads(row[4]) for row in self.broker.records(rid, OBSERVATIONS) if row[2] == "usage"]
        self.assertEqual({"gateway_request_finished", "attempt_finished"}, {row["event"] for row in data})
        self.assertEqual([], self.broker.records(rid))
        self.assertEqual("0|0|0", self.evidence(rid))
        print("usage-only: 112 tokens in history and the Gateway TPM receipt, zero sale and no billing message", flush=True)

    def test_observation_failure_isolated(self):
        upstream, token, admin = self.business_fixture()
        control = unused_port()
        gw, _ = self.node(self.stack, "gateway", "isolated", GATEWAY_CONTROL_EMBEDDED_PORT=str(control),
                          CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        team, key = configure(control, upstream, admin)
        wait_for_model_key(gw, key, [MODEL])
        self.broker.cli("configs", "--alter", "--entity-type", "topics", "--entity-name", OBSERVATIONS,
                        "--add-config", "max.message.bytes=64")
        rid = chat(gw, key, True)[0]
        self.settled(rid)
        self.assert_direct(rid)
        def loss():
            with closing(HTTPConnection(HOST, gw, timeout=3)) as conn:
                conn.request("GET", "/internal/metrics", headers={"Authorization": "Bearer " + token})
                rows = conn.getresponse().read().decode().splitlines()
            return sum(float(row.rsplit(" ", 1)[1]) for row in rows if row.startswith(
                "zooway_mq_observation_dropped_total{") and 'reason="send"' in row)
        discarded = wait(loss, lambda count: count > 0, "isolated observation delivery failures counted")
        self.ready(gw, True)
        self.assertEqual(1, upstream.calls.qsize())
        print(f"observation topic rejects records: ready 200, measured send drops={discarded:.0f}, one sale, zero outbox", flush=True)

    def test_embedded_deployment(self):
        upstream, token, admin = self.business_fixture()
        control = unused_port()
        gateway, proc = self.node(self.stack, "gateway", "embedded", GATEWAY_CONTROL_EMBEDDED_PORT=str(control),
                                  ZOOWAY_MQ_HEALTH_INTERVAL="750ms",
                               CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        team, key = configure(control, upstream, admin)
        wait_for_model_key(gateway, key, [MODEL])
        rid = chat(gateway, key, True)[0]
        self.settled(rid)
        self.assert_direct(rid)
        self.assert_diagnostics(rid)
        self.archive_replay(rid)
        self.assert_mq_metrics(gateway, token, "healthy")
        jcmd = str(Path(os.environ["JAVA_HOME"], "bin", "jcmd")) if "JAVA_HOME" in os.environ else "jcmd"
        threads = subprocess.check_output([jcmd, str(proc.pid), "Thread.print"], timeout=15, encoding="utf-8", errors="replace")
        self.assertEqual(2, sum(line.startswith('"kafka-producer-network-thread') for line in threads.splitlines()))
        wait(lambda: Decimal(self.sql(f"SELECT reserved FROM billing_wallet WHERE team_id='{team}'")),
             lambda amount: amount == 0, "embedded block returned")
        self.assertEqual(1, upstream.calls.qsize())
        print("embedded JVM: one billing and one observation producer, 9 diagnostic types, 0 HTTP cursors, 3 receipts, 1 sale, reserved=0", flush=True)

        upstream.stream.allow_usage.clear()
        with ThreadPoolExecutor(max_workers=1) as workers:
            reply = workers.submit(chat, gateway, key, True)
            wait(upstream.calls.qsize, lambda n: n == 2, "supplier entered before broker failure")
            wait(lambda: self.sql("SELECT count(*) FROM billing_evidence WHERE event='attempt_started'"), lambda n: n == "2", "start on Kafka")
            with self.broker.offline():
                upstream.stream.allow_usage.set()
                second = reply.result(timeout=20)[0]
                wait(lambda: self.sql(f"SELECT count(*) FROM billing_mq_outbox WHERE request_id='{second}' AND NOT sent"),
                     lambda n: n == "2", "two in-flight terminations persisted")
                self.ready(gateway, True)
            self.settled(second)
        self.assertEqual(2, upstream.calls.qsize())
        print("A: broker stopped after dispatch, 2 terminal records persisted, ready while degraded, supplier never retried", flush=True)

    def test_supplier_and_consumer_boundaries(self):
        upstream, token, admin = self.business_fixture()
        self.settings["ZOOWAY_MQ_MAX_PENDING_PER_DAY"] = "1"
        stack = self.stack.enter_context(ExitStack())
        control, _ = self.node(stack, "control", "control1", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        origin = f"http://{HOST}:{control}"
        protocol, proto_proc = self.node(self.stack, "protocol", "protocol", CONTROL_BASE_URL=origin)
        gateway, gw_proc = self.node(self.stack, "gateway", "gateway", CONTROL_BASE_URL=origin, GATEWAY_CONTROL_MODE="remote",
            GATEWAY_CONTROL_BASE_URL=origin, GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}")
        team, key = configure(control, upstream, admin)
        wait_for_model_key(gateway, key, [MODEL])
        wait(self.broker.members, lambda n: n == 2, "two consumers on the two-CPU Control")
        first = chat(gateway, key, True)[0]
        self.settled(first)
        original = self.assert_direct(first)
        self.assert_diagnostics(first)
        self.assert_unattributed_trace(protocol, token)
        def status():
            return call(control, "GET", "/internal/billing/mq/status", token)
        def state(target):
            view = wait(status, lambda x: x["state"] == target, target)
            for path in ("/admin/auth/session", "/admin/billing/alerts"):
                self.assertEqual(target, call(control, "GET", path, admin)["mqStatus"]["state"])
            self.assert_mq_metrics(control, token, target)
            return view
        state("healthy")
        calls = upstream.calls.qsize()
        with self.broker.offline():
            state("degraded_outbox")
            self.ready(protocol, True)
            self.ready(gateway, True)
            upstream.stream.allow_usage.clear()
            with ThreadPoolExecutor(max_workers=1) as workers:
                reply = workers.submit(chat, gateway, key, True)
                wait(upstream.calls.qsize, lambda n: n == calls + 1, "supplier during isolated Kafka outage")
                self.assertGreaterEqual(state("unavailable")["dailyPendingCount"], 1)
                self.ready(protocol, False)
                self.ready(gateway, False)
                self.assert_rejected(gateway, protocol, key, token)
                self.assertEqual(calls + 1, upstream.calls.qsize())
                upstream.stream.allow_usage.set()
                second = reply.result(timeout=20)[0]
            pending = f" FROM billing_mq_outbox WHERE request_id='{second}' AND NOT sent"
            wait(lambda: self.sql("SELECT count(*)" + pending), lambda n: n == "3", "two terminal receipts above watermark")
            # Hold the fixture's rows long enough to read the independent public views during recovery.
            self.sql("UPDATE billing_mq_outbox SET claim_until=now()+interval '90 seconds' WHERE NOT sent")
            self.node(stack, "control", "control2", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        self.assertEqual(3, state("recovering")["pendingCount"])
        self.sql("UPDATE billing_mq_outbox SET claim_until='epoch' WHERE NOT sent")
        self.settled(second)
        state("healthy")
        sent = self.sql(f"SELECT event_id,partition_key,digest FROM billing_mq_outbox WHERE request_id='{second}' AND sent ORDER BY seq")
        replayed = sorted(self.broker.records(second), key=lambda r: r[1])
        self.assertEqual(sent.splitlines(), ["|".join((v[2], v[3], hashlib.sha256(v[4].encode()).hexdigest())) for v in replayed])
        self.assertEqual(1, len({v[0] for v in replayed}))
        wait(lambda: Decimal(self.sql(f"SELECT reserved FROM billing_wallet WHERE team_id='{team}'")), lambda n: n == 0, "freeze returned")
        self.ready(gateway, True)
        print("C: four states on session/alerts, cutoff supplier delta 0, admitted terminal rows 3/1, ordered replay, 3 receipts and unique sale", SALE, flush=True)
        with self.broker.offline():
            state("degraded_outbox")
            self.docker("pause", self.container)
            try:
                self.ready(gateway, False)
                self.ready(protocol, False)
                self.assert_rejected(gateway, protocol, key, token)
                self.assertEqual(calls + 1, upstream.calls.qsize())
            finally:
                self.docker("unpause", self.container)
        wait(self.broker.members, lambda n: n == 4, "two Controls in same Kafka group")
        stack.close()
        wait(self.broker.members, lambda n: n == 0, "consumer group empty after broker session expiry", seconds=75)
        self.broker.cli("consumer-groups", "--group", GROUP, "--topic", TOPIC, "--reset-offsets", "--to-earliest", "--execute")
        self.node(stack, "control", "replayed", port=control, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        def caught_up():
            rows = self.broker.cli("consumer-groups", "--describe", "--group", GROUP)
            return [r.split()[5] for r in rows.splitlines() if r.split()[:1] == [GROUP]]
        wait(caught_up, lambda lag: lag == ["0"] * 3, "group offsets consumed again")
        self.settled(first)
        self.settled(second)
        self.poison_and_conflict(original, first)
        print("real rebalance 2 -> 4 -> 0 -> 2; earliest replay, three zero lags, no duplicate sale", flush=True)
        self.dual_outage(upstream, gateway, key, proto_proc, gw_proc)

    def assert_rejected(self, gateway, protocol, key, token):
        def counts(port):
            page = parse_metrics(self.metrics_page(port, token))
            return tuple(page["zooway_mq_admission_rejected_total", (("reason", reason),)]
                         for reason in ("inflight_limit", "channel_unhealthy"))
        ports = (gateway, protocol)
        before = [counts(port) for port in ports]
        for port in ports:
            self.ready(port, False)
        body = {"model": MODEL, "stream": True, "max_tokens": 16, "messages": [{"role": "user", "content": "ping"}]}
        with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(503, response.status, response.read())
        private = {"Authorization": "Bearer " + token, "X-Request-Id": str(uuid.uuid4()), "X-Attempt-Id": str(uuid.uuid4()),
                   "X-Gateway-Endpoint-Id": "ds-flash", "X-Gateway-Public-Model": MODEL,
                   "X-Gateway-Prepaid-Max-Output-Tokens": "16", "X-Request-Deadline-Ms": str(int(time.time()*1000)+10000)}
        with post(protocol, "/internal/chat/completions", body, private) as response:
            self.assertEqual(503, response.status, response.read())
            self.assertEqual("not_dispatched", response.getheader("X-Gateway-Attempt-Result"))
        for port, (full, down) in zip(ports, before):
            self.assertEqual((full, down + 1), counts(port))

    def poison_and_conflict(self, original, request):
        _, _, event, key, text = next(v for v in original if json.loads(v[4])["event"] == "attempt_finished")
        body = json.loads(text)
        altered = dict(body, providerResponseId="conflicting-supplier-receipt")
        self.broker.publish([(event, key, "{"), ("0"*64, key, text), (event, key, json.dumps(altered))])
        wait(lambda: self.sql(f"SELECT usage_status FROM billing_attempt WHERE request_id='{request}'"),
             lambda state: state == "conflicting_records", "conflicting account evidence behind two discarded records")
        log = self.tmp / "replayed" / "control.log"
        for reason, raw in (("invalid_json", "{"), ("identity_or_key_mismatch", text)):
            digest = hashlib.sha256(raw.encode()).hexdigest()
            wait(lambda: log.read_text(encoding="utf-8", errors="replace").splitlines(),
                 lambda lines: any(all(mark in v for mark in ("billing_mq_discarded", "partition=", "offset=", "eventId=",
                                  "requestId=", "reason="+reason, "sha256="+digest)) for v in lines), reason)
        self.assertEqual("1", self.sql(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}' AND kind='sale'"))
        print("bad JSON and wrong event header skipped with locator and digest; next financial conflict retained; unique debit", flush=True)


    def dual_outage(self, upstream, gateway, key, proto, gw):
        upstream.stream.allow_usage.clear()
        count = upstream.calls.qsize()
        starts = """SELECT request_id,coalesce(nullif(payload->>'billingPartitionKey',''),payload->>'prepaidLeaseId','')
            FROM billing_evidence WHERE event='attempt_started' AND NOT deleted"""
        previous = set(self.sql(starts).splitlines())
        with ThreadPoolExecutor(max_workers=1) as pool:
            reply = pool.submit(chat, gateway, key, True)
            wait(upstream.calls.qsize, lambda n: n == count+1, "supplier in flight before dual failure")
            current = wait(lambda: set(self.sql(starts).splitlines())-previous, bool, "first direct receipt before outage")
            rid, lease = current.pop().split("|")
            with self.broker.offline():
                self.docker("pause", self.container)
                try:
                    upstream.stream.allow_usage.set()
                    proto.kill()
                    gw.kill()
                    proto.wait(timeout=8)
                    gw.wait(timeout=8)
                finally:
                    self.docker("unpause", self.container)
            try:
                reply.result(timeout=12)
            except (OSError, AssertionError, HTTPException):
                pass
        self.assertEqual("1", self.sql(f"SELECT count(*) FROM billing_prepaid_lease WHERE id='{lease}' AND NOT deleted"))
        self.assertEqual("1|0|0", self.evidence(rid))
        self.assertEqual(count+1, upstream.calls.qsize())
        print("double outage and process death: one accepted start, existing lease, no invented sale, supplier delta=1",flush=True)


if __name__ == "__main__":
    unittest.main()
