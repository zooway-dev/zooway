"""Offline HTTP log reporting smoke tests. Package gateway, protocol and control first."""

import hashlib
import http.client
import json
import os
import secrets
import socket
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import NamedTuple

from chat_chain_smoke import HOST, PUBLIC_MODEL, USAGE, VENDOR_MODEL, fake_deepseek, post, run_report, service, service_directory
from local_mode_smoke import wait_for


BASE = "/internal/observability"
REQUESTS = "/admin/observability/requests/"


class Receipt(NamedTuple):
    method: str
    path: str
    offset: int | None
    size: int
    status: int
    ack: int | None


def transfer(port, method, path, token, offset=None, body=None, *, timeout=8):
    headers = {"Authorization": "Bearer " + token}
    if offset is not None:
        headers.update({"Upload-Offset": str(offset), "Content-Type": "application/octet-stream"})
    with closing(http.client.HTTPConnection(HOST, port, timeout=timeout)) as connection:
        connection.request(method, path, body, headers)
        with connection.getresponse() as response:
            response.read()
            acknowledged = response.getheader("Upload-Offset")
            return response.status, int(acknowledged) if acknowledged is not None else None


class ReportProxy(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def forward(self):
        server = self.server
        offset = self.headers.get("Upload-Offset")
        body = self.rfile.read(int(self.headers["Content-Length"])) if self.command == "PUT" else None
        status, acknowledged = 503, None
        response_headers = {}
        paused = server.pause_billing.is_set() and self.command == "PUT" and "/billing/" in self.path
        if server.online.is_set() and not paused:
            # Preserve the actual sender's authentication and cursor on the second hop.
            with closing(http.client.HTTPConnection(HOST, server.control, timeout=8)) as connection:
                headers = {key: self.headers[key] for key in ("Authorization", "Content-Type", "Upload-Offset", "Upload-Observed-Length")
                           if key in self.headers}
                connection.request(self.command, self.path, body, headers)
                with connection.getresponse() as response:
                    response.read()
                    status, acknowledged = response.status, response.getheader("Upload-Offset")
                    response_headers = {name: response.getheader(name) for name in
                                        ("Upload-Framing", "Upload-Verify-Start", "Upload-Verify-End") if response.getheader(name)}
            with server.lock:
                server.receipts.append(Receipt(self.command, self.path, int(offset) if offset is not None else None,
                                               len(body or b""), status, int(acknowledged) if acknowledged else None))
        else:
            server.unavailable.set()

        if (self.command == "PUT" and status == 204 and body and acknowledged is not None
                and self.path.startswith(BASE + "/logs/protocol/pod-a/billing/")):
            receipt = (self.path, int(offset), body, int(acknowledged))
            with server.lock:
                if server.lost is None and receipt[3] == receipt[1] + len(body):
                    server.lost = receipt
                    # Control already replied 204. Close before a single response byte reaches the producer.
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                if receipt == server.lost:
                    server.retransmitted.set()

        self.send_response(status)
        if acknowledged is not None:
            self.send_header("Upload-Offset", acknowledged)
        for name, value in response_headers.items():
            self.send_header(name, value)
        self.send_header("Content-Length", "0")
        self.end_headers()

    do_HEAD = forward
    do_PUT = forward


@contextmanager
def report_proxy(control):
    with ThreadingHTTPServer((HOST, 0), ReportProxy) as proxy:
        proxy.control, proxy.lost = control, None
        proxy.online = threading.Event()
        proxy.pause_billing = threading.Event()
        proxy.receipts = []
        proxy.unavailable = threading.Event()
        proxy.retransmitted = threading.Event()
        proxy.lock = threading.Lock()
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        try:
            yield proxy
        finally:
            proxy.shutdown()
            thread.join()


def snapshot_receipts(proxy):
    with proxy.lock:
        return proxy.receipts.copy()


def received_path(role, instance, stream, segment):
    return Path(role) / ("http-" + instance.encode().hex()) / f"{stream}.{segment}.jsonl"


def source_files(sources):
    result = {}
    for (role, instance), directory in sources.items():
        for path in directory.glob("*.jsonl"):
            try:
                raw = path.read_bytes()
            except FileNotFoundError:
                continue  # A live Logback rollover can rename a path between enumeration and open.
            if raw and raw.endswith(b"\n"):
                first_line = raw[:raw.index(b"\n") + 1]
                stream = path.name.partition(".")[0]
                if stream.startswith("billing-"):
                    segment = format(int(stream[8:]),"x") + hashlib.sha256(stream.encode() + b"\0" + first_line).hexdigest()[1:]
                    stream = "billing"
                else:
                    segment = hashlib.sha256(first_line).hexdigest()
                key = received_path(role, instance, stream, segment)
                result[key] = raw
    return result


def local_terminals(files, requests):
    records = (json.loads(line) for raw in files.values() for line in raw.splitlines())
    # The last non-streaming inference piece can be a separate, empty completion marker.
    terminals = {(record["event"], record.get("requestId")) for record in records if record.get("complete", True)}
    return all((event, request_id) in terminals for request_id in requests for event in
               ("gateway_request_finished", "protocol_request_finished", "upstream_attempt_finished",
                "attempt_finished", "request_outcome", "chat_requesting", "received_no_stream_info"))


@contextmanager
def reporting_database(base):
    # Import here because the account fixture also uses the HTTP proxy in this module.
    from accounts_smoke import postgres
    from postgres_bench_storage import native_database

    with ExitStack() as stack:
        if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
            db, query, _ = stack.enter_context(native_database(base, Path(pg_bin)))
        else:
            db, container, docker = stack.enter_context(postgres())

            def query(statement):
                return docker("exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                              "-d", "llm_gateway", "-c", statement)

        token = secrets.token_urlsafe(32)
        config = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=secrets.token_urlsafe(32),
                      CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
                      ZOOWAY_LOG_REPORT_TOKEN=secrets.token_urlsafe(32))
        yield config, query


def sender_settings(control, proxy, config):
    from runtime_catalog_fixture import control_connection

    return dict(control_connection(control, config["CONTROL_ACCOUNTS_SERVICE_TOKEN"]),
                ZOOWAY_LOG_REPORT_URL=f"http://{HOST}:{proxy.server_port}",
                ZOOWAY_LOG_REPORT_TOKEN=config["ZOOWAY_LOG_REPORT_TOKEN"],
                ZOOWAY_LOG_REPORT_INTERVAL="100ms")


def publish_chat(control, admin, upstream):
    from accounts_smoke import call, issue_model_key

    def publish(resource, body):
        call(control, "PUT", "/admin/catalog/" + resource, admin, body, expect=204)

    publish("providers/deepseek-official", {"name": "Loopback", "baseUrl": f"http://{HOST}:{upstream.server_port}",
                                           "apiKeyEnv": "DEEPSEEK_API_KEY"})
    publish("models/" + VENDOR_MODEL, {"vendorId": "deepseek", "displayName": VENDOR_MODEL, "category": "chat"})
    publish("endpoints/report-chat", {"modelId": VENDOR_MODEL, "providerId": "deepseek-official",
                                      "protocols": ["openai-chat"]})
    publish("publications/" + PUBLIC_MODEL, {"modelId": VENDOR_MODEL, "endpoints": [{"endpointId": "report-chat"}]})
    return issue_model_key(control, admin, [PUBLIC_MODEL], wait_for_gateway=False)


def stored_segments(query):
    # PG retains each accepted byte range's fingerprint, plus any unfinished line, in the cursor transaction.
    rows = query("""SELECT s.role,s.instance,s.stream,s.segment,s.confirmed_offset,
                           octet_length(s.pending_line),encode(sha256(s.pending_line),'hex'),
                           (SELECT json_agg(json_build_array(b.start_offset,b.end_offset,encode(b.sha256,'hex'),
                                       b.complete_events,b.expired_events) ORDER BY b.start_offset)
                            FROM report_batch b WHERE b.source_id=s.id AND NOT b.deleted)
                    FROM report_source s WHERE NOT s.deleted""")
    result = {}
    for row in rows.splitlines():
        role, instance, stream, segment, offset, pending, digest, batches = row.split("|")
        key = received_path(role, instance, stream, segment)
        result[key] = (int(offset), int(pending), digest, json.loads(batches or "[]"))
    return result


def trace_line(model):
    from answer_capture_pipeline import request_id

    at = datetime.now(timezone.utc)
    row = dict(schemaVersion=2, service="gateway", event="gateway_request_finished", timestamp=at.isoformat(),
               requestId=request_id(at), attemptId="first", api="chat/completions", httpStatus=200, publicModel=model)
    return (json.dumps(row, ensure_ascii=False) + "\r\n").encode()


@contextmanager
def fail_report_write(query, table, operation, condition):
    # Only the disposable database is affected. A sequence advance survives rollback and proves our
    # trigger, not an unrelated 503, caused the rejected write.
    query(f"""CREATE SEQUENCE smoke_fault_hits;
              CREATE FUNCTION smoke_report_fault() RETURNS trigger LANGUAGE plpgsql AS $$
              BEGIN
                PERFORM nextval('smoke_fault_hits');
                RAISE EXCEPTION 'intentional report write failure';
              END; $$;
              CREATE TRIGGER smoke_report_fault AFTER {operation} ON {table}
              FOR EACH ROW WHEN ({condition}) EXECUTE FUNCTION smoke_report_fault();""")
    try:
        yield
        if query("SELECT is_called FROM smoke_fault_hits") != "t":
            raise AssertionError(f"Report never reached the injected {table} failure")
    finally:
        query(f"""DROP TRIGGER smoke_report_fault ON {table};
                  DROP FUNCTION smoke_report_fault();
                  DROP SEQUENCE smoke_fault_hits;""")


class HttpReportSmoke(unittest.TestCase):
    def test_replacement_finishes_old_billing_at_the_postgres_cursor(self):
        from accounts_smoke import postgres
        from answer_capture_pipeline import request_id
        from postgres_bench_storage import native_database

        with ExitStack() as stack:
            base = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            pg_bin = os.getenv("CAPTURE_TEST_PG_BIN")
            database = native_database(base, Path(pg_bin)) if pg_bin else postgres()
            db, _, _ = stack.enter_context(database)
            token = secrets.token_urlsafe(32)
            config = dict(db, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, ZOOWAY_LOG_REPORT_TOKEN=token,
                          CONTROL_ACCOUNTS_ADMIN_TOKEN=secrets.token_urlsafe(32))
            control = stack.enter_context(service("control", config, base))
            proxy = stack.enter_context(report_proxy(control))
            proxy.online.set()

            old = base / "spool" / "gateway" / "previous"
            old.mkdir(parents=True)
            (old / ".llm-writer").touch()
            at = datetime.now(timezone.utc)
            event = dict(schemaVersion=2, service="gateway", timestamp=at.isoformat(), event="request_outcome",
                         attemptId="first", delivery="undelivered", httpStatus=400, dispatched=False)
            first, last = [json.dumps(dict(event, requestId=request_id(at))).encode() + b"\n" for _ in range(2)]
            segment = hashlib.sha256(first).hexdigest()
            source = old / "billing.1.jsonl"
            source.write_bytes(first + last)
            os.utime(source, (1, 1))
            path = f"{BASE}/logs/gateway/previous/billing/{segment}"
            self.assertEqual(transfer(control, "PUT", path, token, 0, first), (204, len(first)))

            settings = {"ZOOWAY_LOG_DIR": str(base / "spool"), "ZOOWAY_INSTANCE_ID": "replacement",
                        "ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{proxy.server_port}", "ZOOWAY_LOG_REPORT_TOKEN": token}
            stack.enter_context(service("gateway", settings, base))
            end = len(first + last)
            self.check_resumed_uploads(proxy, {path: (len(first), end)})
            self.assertEqual(transfer(control, "HEAD", path, token), (200, end))
            wait_for(old.exists, lambda exists: not exists, "confirmed old billing directory removed")

    def check_stored(self, query, expected, *, await_upload=False):
        lengths = {key: len(raw) for key, raw in expected.items()}

        def offsets(rows):
            return {key: values[0] for key, values in rows.items()}

        if await_upload:
            stored = wait_for(lambda: stored_segments(query), lambda rows: offsets(rows) == lengths,
                              "all PostgreSQL cursors to match the original segments", timeout=45, interval=.2)
        else:
            stored = stored_segments(query)
        self.assertEqual(offsets(stored), lengths)
        for key, raw in expected.items():
            confirmed, pending, digest, batches = stored[key]
            tail = raw.rpartition(b"\n")[2]
            self.assertEqual((pending, digest), (len(tail), hashlib.sha256(tail).hexdigest()), key)
            cursor = 0
            for start, end, fingerprint, complete, expired in batches:
                self.assertEqual(start, cursor, key)
                self.assertLess(start, end)
                self.assertLessEqual(end, min(confirmed, start + 1024 * 1024))
                part = raw[start:end]
                self.assertEqual(fingerprint, hashlib.sha256(part).hexdigest(), (key, start, end))
                self.assertEqual((complete, expired), (part.count(b"\n"), 0), key)
                cursor = end
            self.assertEqual(cursor, confirmed, key)

    def check_trace_line(self, control, admin, raw, *, visible=True):
        from accounts_smoke import call

        expected = json.loads(raw)
        path = REQUESTS + expected["requestId"]
        if not visible:
            call(control, "GET", path, admin, expect=404)
            return
        detail = call(control, "GET", path, admin)
        self.assertEqual(detail["events"], [expected])
        self.assertFalse(detail["truncated"])

    def test_sender_splits_large_segment_across_utf8_bytes(self):
        with service_directory() as temp, reporting_database(Path(temp)) as (config, query):
            base = Path(temp)
            volume = base / "producer"
            old = volume / "gateway" / "retained" / "trace.1.jsonl"
            old.parent.mkdir(parents=True)
            (old.parent / ".llm-writer").touch()
            # With Upload-Framing=jsonl, a short first line would be sent separately. Make the first
            # line itself longer than the cap, with exactly one byte of the character in the first PUT.
            batch = 1024 * 1024
            first = trace_line("中")
            first = first.replace(b'"publicModel"', b' ' * (batch - 1 - first.index("中".encode())) + b'"publicModel"')
            second = trace_line("下一条")
            payload = first + second
            self.assertEqual(payload[batch - 1:batch + 2], "中".encode())
            old.write_bytes(payload)
            segment = hashlib.sha256(first).hexdigest()
            path = f"{BASE}/logs/gateway/retained/trace/{segment}"
            with service("control", config, base) as control, report_proxy(control) as proxy:
                proxy.online.set()
                settings = dict(sender_settings(control, proxy, config), ZOOWAY_LOG_DIR=str(volume),
                                ZOOWAY_LOG_REPORT_INTERVAL="1h", ZOOWAY_INSTANCE_ID="new")

                def accepted_batches():
                    return [(r.offset, r.size, r.ack) for r in snapshot_receipts(proxy)
                            if r.method == "PUT" and r.path == path and r.status == 204]

                with service("gateway", settings, base, real_catalog=True):
                    actual = wait_for(accepted_batches, lambda accepted: len(accepted) >= 2, "multi-batch archive")
                    self.assertEqual(actual, [(0, batch, batch), (batch, len(payload) - batch, len(payload))])
                    self.check_stored(query, {received_path("gateway", "retained", "trace", segment): payload})
                    self.assertEqual(transfer(control, "HEAD", path, config["ZOOWAY_LOG_REPORT_TOKEN"]), (200, len(payload)))
                    for line in (first, second):
                        self.check_trace_line(control, config["CONTROL_ACCOUNTS_ADMIN_TOKEN"], line)

    def send_chat(self, gateway, key, upstream, requests, prompt):
        body = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": prompt}]}
        with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(response.status, 200)
            reply = json.load(response)
            self.assertEqual(reply["usage"], USAGE)
            self.assertEqual(reply["model"], PUBLIC_MODEL)
            request_id = response.headers["X-Request-Id"]
        path, sent, _, upstream_id = upstream.calls.get(timeout=2)
        self.assertEqual((path, sent["model"], sent["messages"]), ("/chat/completions", VENDOR_MODEL, body["messages"]))
        self.assertNotIn(request_id, requests)
        requests[request_id] = upstream_id

    def check_queries(self, control, admin, upstream_requests, files, query):
        from accounts_smoke import call

        # Audit details intentionally omit raw provider usage. Check it on the digest-verified
        # source together with the API's trace projection and the independent billing receipts.
        traces = [json.loads(line) for path, raw in files.items() if path.name.startswith("trace.")
                  for line in raw.splitlines()]
        required = {"gateway_request_started", "gateway_route_selected", "gateway_request_finished",
                    "upstream_attempt_started", "upstream_attempt_finished", "protocol_request_finished"}
        count = len(upstream_requests)
        aggregate = query(f"""SELECT count(*),count(*) FILTER (WHERE usage_status='consistent'),
                                    count(*) FILTER (WHERE usage_status='conflicting_records'),
                                    count(*) FILTER (WHERE usage_status NOT IN ('consistent','conflicting_records')),
                                    sum(cache_hit),sum(cache_miss),sum(output_tokens)
                             FROM billing_attempt WHERE public_model='{PUBLIC_MODEL}' AND NOT deleted""")
        self.assertEqual(list(map(int, aggregate.split("|"))), [count, count, 0, 0, count * 80, count * 20, count * 12])
        self.assertEqual(query(f"""SELECT count(*),count(*) FILTER (WHERE finished)
                                  FROM report_model_request WHERE public_model='{PUBLIC_MODEL}' AND NOT deleted"""),
                         f"{count}|{count}")
        details = {}
        totals = dict.fromkeys(("inputTokens", "cacheHitTokens", "cacheMissTokens", "outputTokens", "totalTokens"), 0)
        for request_id, upstream_id in upstream_requests.items():
            detail = call(control, "GET", REQUESTS + request_id, admin)
            self.assertFalse(detail["truncated"])
            events = detail["events"]
            self.assertTrue(required <= {e["event"] for e in events})
            bill = call(control, "GET", "/admin/v1/api/billing/requests/" + request_id, admin,
                        headers={"Accept": "application/vnd.llmgateway.control.v1+json"})
            attempt, = bill["attempts"]
            self.assertEqual(attempt["usageStatus"], "consistent")
            self.assertEqual((attempt["cacheHit"], attempt["cacheMiss"], attempt["cacheWrite"], attempt["outputTokens"]),
                             (80, 20, -1, 12))
            self.assertCountEqual([e["event"] for e in bill["evidence"]],
                                  ["attempt_started", "attempt_finished", "request_outcome"])
            receipt, = [e for e in bill["evidence"] if e["event"] == "attempt_finished"]
            finish, = [e for e in events if e["event"] == "upstream_attempt_finished"]
            source, = [e for e in traces if e["event"] == "upstream_attempt_finished" and e["requestId"] == request_id]
            self.assertEqual(source["usage"], USAGE)
            self.assertEqual(bill["deliveredAttemptId"], attempt["attemptId"])
            for row in (receipt, finish, source):
                self.assertEqual((row["attemptId"], row["providerRequestId"]), (attempt["attemptId"], upstream_id))
                self.assertEqual(row["reconciliation"]["status"], "consistent")
                self.assertEqual([row["reconciliation"][field] for field in totals], [100, 80, 20, 12, 112])
            self.assertEqual(finish["reconciliation"]["cacheWriteTokens"], -1)
            for field in totals:
                totals[field] += finish["reconciliation"][field]
            details[request_id] = detail, bill
        self.assertEqual(list(totals.values()), [count * n for n in (100, 80, 20, 12, 112)])
        return details

    def test_four_senders_recover_rolled_files_and_lost_accepted_put(self):
        from accounts_smoke import wait_for_model_key

        with service_directory() as temp, reporting_database(Path(temp)) as (config, query), fake_deepseek() as upstream:
            base = Path(temp)
            admin = config["CONTROL_ACCOUNTS_ADMIN_TOKEN"]
            requests, sources = {}, {}
            with service("control", config, base) as control, report_proxy(control) as proxy, ExitStack() as apps:
                key = publish_chat(control, admin, upstream)
                sender = dict(sender_settings(control, proxy, config), ZOOWAY_LOG_DIR="./logs",
                              ZOOWAY_LOG_MAX_FILE_SIZE="1KB")

                def start(role, instance, **options):
                    work = base / f"{role}-{instance}"
                    work.mkdir()
                    sources[role, instance] = work / "logs" / role / instance
                    env = dict(sender, ZOOWAY_INSTANCE_ID=instance, **options)
                    return apps.enter_context(service(role, env, work, real_catalog=True))

                gateways = []
                for instance in ("pod-a", "pod-b"):
                    # Four requests must rotate a billing segment even if all their hashes differ.
                    protocol = start("protocol", instance, DEEPSEEK_API_KEY=secrets.token_urlsafe(32),
                                     DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}",
                                     ZOOWAY_LOG_REPORT_BILLING_SHARDS="1")
                    gateways.append(start("gateway", instance, GATEWAY_PROTOCOL_MODE="remote",
                                          GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}"))
                for gateway in gateways:
                    wait_for_model_key(gateway, key, [PUBLIC_MODEL])
                for i in range(4):
                    for gateway in gateways:
                        self.send_chat(gateway, key, upstream, requests, f"report-smoke-{i}")
                self.assertTrue(upstream.calls.empty())
                self.assertTrue(proxy.unavailable.wait(8), "no report attempted while Control was unavailable")
                self.assertEqual(stored_segments(query), {})
                self.assertEqual(query("SELECT count(*) FROM report_model_request"), "0")

                expected = wait_for(lambda: source_files(sources), lambda files: local_terminals(files, requests),
                                    "all local terminal records")
                for instance in ("pod-a", "pod-b"):
                    self.assertTrue(any(sources["protocol", instance].glob("billing-*.*.jsonl")), instance)
                    self.assertTrue(any(sources["gateway", instance].glob("trace.*.jsonl")), instance)
                proxy.online.set()
                self.assertTrue(proxy.retransmitted.wait(45), "no identical sender retry after Control's 204 was lost")
                self.check_stored(query, expected, await_upload=True)
                self.assertEqual(query("SELECT count(*) FROM report_batch WHERE conflicts <> '[]'"), "0")
                details = self.check_queries(control, admin, requests, expected, query)

            # The restarted Control can read only the durable database, never a local replay directory.
            recovered = base / "restarted"
            recovered.mkdir()
            with service("control", config, recovered) as restarted:
                self.check_stored(query, expected)
                self.assertEqual(self.check_queries(restarted, admin, requests, expected, query), details)
                self.assertEqual(source_files(sources), expected)
                traces = sorted(path for folder in sources.values() for path in folder.glob("trace*.jsonl"))
                report = run_report(traces, (640, 160, 96), 0)
                self.assertEqual(report["confirmedAttempts"], len(requests))

    def test_embedded_replacement_resumes_previous_instance_at_confirmed_offsets(self):
        from accounts_smoke import wait_for_model_key

        with service_directory() as temp, reporting_database(Path(temp)) as (reader, query), fake_deepseek() as upstream:
            base = Path(temp)
            volume = base / "gateway-volume"
            admin = reader["CONTROL_ACCOUNTS_ADMIN_TOKEN"]
            with socket.socket() as unused, service("control", reader, base) as control, report_proxy(control) as proxy:
                unused.bind((HOST, 0))  # No remote Protocol is listening.
                key = publish_chat(control, admin, upstream)
                config = dict(sender_settings(control, proxy, reader), GATEWAY_PROTOCOL_MODE="embedded",
                              GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{unused.getsockname()[1]}",
                              DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}", DEEPSEEK_API_KEY=secrets.token_urlsafe(32),
                              ZOOWAY_LOG_DIR=str(volume), ZOOWAY_LOG_REPORT_BILLING_SHARDS="1",
                              ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="2s")
                requests, sources = {}, {}

                def start(instance, graceful=False):
                    work = base / instance
                    work.mkdir()
                    sources["gateway", instance] = volume / "gateway" / instance
                    settings = dict(config, ZOOWAY_INSTANCE_ID=instance)
                    if graceful:
                        settings.update(ZOOWAY_LOG_REPORT_INTERVAL="1h", ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="15s")
                    return service("gateway", settings, work, controlled_shutdown=graceful, real_catalog=True)

                proxy.online.set()
                with start("previous") as gateway:
                    wait_for_model_key(gateway, key, [PUBLIC_MODEL])
                    self.send_chat(gateway, key, upstream, requests, "confirmed before restart")
                    prefix = wait_for(lambda: source_files(sources), lambda files: local_terminals(files, requests),
                                      "previous instance's initial records")
                    self.assertEqual({p.name.split(".")[0] for p in prefix}, {"billing", "trace", "inference"})
                    self.check_stored(query, prefix, await_upload=True)
                    self.check_queries(control, admin, requests, prefix, query)
                    proxy.online.clear()
                    self.send_chat(gateway, key, upstream, requests, "pending on previous volume")
                    pending = wait_for(lambda: source_files(sources), lambda files: local_terminals(files, requests),
                                       "previous instance's pending trace and billing")
                    self.assertTrue(proxy.unavailable.wait(8))
                self.check_stored(query, prefix)
                self.assertEqual(source_files(sources), pending)
                self.assertTrue(prefix.keys() <= pending.keys())
                targets = {}
                for file, raw in pending.items():
                    stream, segment, _ = file.name.split(".")
                    confirmed = prefix.get(file, b"")
                    self.assertTrue(raw.startswith(confirmed))
                    if len(raw) > len(confirmed):
                        targets[f"{BASE}/logs/gateway/previous/{stream}/{segment}"] = (len(confirmed), len(raw))
                self.assertEqual({path.split("/")[-2] for path, (offset, _) in targets.items() if offset > 0},
                                 {"billing", "trace", "inference"})

                with proxy.lock:
                    proxy.receipts.clear()
                proxy.online.set()
                with start("replacement", graceful=True) as (gateway, process):
                    # The new JVM has no business records yet. All three streams must resume at the old cursors.
                    self.check_resumed_uploads(proxy, targets)
                    self.check_stored(query, pending)
                    self.check_queries(control, admin, requests, pending, query)

                    wait_for_model_key(gateway, key, [PUBLIC_MODEL])
                    self.send_chat(gateway, key, upstream, requests, "new instance")
                    # Its next poll is an hour away. The shutdown path must flush and send this request.
                    self.check_stored(query, pending)
                    process.stdin.close()
                    self.assertEqual(process.wait(timeout=20), 0)
                    final = source_files(sources)
                    self.assertTrue(local_terminals(final, requests))
                    self.check_stored(query, final)
                    self.check_queries(control, admin, requests, final, query)
                    self.assertTrue(upstream.calls.empty())

    def check_resumed_uploads(self, proxy, targets):
        ends = {(path, end) for path, (_, end) in targets.items()}
        receipts = wait_for(
            lambda: snapshot_receipts(proxy),
            lambda rows: ends <= {(r.path, r.ack) for r in rows if r.method == "PUT" and r.status == 204},
            "accepted PUTs from previous instance's retained files",
        )
        for path, (start_offset, end) in targets.items():
            if start_offset:
                self.assertIn(Receipt("HEAD", path, None, 0, 200, start_offset), receipts)
            else:
                self.assertTrue(any(r.method == "HEAD" and r.path == path and r.status == 404
                                    and r.ack in (None, 0) for r in receipts))
            cursor = start_offset
            for receipt in receipts:
                if receipt.method != "PUT" or receipt.path != path:
                    continue
                self.assertEqual(receipt.offset, cursor, "resent confirmed bytes or skipped a range")
                if receipt.status == 204:
                    cursor += receipt.size
                    self.assertEqual(receipt.ack, cursor)
            self.assertEqual(cursor, end)

    def check_overlap(self, control, path, token, offset, body, durable, verify):
        headers = {"Authorization": "Bearer " + token, "Upload-Offset": str(offset),
                   "Content-Type": "application/octet-stream"}
        with closing(http.client.HTTPConnection(HOST, control, timeout=8)) as conn:
            conn.request("PUT", path, body, headers)
            with conn.getresponse() as response:
                response.read()
                self.assertEqual((response.status, response.getheader("Upload-Offset")), (409, str(durable)))
                self.assertEqual(response.getheader("Upload-Framing"), "jsonl")
                self.assertEqual((response.getheader("Upload-Verify-Start"), response.getheader("Upload-Verify-End")),
                                 tuple(map(str, verify)))

    def test_overlapping_batches_partial_utf8_and_storage_failure(self):
        with service_directory() as temp, reporting_database(Path(temp)) as (config, query):
            base = Path(temp)
            token = config["ZOOWAY_LOG_REPORT_TOKEN"]
            admin = config["CONTROL_ACCOUNTS_ADMIN_TOKEN"]
            with service("control", config, base) as control:
                first, second, third = (trace_line(f"中文-{i}") for i in range(3))
                segment = hashlib.sha256(first).hexdigest()
                path = f"{BASE}/logs/gateway/batch-test/trace/{segment}"
                source = received_path("gateway", "batch-test", "trace", segment)

                def put(offset, data):
                    return transfer(control, "PUT", path, token, offset, data)

                self.assertEqual(transfer(control, "HEAD", path, token)[0], 404)
                self.assertEqual(transfer(control, "PUT", path, "wrong-offline-token", 0, first)[0], 401)
                self.assertEqual(put(0, first + bytes(1024 * 1024))[0], 413)
                self.assertEqual(stored_segments(query), {})
                cut = second.index("中".encode()) + 1
                prefix = first + second[:cut]
                self.assertEqual(put(0, prefix), (204, len(prefix)))
                self.assertEqual(transfer(control, "HEAD", path, token), (200, len(prefix)))
                self.check_trace_line(control, admin, first)
                self.check_trace_line(control, admin, second, visible=False)
                self.assertEqual(put(len(first), b"!"), (409, len(prefix)))
                self.assertEqual(put(len(prefix) + 1, b"gap"), (409, len(prefix)))
                self.check_stored(query, {source: prefix})

                # A re-sliced overlap must verify the original batch, then send just its missing suffix.
                self.check_overlap(control, path, token, len(first), second, len(prefix), (0, len(prefix)))
                self.assertEqual(put(0, prefix), (204, len(prefix)))
                full = first + second
                self.assertEqual(put(len(prefix), second[cut:]), (204, len(full)))
                self.check_overlap(control, path, token, 0, first, len(full), (0, len(prefix)))
                self.assertEqual(put(0, prefix), (204, len(full)))
                self.check_trace_line(control, admin, second)
                conflict = prefix[:-1] + b"!"
                for _ in range(2):
                    self.assertEqual(put(0, conflict), (409, len(full)))
                self.assertEqual(query("""SELECT jsonb_array_length(conflicts),conflicts->0->>'receivedSha256'
                                          FROM report_batch WHERE start_offset=0"""),
                                 "1|" + hashlib.sha256(conflict).hexdigest())
                self.check_stored(query, {source: full})

                # Two uploaders arrive at the same durable boundary. Busy can retry the identical range.
                start = threading.Barrier(2)

                def concurrent_put():
                    start.wait(timeout=5)
                    return put(len(full), third)

                committed = full + third
                with ThreadPoolExecutor(max_workers=2) as pool:
                    replies = [pool.submit(concurrent_put) for _ in range(2)]
                    statuses = [reply.result() for reply in replies]
                self.assertIn((204, len(committed)), statuses)
                self.assertTrue(set(statuses) <= {(204, len(committed)), (503, None)}, statuses)
                self.assertEqual(put(len(full), third), (204, len(committed)))
                self.check_stored(query, {source: committed})
                self.assertEqual(query("SELECT count(*) FROM report_batch"), "3")

                # The event write fails after the source row has been created, before a receipt can be published.
                blocked = trace_line("写入失败")
                blocked_segment = hashlib.sha256(blocked).hexdigest()
                blocked_path = f"{BASE}/logs/gateway/disk-test/trace/{blocked_segment}"
                blocked_id = json.loads(blocked)["requestId"]
                with fail_report_write(query, "report_trace_event", "INSERT", f"NEW.request_id='{blocked_id}'"):
                    self.assertEqual(transfer(control, "PUT", blocked_path, token, 0, blocked), (503, None))
                self.assertEqual(transfer(control, "HEAD", blocked_path, token)[0], 404)
                self.check_trace_line(control, admin, blocked, visible=False)
                self.check_stored(query, {source: committed})
                self.assertEqual(transfer(control, "PUT", blocked_path, token, 0, blocked), (204, len(blocked)))
                self.check_trace_line(control, admin, blocked)
                expected = {source: committed, received_path("gateway", "disk-test", "trace", blocked_segment): blocked}
                self.check_stored(query, expected)

                # Fail the final cursor update after the event, summary and batch have all been written.
                uncommitted = trace_line("未确认")
                with fail_report_write(query, "report_source", "UPDATE OF confirmed_offset",
                                       f"NEW.instance='batch-test' AND NEW.confirmed_offset={len(committed + uncommitted)}"):
                    self.assertEqual(put(len(committed), uncommitted), (503, None))
                self.assertEqual(transfer(control, "HEAD", path, token), (200, len(committed)))
                self.check_stored(query, expected)
                self.check_trace_line(control, admin, uncommitted, visible=False)
                self.assertEqual(query("SELECT count(*) FROM report_model_request"), "4")
                self.assertEqual(query("SELECT count(*) FROM report_batch"), "4")

            recovered = base / "recovered"
            recovered.mkdir()
            with service("control", config, recovered) as control:
                self.check_stored(query, expected)
                self.check_trace_line(control, admin, third)
                self.check_trace_line(control, admin, uncommitted, visible=False)
                self.assertEqual(transfer(control, "HEAD", path, token), (200, len(committed)))
                final = trace_line("恢复后")
                self.assertEqual(transfer(control, "PUT", path, token, len(committed), final),
                                 (204, len(committed + final)))
                expected[source] = committed + final
                self.check_stored(query, expected)
                self.check_trace_line(control, admin, final)
                self.check_trace_line(control, admin, uncommitted, visible=False)
                self.assertEqual(query("SELECT count(*) FROM report_model_request"), "5")
                self.assertEqual(query("SELECT count(*) FROM report_batch"), "5")


if __name__ == "__main__":
    unittest.main()
