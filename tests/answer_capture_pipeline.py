"""Exercise a semantic answer from a live streaming HTTP exchange through the administrative and portal APIs."""
from collections import defaultdict
from datetime import datetime, timedelta, timezone
import json
import secrets
import threading
import uuid
from urllib.parse import urlencode
from zoneinfo import ZoneInfo

from accounts_smoke import call
from chat_chain_smoke import inference_bytes, post_endpoint
from local_mode_smoke import wait_for


def request_id(at):
    value = int(at.timestamp() * 1000) << 80 | 7 << 76 | 2 << 62 | secrets.randbits(62)
    return str(uuid.UUID(int=value))


def answer_rows(directory, request_id):
    found = []
    for path in directory.rglob("inference*.jsonl"):
        for line in path.read_bytes().splitlines(keepends=True):
            if not line.endswith(b"\n"):
                continue
            row = json.loads(line)
            if row.get("requestId") == request_id and row["event"] == "sse_answer":
                found.append(row)
    return found


def payloads(rows):
    grouped = defaultdict(list)
    for row in rows:
        grouped[row["eventIndex"]].append(row)
    records = []
    for index, parts in sorted(grouped.items()):
        parts.sort(key=lambda p: p["piece"])
        if not parts[-1]["complete"]:
            continue
        assert [p["piece"] for p in parts] == list(range(len(parts)))
        record = json.loads(b"".join(inference_bytes(p) for p in parts))
        assert record["partIndex"] == index and all(not p.get("output") for p in parts)
        records.append(record)
    return records


def collect_answer(port, upstream, directory, request_id, slow):
    gates = {key:threading.Event() for key in ("first", "continue", "idle", "finish")}
    gates["continue"].set()
    gates["finish"].set()
    upstream.gates, upstream.slow = gates, slow
    body = dict(stream=True, messages=[dict(role="user", content="Archive this answer")])
    with post_endpoint(port, "ds-flash", body, request_id) as response:
        wire = response.read()
        assert response.status == 200 and b"[DONE]" in wire
    expected = "".join(json.loads(frame[5:])["choices"][0]["delta"]["content"] for frame in upstream.frames[:-1])
    rows = wait_for(lambda:answer_rows(directory, request_id),
                    lambda found:any(p["final"] for p in payloads(found)), "semantic answer flushed", timeout=10)
    records = payloads(rows)
    actual = "".join(part["value"] for p in records for part in p["parts"] if part["type"] == "text")
    assert actual == expected and not records[-1]["interrupted"] and records[-1]["ttftMs"] >= 0
    assert len(records) > 1 and sum(p["final"] for p in records) == 1
    return request_id, rows, expected


def midnight_answer(source, new_id):
    _, rows, expected = source
    midnight = datetime.now(ZoneInfo("Asia/Shanghai")).replace(hour=0, minute=0, second=0, microsecond=0)
    mapped = []
    for row in rows:
        at = midnight + timedelta(microseconds=row["eventIndex"] - 1)
        mapped.append(dict(row, requestId=new_id, timestamp=at.astimezone(timezone.utc).isoformat()))
    return new_id, mapped, expected


def read_pages(control, url, credential, limit=1):
    cursor = ""
    events = []
    seen = set()
    while True:
        query = urlencode({"limit": limit, "after": cursor})
        page = call(control, "GET", url + "?" + query, credential)
        events.extend(page["events"])
        cursor = page["nextCursor"]
        if not cursor:
            return events
        assert cursor not in seen and len(seen) < 100
        seen.add(cursor)


def check_answers(control, admin, session, other, team, user, key, submit, sources):
    for index, (rid, rows, expected) in enumerate(sources):
        selected = rows[0]["attemptId"]
        owner = dict(schemaVersion=2, event="gateway_request_finished", service="gateway", requestId=rid,
                     attemptId=selected, timestamp=rows[-1]["timestamp"], teamId=team, userId=user,
                     keyId=key, api="chat/completions", httpStatus=200)
        submit("gateway", "trace", [owner], f"answer-owner-{index}")
        submit("protocol", "inference", [dict(p,attemptId="unselected") for p in rows]+rows, f"answers-{index}")
        submit("protocol", "inference", rows, f"answer-replay-{index}")
        admin_path = f"/admin/observability/requests/{rid}/inference"
        count = len(payloads(rows))
        events = wait_for(lambda:read_pages(control, admin_path, admin),
                          lambda found:len(found)==2*count, "complete replayed answers in both attempts",timeout=150)
        mine = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
        def portal():
            try:
                return read_pages(control, mine, session)
            except AssertionError as failure:
                if "404" in str(failure):
                    return []
                raise
        visible = wait_for(portal,lambda found:len(found)==count,"final attempt ownership in portal",timeout=150)
        assert all(e["attemptId"]==selected and "logText" not in e for e in visible)
        for view in ([e for e in events if e["attemptId"]==selected], visible):
            assert [e["payload"]["partIndex"] for e in view] == list(range(count))
            assert sum(e["payload"]["final"] for e in view) == 1
            assert "".join(e.get("sseDelta","") for e in view) == expected
        call(control, "GET", mine, other, expect=404)
