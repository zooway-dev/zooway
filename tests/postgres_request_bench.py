"""Compare primary write load for the same request schedule, with mock JSON/SSE and one/four prepaid teams."""
import argparse
import base64
import hashlib
import json
import math
import secrets
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from decimal import Decimal
from datetime import datetime, timedelta, timezone
from http.server import ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from accounts_smoke import WalletRecord, call, postgres, wait_for_model_key, wait_for_wallet_records
from billing_latency_smoke import MODEL, configure
from chat_chain_smoke import DeepSeekHandler, HOST, USAGE, inference_frames, post, service
from local_mode_smoke import wait_for
from postgres_bench_storage import native_database
from reserve_profile import reserve_profile
from wallet_lock_holders import install_wallet_probe

FRAMES, BURST, WAVES = 96, 8, 6


class Model(DeepSeekHandler):
    def do_POST(self):
        request = json.loads(self.read_body())
        self.upstream_request_id = str(uuid.uuid4())
        if getattr(self.server, "mixed", None) is not None and request["model"] == "capacity-wire":
            self.server.mixed.reply(self, request)
            return
        base = {"id": self.upstream_request_id, "model": request["model"]}
        if not request.get("stream"):
            self.send_json(200, {**base, "object": "chat.completion", "usage": USAGE,
                                 "choices": [{"message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}]})
            return
        assert request["max_tokens"] >= FRAMES
        self.send_response(200)
        self.send_upstream_headers("text/event-stream")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        base["object"] = "chat.completion.chunk"
        frame = {"index": 0, "delta": {"content": "x "}, "finish_reason": None}
        raw = ("data: " + json.dumps({**base, "choices": [frame]}) + "\n\n").encode()
        for _ in range(FRAMES):
            self.send_chunk(raw)
            time.sleep(.002)
        usage = {**USAGE, "completion_tokens": FRAMES, "total_tokens": 100 + FRAMES}
        self.send_chunk(("data: " + json.dumps({**base, "usage": usage, "choices": []}) + "\n\ndata: [DONE]\n\n").encode())
        self.wfile.write(b"0\r\n\r\n")


@contextmanager
def model_server():
    with ThreadingHTTPServer((HOST, 0), Model, bind_and_activate=False) as server:
        server.request_queue_size = 128
        server.server_bind()
        server.server_activate()
        server.keep_alive = False
        server.content_types = {}
        server.request_id_headers = {"/chat/completions": "x-ds-trace-id"}
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


def customer(control, admin):
    name, password = uuid.uuid4().hex, secrets.token_urlsafe(24)
    uid = call(control, "POST", "/admin/accounts/users", admin, {"login": name, "password": password}, expect=201)["id"]
    team = call(control, "POST", "/admin/accounts/teams", admin, {"name": name, "billingMode": "PREPAID"}, expect=201)["id"]
    call(control, "PUT", f"/admin/accounts/teams/{team}/members/{uid}", admin, expect=204)
    call(control, "PUT", f"/admin/accounts/teams/{team}/models", admin, {"models": [MODEL]}, expect=204)
    call(control, "PUT", f"/admin/billing/wallets/{team}/entries/{uuid.uuid4()}", admin,
         {"currency": "CNY", "amount": "1000", "reason": "benchmark"}, expect=204)
    session = call(control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": password})["sessionToken"]
    key = call(control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "benchmark"}, expect=201)
    return team, key["apiKey"]


def request(port, key, stream):
    body = {"model": MODEL, "stream": stream, "max_tokens": 128, "messages": [{"role": "user", "content": "hello"}]}
    with post(port, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
        payload = response.read()
        eof = time.time()
        assert response.status == 200, (response.status, payload[:160])
        if stream:
            assert payload.count(b"data:") == FRAMES + 2 and b"[DONE]" in payload
        else:
            assert json.loads(payload)["usage"]["total_tokens"] == 112
        return str(uuid.UUID(response.getheader("X-Request-Id"))), eof


def p95(values):
    return round(sorted(values)[math.ceil(len(values) * .95) - 1], 2)


def grouped_lookup():
    path = Path(__file__).resolve().parents[1] / "control/src/main/kotlin/org/zooway/control/observability/inference/InferenceFrameRepo.kt"
    query = "SELECT /* inference_piece_dedup */" + path.read_text(encoding="utf-8").split(
        '"""SELECT /* inference_piece_dedup */', 1)[1].split('"""', 1)[0]
    for pos in range(1, 6):
        query = query.replace("?", f"${pos}", 1)
    return query


def time_absent_identities(sql, packed):
    """Isolate PG SELECT execution time for 960 unseen requests x 96 frames after the end-to-end run."""
    if packed:
        statement = "PREPARE bench_sse_absent(text[],text[],text[],bigint[],bigint[]) AS " + grouped_lookup()
        probes = """SELECT format('EXECUTE bench_sse_absent(%L,%L,%L,%L,%L)',
            array_agg(md5('missing-'||n)),array_agg('one'::text),array_agg('sse_chunk'::text),
            array_agg(1),array_agg(96)) FROM generate_series(1,960) n GROUP BY (n-1)/8"""
        expected = 120
    else:
        statement = """PREPARE bench_sse_absent(text,text,text,bigint,bigint) AS SELECT 1 WHERE NOT EXISTS
            (SELECT FROM report_inference_piece WHERE request_id=$1 AND attempt_id=$2 AND event_name=$3 AND event_index=$4 AND piece=$5)"""
        probes = """SELECT format('EXECUTE bench_sse_absent(%L,%L,%L,%s,0)',md5('missing-'||n),'one','sse_chunk',i)
            FROM generate_series(1,960) n CROSS JOIN generate_series(1,96) i"""
        expected = 92160
    # The end-to-end results have already been saved. Discard query output; PG execution time excludes psql round trips.
    value = sql(fr"""SELECT pg_stat_statements_reset();
{statement};
\o /dev/null
{probes}
\gexec
\o
SELECT calls,round(total_exec_time::numeric,2) FROM pg_stat_statements WHERE query LIKE 'PREPARE bench_sse_absent%';""")
    calls, ms = value.strip().splitlines()[-1].split("|")
    assert int(calls) == expected, value[-150:]
    return dict(requests=960, identities=92160, statements=int(calls), totalExecutionMs=float(ms))


def verify_archived_frames(root, sql, packed):
    expected = {}
    epoch = datetime(1970,1,1,tzinfo=timezone.utc)
    for path in (root / "data").rglob("inference*.jsonl"):
        with path.open(encoding="utf-8") as lines:
            events = (frame for line in lines for frame in inference_frames(json.loads(line)))
            for event in events:
                key = (event["requestId"],event["attemptId"],event["event"],event["eventIndex"],event["piece"])
                # Java writes UTC instants with 0, 3, 6 or 9 fractional digits. PG truncates to microseconds.
                seconds, _, fraction = event["timestamp"].removesuffix("Z").partition(".")
                at = datetime.fromisoformat(seconds).replace(tzinfo=timezone.utc, microsecond=int((fraction+"000000")[:6]))
                digest = tuple(hashlib.sha256(base64.b64decode(event.get(field,""))).hexdigest() for field in ("body","output"))
                expected.setdefault(key, ((at-epoch)//timedelta(microseconds=1),event["complete"],*digest))
    table = "report_inference_frame" if packed else "report_inference_piece"
    records = sql(f"""SELECT request_id,attempt_id,event_name,event_index,piece,
        (extract(epoch FROM occurred_at)*1000000)::bigint,complete,encode(sha256(body),'hex'),encode(sha256(output),'hex')
        FROM {table} WHERE NOT deleted""")
    total = len(expected)
    for line in records.splitlines():
        rid,attempt,kind,index,piece,at,complete,body,output = line.split("|")
        key = (rid,attempt,kind,int(index),int(piece))
        assert expected.pop(key)==(int(at),complete=='t',body,output), key
    assert not expected, ("missing archived frames",len(expected))
    return total


def case(root, sql, pg_logs, port, teams, stream, waves, workers=16, profile=False):
    sql("SELECT pg_stat_statements_reset()")
    wal_io_sql = "SELECT wal_write,wal_sync,wal_write_time,wal_sync_time FROM pg_stat_wal"
    io_start = [float(v) for v in sql(wal_io_sql).split("|")] if profile else []
    lsn = sql("SELECT pg_current_wal_insert_lsn()")
    start_logs = len(pg_logs())
    calls = []
    with ThreadPoolExecutor(max_workers=workers) as pool:
        start = time.monotonic()
        for wave in range(waves):
            time.sleep(max(0, start + wave * .5 - time.monotonic()))
            for index in range(BURST):
                team, key = teams[(wave * BURST + index) % len(teams)]
                calls.append((team, pool.submit(request, port, key, stream)))
    responses = [(team, *future.result()) for team, future in calls]
    eof = {rid: finished for _, rid, finished in responses}
    assert len(eof) == len(calls)
    ids = ",".join(f"'{rid}'" for rid in eof)
    sale_rows = f"FROM billing_wallet_entry WHERE kind='sale' AND NOT deleted AND request_id IN ({ids})"
    pending = len(eof) - int(sql("SELECT count(*) " + sale_rows))
    sale = Decimal("0.000504" if stream else "0.000168")
    record = WalletRecord(128, Decimal("0.008704"), "settled", "priced", sale, 1, -sale)
    for team, _ in teams:
        wait_for_wallet_records(sql, team, {rid: record for owner, rid, _ in responses if owner == team})
    charged_amount = -Decimal(sql("SELECT sum(amount) " + sale_rows))
    assert charged_amount == sale * len(eof), ("posted sale total", charged_amount, sale * len(eof))
    local_count = 0
    for path in (root / "data").rglob("inference*.jsonl"):
        with path.open(encoding="utf-8") as lines:
            for line in lines:
                event = json.loads(line)
                if event.get("requestId") in eof:
                    local_count += len(event["frames"]) if event["event"] == "sse_block" else 1
    assert local_count >= len(eof) * 2
    blocks = sql("SELECT to_regclass('report_inference_frame') IS NOT NULL") == "t"
    logical_count = "coalesce(sum(greatest(1,jsonb_array_length(frames))),0)" if blocks else "count(*)"
    table_count = f"SELECT {logical_count} FROM report_inference_piece WHERE request_id IN ({ids})"
    wait_for(lambda: int(sql(table_count)), lambda n: n == local_count, "all captured inference pieces", timeout=90)
    wal = int(sql(f"SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'{lsn}')::bigint"))
    pending_final = len(eof) - int(sql("SELECT count(*) " + sale_rows))
    commits = dict(line.split("|") for line in sql("SELECT request_id,extract(epoch FROM pg_xact_commit_timestamp(xmin)) " + sale_rows).splitlines())
    reserve = {}
    timings = {}
    for path in (root / "access").glob("*.log"):
        for line in path.read_text().splitlines():
            uri, rid, micros, *diagnostic = line.split()
            if uri == "/internal/billing/wallet/reserve" and rid in eof:
                reserve[rid] = int(micros) / 1000
                if profile:
                    timings[rid] = [int(v) for v in diagnostic[0].split(",")]
    assert reserve.keys() == eof.keys(), ("Missing reserve timings", len(reserve), len(eof))
    stats = sql("SELECT sum(calls),round(sum(total_exec_time)::numeric,2) FROM pg_stat_statements WHERE query LIKE 'INSERT INTO report_inference_piece%'")
    inserts, insert_ms = stats.split("|")
    dedup = sql("""SELECT coalesce(sum(calls),0),coalesce(round(sum(total_exec_time)::numeric,2),0)
        FROM pg_stat_statements WHERE query LIKE 'SELECT /* inference_piece_dedup */%'""").split("|")
    assert not blocks or int(dedup[0]) > 0, "Missing grouped identity lookup statistics"
    stored_rows = int(sql(f"SELECT count(*) FROM report_inference_piece WHERE request_id IN ({ids})"))
    # PG logs one 'still waiting' per lock after deadlock_timeout. Match its statement to the same backend.
    waiting = set()
    wallet_waits = 0
    log_delta = pg_logs()[start_logs:]
    for line in log_delta.splitlines():
        pid, _, msg = line.partition("|")
        if "still waiting for" in msg:
            waiting.add(pid)
        elif "STATEMENT:" in msg and pid in waiting:
            wallet_waits += "UPDATE billing_wallet SET" in msg
            waiting.discard(pid)
    first_eof, last_eof = min(eof.values()), max(eof.values())
    charged = {r: float(t) for r, t in commits.items()}
    def uncharged(at):
        return sum(done <= at < charged[r] for r, done in eof.items())
    backlog = [uncharged(first_eof + n) for n in range(0, math.ceil(last_eof - first_eof), 10)]
    measurements = reserve_profile(root, sql, reserve, timings, log_delta, first_eof, last_eof,
                                   {rid: team for team, rid, _ in responses}) if profile else {}
    if profile:
        io_end = [float(v) for v in sql(wal_io_sql).split("|")]
        measurements["pgWalIo"] = dict(zip(("writes", "syncs", "writeMs", "syncMs"),
                (round(b - a, 3) for a, b in zip(io_start, io_end))))
    return {**measurements, "teams": len(teams), "stream": stream, "requests": len(eof), "clientConcurrency": workers,
            "verifiedReservations": len(eof), "verifiedSales": len(eof), "totalDebitCNY": str(charged_amount),
            "walKiBPerCall": round(wal / len(eof) / 1024, 1),
            "firstToLastResponseSeconds": round(last_eof - first_eof, 2),
            "piecesPerCall": round(local_count / len(eof), 1), "storedRowsPerCall":round(stored_rows/len(eof),2),
            "pieceInsertMs":float(insert_ms), "separateDedupMs":float(dedup[1]), "separateDedupCalls":int(dedup[0]),
            "pieceSqlCalls": int(inserts) + int(dedup[0]), "pieceSqlTotalMs": float(insert_ms) + float(dedup[1]),
            "reserveP95Ms": p95(reserve.values()), "walletUpdateWaitsOver5ms": wallet_waits,
            "afterEofChargeP95Ms": p95([max(0, float(commits[r]) - t) * 1000 for r, t in eof.items()]),
            "chargesPendingAfterClients": pending, "chargesPendingAfterDrain": pending_final,
            "pendingEvery10sFromFirstEof": backlog, "lastChargeAfterLastEofMs": round((max(charged.values()) - last_eof) * 1000, 2)}


def run(args):
    root = args.output_dir.resolve() / uuid.uuid4().hex[:12]
    for name in ("gateway", "control", "access"):
        (root / name).mkdir(parents=True)
    print("Benchmark:", root, flush=True)
    with ExitStack() as stack:
        if args.pg_bin:
            db, sql, pg_logs = stack.enter_context(native_database(root, args.pg_bin.resolve()))
        else:
            db, container, docker = stack.enter_context(postgres(measure_commits=True, measure_sql=True, retain_on_failure=root,
                data_dir=root / "pg-volume" if args.pg_bind else None))
            mounts = docker("exec", container, "cat", "/proc/self/mountinfo")
            pg_mount = next(line for line in mounts.splitlines() if line.split()[4] == "/var/lib/postgresql/data")
            (root / "pg-mount.txt").write_text(pg_mount + "\n", encoding="utf-8")
            def sql(statement):
                return docker("exec", "-i", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", input=statement)
            def pg_logs():
                return docker("logs", container, stderr=subprocess.STDOUT)
        sql("CREATE EXTENSION pg_stat_statements")
        sql("ALTER SYSTEM SET log_line_prefix='%p|%n|'")
        if args.profile_reserve:
            sql("ALTER SYSTEM SET track_wal_io_timing=on")
            sql("ALTER SYSTEM SET log_parameter_max_length=0")
            sql("ALTER SYSTEM SET log_min_duration_statement=1000")
        sql("SELECT pg_reload_conf()")
        mock = stack.enter_context(model_server())
        admin, service_token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        cfg = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=service_token,
                   CONTROL_CATALOG_SERVICE_TOKEN=service_token, GATEWAY_ACCOUNTS_REFRESH_INTERVAL="3s",
                   DEEPSEEK_API_KEY="loopback-only", DEEPSEEK_BASE_URL=f"http://{HOST}:{mock.server_port}",
                   ZOOWAY_LOG_DIR=str(root / "data"), CONTROL_CATALOG_REFRESH_INTERVAL="3s")
        diagnostics = {"LOADER_MAIN": "org.zooway.bench.ReserveProfileInitializer"} if args.profile_reserve else {}
        control = stack.enter_context(service("control", dict(cfg, **diagnostics, SERVER_TOMCAT_ACCESSLOG_ENABLED="true",
            SERVER_TOMCAT_ACCESSLOG_DIRECTORY=str(root / "access"), SERVER_TOMCAT_ACCESSLOG_BUFFERED="false",
            SERVER_TOMCAT_ACCESSLOG_PATTERN="%U %{X-Request-Id}i %D" + (" %{reserveTiming}r" if diagnostics else "")),
            root / "control", real_catalog=True, include_test_classes=args.profile_reserve))
        teams = [configure(control, mock, admin)] + [customer(control, admin) for _ in range(3)]
        if args.profile_reserve:
            install_wallet_probe(sql)
        gateway = stack.enter_context(service("gateway", dict(cfg, GATEWAY_CONTROL_MODE="remote",
            GATEWAY_CONTROL_BASE_URL=f"http://{HOST}:{control}", CONTROL_BASE_URL=f"http://{HOST}:{control}"), root / "gateway", real_catalog=True))
        for _, key in teams:
            wait_for_model_key(gateway, key, [MODEL])
        for stream in (False, True):
            case(root, sql, pg_logs, gateway, teams, stream, 1, profile=args.profile_reserve)
        variants = [(teams[:1], False), (teams, True), (teams, False), (teams[:1], True)]
        runs = [(teams[:1], True)] if args.soak else variants + list(reversed(variants))
        for customers, stream in runs:
            result = case(root, sql, pg_logs, gateway, customers, stream, 120 if args.soak else WAVES,
                          workers=args.soak_clients if args.soak else 16, profile=args.profile_reserve)
            print(json.dumps(result), flush=True)
            with (root / "results.jsonl").open("a", encoding="utf-8") as out:
                out.write(json.dumps(result) + "\n")
        lookup = sql("""SELECT query FROM pg_stat_statements WHERE query LIKE 'SELECT /* inference_piece_dedup */%'
            ORDER BY calls DESC LIMIT 1""")
        if lookup:
            # pg_stat_statements normalizes JSON subscripts as parameters too. Use the actual SQL sent by Control.
            query = grouped_lookup()
            plan = json.loads(sql(f"""PREPARE lookup(text[],text[],text[],bigint[],bigint[]) AS {query};
                EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) EXECUTE lookup(
                    ARRAY['new-sse-request'],ARRAY['first'],ARRAY['sse_chunk'],ARRAY[1],ARRAY[96])"""))
        else:
            plan = json.loads(sql("""EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) SELECT 1 WHERE NOT EXISTS
                (SELECT FROM report_inference_piece WHERE request_id='new-sse-request' AND attempt_id='first'
                     AND event_name='sse_chunk' AND event_index=1 AND piece=0)"""))
        (root / "piece-dedup-plan.json").write_text(json.dumps(plan, indent=2), encoding="utf-8")
        ranges = sql("""SELECT json_build_array(s.role,s.instance,s.segment,b.start_offset,b.end_offset)
            FROM report_batch b JOIN report_source s ON s.id=b.source_id
            WHERE s.stream='inference' AND NOT b.deleted AND NOT s.deleted ORDER BY s.id,b.start_offset""")
        (root / "inference-batches.jsonl").write_text(ranges + "\n", encoding="utf-8")
        if args.soak:
            count = verify_archived_frames(root, sql, bool(lookup))
            (root / "verified-frames.json").write_text(json.dumps({"framesIncludingWarmup":count}), encoding="utf-8")
        if args.dedup_replay:
            result = time_absent_identities(sql, bool(lookup))
            (root / "absent-identity-cost.json").write_text(json.dumps(result), encoding="utf-8")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--soak", action="store_true", help="Schedule 960 SSE calls at 16 requests/second against one prepaid wallet")
    cli.add_argument("--soak-clients", type=int, choices=(16, 32), default=32, help="Maximum concurrent requests during the sustained run")
    cli.add_argument("--profile-reserve", action="store_true", help="Load the test-only JDBC timer for wallet reservations")
    cli.add_argument("--dedup-replay", action="store_true", help="Measure only the identity lookup, after saving the end-to-end results")
    storage = cli.add_mutually_exclusive_group()
    storage.add_argument("--pg-bin", type=Path, help="Run native initdb/postgres/psql from this directory, on the output filesystem")
    storage.add_argument("--pg-bind", action="store_true", help="Use the same PG container with PGDATA bind-mounted from the output filesystem")
    cli.add_argument("--output-dir", type=Path, default=Path(__file__).resolve().parents[1] / "logs" / "postgres-request-bench")
    run(cli.parse_args())
