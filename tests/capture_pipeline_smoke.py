"""Follow real fast and slow Protocol streams through PG, ES push and the Filebeat/Logstash pipeline."""
import base64
import hashlib
import http.client
import json
import os
import secrets
import tempfile
import threading
import time
import unittest
import uuid
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from datetime import datetime, timedelta, timezone
from http.server import ThreadingHTTPServer
from pathlib import Path
from zoneinfo import ZoneInfo

from accounts_smoke import call, postgres
from answer_capture_pipeline import check_answers, collect_answer, midnight_answer, read_pages, request_id
from chat_chain_smoke import DeepSeekHandler, HOST, ROOT, inference_frames, post_endpoint, service
from collector_pull_smoke import json_lines, member, start_collectors, write_segment
from http_report_smoke import transfer
from inference_transition_smoke import elasticsearch
from local_mode_smoke import wait_for
from outbound_prompt_smoke import verify_sink as check_outbound, verify_wire
from postgres_bench_storage import native_database


def es_count(port, pattern, query, *, inference=False):
    method = "_search" if inference else "_count"
    body = {"query": query}
    if inference:
        body.update(size=0, track_total_hits=True, aggs={"pieces": {"value_count": {"field": "eventIndex"}}})
    with closing(http.client.HTTPConnection(HOST, port, timeout=10)) as connection:
        connection.request("POST", f"/{pattern}/{method}?allow_no_indices=true&ignore_unavailable=true",
                           json.dumps(body), {"Content-Type":"application/json"})
        with connection.getresponse() as res:
            data = json.load(res)
            if res.status == 503:
                return (-1,-1) if inference else -1
            failures = data.get("_shards", {}).get("failures", [])
            if failures and all(entry["reason"]["type"] == "no_shard_available_action_exception" for entry in failures):
                return (-1,-1) if inference else -1
            assert res.status == 200 and data["_shards"]["failed"] == 0, data
            if inference:
                if data["_shards"]["total"] == 0:
                    assert data["hits"]["total"]["value"] == 0, data
                    return 0, 0
                return int(data["aggregations"]["pieces"]["value"]), data["hits"]["total"]["value"]
            return data["count"]


def model_frames():
    chunks = []
    for i in range(98):
        text = f"逐帧 {i} 🧪" if i != 96 else "界" * 13000
        payload = dict(id="capture-mock", model="mock", choices=[dict(index=0, delta=dict(content=text))])
        raw = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
        chunks.append(b"data: " + raw + b"\n\n")
    chunks.append(b"data: [DONE]\n\n")
    return chunks


class TimedStream(DeepSeekHandler):
    def do_POST(self):
        self.read_body()
        self.close_connection = True
        gates = self.server.gates
        self.send_response(200)
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        frames = self.server.frames
        self.send_chunk(frames[0])
        gates["first"].set()
        if not gates["continue"].wait(12):
            return
        for frame in frames[1:8]:
            self.send_chunk(frame)
            if self.server.slow:
                time.sleep(0.055)
        gates["idle"].set()
        if not gates["finish"].wait(12):
            return
        self.send_chunk(b"".join(frames[8:96]))
        self.send_chunk(frames[96])
        # Split a UTF-8 character across actual network writes, then finish the stream.
        split = frames[97].index("逐".encode()) + 1
        self.send_chunk(frames[97][:split])
        time.sleep(0.12)
        self.send_chunk(frames[97][split:] + frames[-1])
        self.wfile.write(b"0\r\n\r\n")


@contextmanager
def model():
    with ThreadingHTTPServer((HOST, 0), TimedStream) as server:
        server.frames = model_frames()
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


def raw_rows(volume, rid):
    found = []
    for file in volume.rglob("inference*.jsonl"):
        for line in file.read_bytes().splitlines(keepends=True):
            if line.endswith(b"\n"):
                row = json.loads(line)
                if row.get("requestId") == rid and row["event"] in ("sse_chunk", "sse_block"):
                    found.append(row)
    return found


def collect_source(port, server, volume, slow):
    rid = request_id(datetime.now(timezone.utc))
    gates = {name: threading.Event() for name in ("first", "continue", "idle", "finish")}
    server.gates, server.slow = gates, slow

    def chat():
        body = dict(stream=True, messages=[dict(role="user", content="archive")])
        with post_endpoint(port, "ds-flash", body, rid) as response:
            wire = response.read()
            assert response.status == 200 and b"[DONE]" in wire, (response.status, wire[:100])

    with ThreadPoolExecutor(1) as client:
        done = client.submit(chat)
        try:
            if not gates["first"].wait(6):
                if done.done():
                    done.result()
                raise AssertionError("provider did not send its first frame")
            first = wait_for(
                lambda: raw_rows(volume, rid),
                bool,
                "first frame visible before provider continues",
                timeout=1,
            )
            assert len(first) == 1 and first[0]["event"] == "sse_chunk" and first[0]["eventIndex"] == 1
            gates["continue"].set()
            assert gates["idle"].wait(3)
            if slow:
                idle = wait_for(
                    lambda: raw_rows(volume, rid),
                    lambda rows: any(r["event"] == "sse_block" for r in rows),
                    "timer seals a partially filled block while provider is silent",
                    timeout=3,
                )
                assert all(p["eventIndex"] <= 8 for r in idle for p in inference_frames(r))
        finally:
            gates["continue"].set()
            gates["finish"].set()
        done.result(timeout=10)
    rows = wait_for(
        lambda: raw_rows(volume, rid),
        lambda batch: any(
            p["eventIndex"] == len(server.frames) and p["complete"]
            for r in batch
            for p in inference_frames(r)
        ),
        "stream-end flush",
        timeout=4,
    )
    blocks = [row["frames"] for row in rows if row["event"] == "sse_block"]
    assert blocks and any(len(block) > 1 for block in blocks)
    # A transport buffer can end inside any frame. Exact 64-frame sealing is tested on intact events.
    assert len(blocks) >= 2, [len(block) for block in blocks]
    for block in blocks:
        assert (
            len(block) <= 64
            and sum(len(base64.b64decode(p.get(k, ""))) for p in block for k in ("body", "output"))
            <= 32 * 1024
        )
        assert all(p["eventIndex"] not in (97, 98) for p in block)
    expanded = [p for r in rows for p in inference_frames(r)]
    assert any(not p["complete"] for p in expanded if p["eventIndex"] == 98)
    reconstructed = logical_sse(expanded)
    assert [v[2].encode() for v in reconstructed] == server.frames
    return rid, rows


def instant(value):
    # Match the public API's PG microsecond precision on Python 3.10 as well as 3.11+.
    prefix, dot, rest = value.replace("Z", "+00:00").partition(".")
    if not dot:
        return datetime.fromisoformat(prefix)
    end = next((i for i, c in enumerate(rest) if not c.isdigit()), len(rest))
    return datetime.fromisoformat(prefix + "." + (rest[:end] + "000000")[:6] + rest[end:])


def logical_sse(parts):
    by_index = defaultdict(list)
    for p in parts:
        by_index[p["eventIndex"]].append(p)
    timeline = []
    for index, group in sorted(by_index.items()):
        group.sort(key=lambda p: p["piece"])
        assert [p["piece"] for p in group] == list(range(len(group))) and group[-1]["complete"]
        text, delta = (
            b"".join(base64.b64decode(p.get(field, "")) for p in group).decode()
            for field in ("body", "output")
        )
        stamp = instant(group[0]["timestamp"])
        timeline.append((index, stamp, text, delta))
    return timeline


def midnight_copy(original):
    midnight = datetime.now(ZoneInfo("Asia/Shanghai")).replace(hour=0, minute=0, second=0, microsecond=0)
    block = next(r for r in original if r["event"] == "sse_block" and len(r["frames"]) >= 2)
    midpoint = block["frames"][len(block["frames"]) // 2]["eventIndex"]
    rid = request_id(midnight - timedelta(seconds=2))
    rows = json.loads(json.dumps(original))
    for r in rows:
        r["requestId"] = rid
        for p in r.get("frames", [r]):
            # Two event numbers share each microsecond, one source block spans both local dates.
            at = midnight + timedelta(microseconds=(p["eventIndex"] - midpoint) // 2)
            p["timestamp"] = at.astimezone(timezone.utc).isoformat()
        if r["event"] == "sse_block":
            r["timestamp"] = r["frames"][0]["timestamp"]
    return rid, rows


def post_rows(port, token, role, stream, rows, label):
    body = json_lines(rows)
    uri = (
        f"/internal/observability/logs/{role}/{label}/{stream}/"
        + hashlib.sha256(body.splitlines(keepends=True)[0]).hexdigest()
    )
    status, offset = transfer(port, "PUT", uri, token, 0, body, timeout=30)
    assert status == 204 and offset == len(body), (status, offset, len(body))


def verify_sink(work, mode, es, sources, answers=(), outbounds=()):
    work.mkdir()
    prefix = "capture-" + uuid.uuid4().hex[:12]
    admin, token = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    with ExitStack() as stack:
        if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
            volume = Path(tempfile.mkdtemp(prefix="capture-pg-"))
            (work / "postgres-path.txt").write_text(str(volume), encoding="utf-8")
            db, query_db, _ = stack.enter_context(native_database(volume, Path(pg_bin)))
        else:
            db, container, docker = stack.enter_context(postgres(retain_on_failure=work))

            def query_db(statement):
                return docker(
                    "exec", container, "psql", "-XAt", "-U", "postgres", "-d", "llm_gateway", "-c", statement
                ).strip()

        cfg = dict(
            db,
            CONTROL_INFERENCE_CAPTURE="answer",
            CONTROL_INFERENCE_KEYWORD_SEARCH="true",
            CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,
            CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
            ZOOWAY_LOG_REPORT_TOKEN=token,
            TZ="Asia/Shanghai",
            CONTROL_OBSERVABILITY_MODE="control" if mode == "pg" else "elk",
        )
        if mode != "pg":
            cfg.update(
                CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}", CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix
            )
        if mode == "pull":
            cfg.update(ZOOWAY_LOG_REPORT_MODE="pull", CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL="1s")
        control = stack.enter_context(service("control", cfg, work))
        team = call(
            control,
            "POST",
            "/admin/accounts/teams",
            admin,
            {"name": "Trace team", "billingMode": "POSTPAID"},
            expect=201,
        )["id"]
        user, session = member(control, admin, team)
        _, other = member(control, admin, team)
        key = call(
            control,
            "POST",
            "/portal/v1/api/account/keys",
            session,
            {"teamId": team, "name": "archive"},
            expect=201,
        )["id"]
        spool = work / "volume" / "pull"
        if mode == "pull":
            spool.mkdir(parents=True)
            start_collectors(stack, spool, es, "", capture="answer", prefix=prefix, keyword=True, shards=1)

        def submit(role, stream, rows, label):
            if mode == "pull":
                write_segment(spool / role / label / (stream + ".jsonl"), rows)
            else:
                post_rows(control, token, role, stream, rows, label)

        def wait_for_collection(rid, count):
            if mode != "pull":
                return
            query = {"term":{"requestId":rid}}
            wait_for(lambda: es_count(es, prefix + "-inference-*", query), lambda n: n >= count,
                     f"Filebeat delivery of {count} documents for {rid}", timeout=150, interval=.3)

        for sequence, (rid, rows) in enumerate(sources):
            parts = [p for r in rows for p in inference_frames(r)]
            expect = logical_sse(parts)
            owner = dict(
                schemaVersion=2,
                event="gateway_request_finished",
                service="gateway",
                timestamp=expect[-1][1].isoformat(),
                requestId=rid,
                attemptId=rows[0]["attemptId"],
                teamId=team,
                userId=user,
                keyId=key,
                api="chat/completions",
                httpStatus=200,
            )
            other_attempt = dict(
                parts[0], attemptId="unselected", body=base64.b64encode(b"failed-only").decode()
            )
            submit("gateway", "trace", [owner], f"owner-{sequence}")
            submit("protocol", "inference", [other_attempt, *rows], f"data-{sequence}")
            submit("protocol", "inference", rows, f"replay-{sequence}")
            # A previously spooled individual frame can overlap a source block after changing collection modes.
            repeated = next(p for p in parts if p["eventIndex"] == 5)
            submit("protocol", "inference", [repeated], f"single-{sequence}")
            if mode != "pg":
                pattern = prefix + "-inference-*"
                query = {
                    "bool": {
                        "filter": [{"term": {"requestId": rid}}, {"term": {"attemptId": "dispatch-attempt"}}]
                    }
                }

                wait_for(
                    lambda: es_count(es, pattern, query, inference=True)[0],
                    lambda n: n >= len(parts),
                    "all ES frame pieces",
                    timeout=130,
                )
                day = datetime.fromtimestamp(
                    (uuid.UUID(rid).int >> 80) / 1000, ZoneInfo("Asia/Shanghai")
                ).date()
                indices = call(
                    es,
                    "POST",
                    f"/{pattern}/_search",
                    body={"size": 0, "query": query, "aggs": {"days": {"terms": {"field": "_index"}}}},
                )
                assert [b["key"] for b in indices["aggregations"]["days"]["buckets"]] == [
                    f"{prefix}-inference-{day}"
                ]
                first_block = next(row for row in rows if row["event"] == "sse_block")
                block_id = [
                    "source-sse",
                    rid,
                    first_block["attemptId"],
                    first_block["frames"][0]["eventIndex"],
                    first_block["frames"][-1]["eventIndex"],
                ]
                digest = hashlib.sha256(json.dumps(block_id, separators=(",", ":")).encode()).hexdigest()
                physical = call(es, "GET", f"/{prefix}-inference-{day}/_doc/{digest}")
                assert physical["_version"] == 1 and physical["_source"]["frameCount"] == len(
                    first_block["frames"]
                )
            wait_for(
                lambda: query_db(
                    f"SELECT count(*) FROM report_model_request WHERE request_id='{rid}' AND finished"
                ),
                lambda value: value.strip() == "1",
                "owner projected from gateway trace",
                timeout=150,
            )
            events = read_pages(control, f"/admin/observability/requests/{rid}/inference", admin, limit=13)
            selected = [e for e in events if e["attemptId"] == rows[0]["attemptId"]]
            actual = [
                (e["sseIndex"], instant(e["timestamp"]), e["logText"], e.get("sseDelta", ""))
                for e in selected
            ]
            assert actual == expect, (mode, rid, len(actual), len(expect))
            assert all(e["complete"] for e in events) and len(selected) + 1 == len(events)
            mine = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
            visible = read_pages(control, mine, session, limit=13)
            assert [e["sseIndex"] for e in visible] == [r[0] for r in expect]
            assert [e.get("sseDelta", "") for e in visible] == [r[3] for r in expect]
            assert all(e["attemptId"] == rows[0]["attemptId"] and "logText" not in e for e in visible)
            call(control, "GET", mine, other, expect=404)
        if answers:
            check_answers(control, admin, session, other, team, user, key, submit, answers)
        if answers or outbounds or not sources:
            mine = check_outbound(mode, control, admin, session, team, user, key, submit, wait_for_collection)
        if outbounds:
            mine = verify_wire(mode, control, admin, session, team, user, key, submit, es, prefix, outbounds, query_db)
        call(
            control,
            "PUT",
            "/portal/v1/api/account/me/inference-visibility",
            session,
            {"visible": False},
            expect=204,
        )
        call(control, "GET", mine, session, expect=404)
        if mode != "pg":
            sql = "SELECT (SELECT count(*) FROM report_trace_event)+(SELECT count(*) FROM report_inference_piece)"
            assert query_db(sql) == "0"


class CapturePipeline(unittest.TestCase):
    def test_fast_slow_midnight_and_collector_replay(self):
        work = ROOT / "logs/capture-pipeline" / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Capture pipeline artifacts:", work, flush=True)
        with ExitStack() as stack:
            es = stack.enter_context(elasticsearch(work))
            with model() as upstream:
                volume = work / "source"
                cfg = dict(
                    DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}",
                    DEEPSEEK_API_KEY="mock-only",
                    CONTROL_INFERENCE_CAPTURE="raw-frames",
                    ZOOWAY_LOG_DIR=str(volume),
                    ZOOWAY_LOG_REPORT_MODE="pull",
                    ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT="1s",
                )
                with service("protocol", cfg, work) as port:
                    fast = collect_source(port, upstream, volume, False)
                    slow = collect_source(port, upstream, volume, True)
                volume = work / "answers"
                cfg["ZOOWAY_LOG_DIR"] = str(volume)
                cfg.pop("CONTROL_INFERENCE_CAPTURE")
                with service("protocol", cfg, work) as port:
                    answers = [collect_answer(port, upstream, volume, request_id(datetime.now(timezone.utc)), speed)
                               for speed in (False, True)]
                midnight = datetime.now(ZoneInfo("Asia/Shanghai")).replace(hour=0,minute=0,second=0,microsecond=0)
                answers.append(midnight_answer(answers[-1], request_id(midnight-timedelta(seconds=2))))
            sources = [fast, slow, midnight_copy(slow[1])]
            for mode in ("pg", "push", "pull"):
                verify_sink(work / mode, mode, es, sources, answers)
                print(mode, "verified", flush=True)


if __name__ == "__main__":
    unittest.main()
