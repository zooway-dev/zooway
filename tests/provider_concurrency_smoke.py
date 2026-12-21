"""Exercise pool isolation, grant replay and scheduled receipt retention with two real Gateways."""
import json
import os
import subprocess
import threading
import time
import traceback
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager

from accounts_smoke import call, postgres
from channel_routing_smoke import Cluster, supplier
from chat_chain_smoke import ROOT, post
from local_mode_smoke import wait_for
from operations_checks import scrape


@contextmanager
def hold_lock(container, query, name, statement):
    cli = ["wsl.exe", "-e", "docker"] if os.getenv("ACCOUNTS_TEST_DOCKER") == "wsl" else ["docker"]
    holder = subprocess.Popen([*cli, "exec", "-i", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                               "-U", "postgres", "llm_gateway"], stdin=subprocess.PIPE, stdout=subprocess.DEVNULL)
    try:
        holder.stdin.write(f"SET application_name='{name}'; BEGIN;\n{statement};\n".encode())
        holder.stdin.flush()
        wait_for(lambda: query(f"SELECT count(*) FROM pg_stat_activity WHERE application_name='{name}' "
                               "AND state='idle in transaction'"), lambda n: n == "1", name)
        yield
    finally:
        holder.stdin.write(b"ROLLBACK;\n\\q\n")
        holder.stdin.close()
        assert holder.wait(timeout=6) == 0


def after_both_heartbeats(cluster, cutoff, where="true"):
    wait_for(lambda: cluster.query("SELECT count(DISTINCT pod_id) FROM provider_concurrency_pod WHERE NOT deleted "
                                   f"AND extract(epoch FROM last_update_time)>{cutoff} AND ({where})"),
             lambda n: n == "2", "both real Gateways report", timeout=20)


def check_while_locked(cluster):
    query = cluster.query
    cutoff = query("SELECT extract(epoch FROM clock_timestamp())")
    after_both_heartbeats(cluster, cutoff, "pod_id LIKE 'quota-b-%' OR in_flight->>'pool-a'='1'")
    # Keep both sides of midnight for the two running JVMs, with the same live SSE on A.
    query("""INSERT INTO provider_concurrency_pod(pod_id,heartbeat_day,seen_round,in_flight,sampled_at)
        SELECT pod_id,heartbeat_day-1,seen_round-1,in_flight,sampled_at FROM provider_concurrency_pod
        WHERE heartbeat_day=(SELECT max(heartbeat_day) FROM provider_concurrency_pod)
        ON CONFLICT(pod_id,heartbeat_day) DO UPDATE SET seen_round=excluded.seen_round,in_flight=excluded.in_flight""")
    usage = call(cluster.a, "GET", "/admin/v1/api/provider-concurrency", cluster.admin)["pool-a"]["liveUsage"]
    assert (usage["pods"], usage["inFlight"]) == (2, 1), usage
    pod = query("SELECT pod_id FROM provider_concurrency_latest_pod WHERE pod_id LIKE 'quota-b-%'")
    start = time.monotonic()
    view = call(cluster.control, "POST", "/internal/provider-concurrency/refresh", cluster.token,
                {"podId": pod, "inFlight": {}, "returns": []})
    refresh_ms = round((time.monotonic() - start) * 1000, 1)
    assert refresh_ms < 1000 and view["resources"]["pool-a"]["base"] == 1, (refresh_ms, view)

    rid = str(uuid.uuid4())
    start = time.monotonic()
    call(cluster.control, "POST", "/internal/provider-concurrency/grants", cluster.token,
         {"podId": pod, "providerConcurrencyKey": "pool-a", "round": view["round"], "requestId": rid}, expect=503)
    busy_ms = round((time.monotonic() - start) * 1000, 1)
    assert busy_ms < 1000 and query(f"SELECT count(*) FROM provider_concurrency_grant WHERE request_id='{rid}'") == "0"
    cluster.send(cluster.a, "route-fast", "a-busy", expected=503)
    assert not cluster.seen("a-busy")

    # B must be able to publish a new round and lend to the other JVM while the external transaction still holds A.
    before = view["resources"]["pool-b"]["revision"]
    query("UPDATE provider_concurrency SET allocation_round=allocation_round-1,last_update_time=clock_timestamp() WHERE provider_concurrency_key='pool-b'")
    wait_for(lambda: int(query("SELECT share_revision FROM provider_concurrency WHERE provider_concurrency_key='pool-b'")),
             lambda rev: rev > before, "B reallocated under A lock")
    start = time.monotonic()
    assert cluster.send(cluster.b, "route-slow", "b-granted")["id"] == "slow"
    b_request_ms = round((time.monotonic() - start) * 1000, 1)
    assert cluster.seen("b-granted") == ["slow"]
    assert query("SELECT sum(granted) FROM provider_concurrency_grant WHERE provider_concurrency_key='pool-b'") == "6"
    return {"heartbeatPods": 2, "sseInFlightOnA": 1, "refreshMs": refresh_ms, "aBusyMs": busy_ms,
            "bGrantedSlots": 6, "bPublicRequestMs": b_request_ms}


def isolated_pools(cluster, container):
    cutoff = cluster.query("SELECT extract(epoch FROM clock_timestamp())")
    after_both_heartbeats(cluster, cutoff)
    cluster.put("provider-concurrency/pool-a", {"total": 2, "basePercent": 100, "endpoints": ["fast"]})
    cluster.put("provider-concurrency/pool-b", {"total": 501, "basePercent": 0, "endpoints": ["slow"]})
    cluster.put("provider-concurrency/pool-replay", {"total": 10, "basePercent": 0, "grantPercent": 50, "endpoints": ["reserve"]})
    cutoff = cluster.query("SELECT extract(epoch FROM clock_timestamp())")
    after_both_heartbeats(cluster, cutoff)
    cluster.send(cluster.a, "route-fast", "warm-a")
    cluster.send(cluster.b, "route-invalid", "warm-b")
    tag = "lock-proof-sse"
    gate = cluster.mock.tails[tag] = threading.Event()
    body = {"model": "route-fast", "stream": True, "messages": [{"role": "user", "content": tag}]}
    try:
        pool_lock = "SELECT total FROM provider_concurrency WHERE provider_concurrency_key='pool-a' FOR UPDATE"
        with hold_lock(container, cluster.query, "fixture_pool_a_lock", pool_lock), post(cluster.a, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + cluster.key}) as res:
            assert res.status == 200 and res.readline().startswith(b"data:")
            return check_while_locked(cluster)
    finally:
        gate.set()


def timed_out_grant(cluster, container):
    query = cluster.query
    heartbeat = "SELECT extract(epoch FROM last_update_time) FROM provider_concurrency_pod WHERE pod_id LIKE 'quota-b-%' AND heartbeat_day=(SELECT max(heartbeat_day) FROM provider_concurrency_pod)"
    old = query(heartbeat)
    # A heartbeat a few seconds old can still belong to the previous grant round.
    recent = (heartbeat + " AND last_update_time > clock_timestamp()-interval '4 seconds' AND extract(second FROM clock_timestamp())<50"
              " AND seen_round=floor(extract(epoch FROM clock_timestamp())/60)")
    wait_for(lambda: query(recent), lambda stamp: bool(stamp) and stamp != old,
             "fresh B heartbeat before the replay window", timeout=25)
    # Normally a heartbeat can also recover the committed grant. Keep that path closed while exercising the HTTP replay.
    # The grant only reads membership. Holding this heartbeat row blocks refresh, while the grant can commit.
    pod_lock = "SELECT pod_id FROM provider_concurrency_pod WHERE pod_id LIKE 'quota-b-%' FOR NO KEY UPDATE"
    with hold_lock(container, query, "fixture_replay_pod_lock", pod_lock):
        return retry_after_lost_grant(cluster, container)


def retry_after_lost_grant(cluster, container):
    query = cluster.query
    approvals = "zooway_control_provider_grants_granted_total"
    baseline = scrape(cluster, cluster.control)[approvals]
    select = """SELECT json_build_array(request_id,granted,granted_at_ms,expires_at_ms)
        FROM provider_concurrency_grant WHERE provider_concurrency_key='pool-replay' ORDER BY request_id"""
    # Allow reads and hold the first INSERT until Gateway has observed the timeout. Then let Control commit it.
    with hold_lock(container, query, "fixture_pause_grant_insert", "LOCK TABLE provider_concurrency_grant IN SHARE MODE"):
        cluster.send(cluster.b, "route-reserve", "lost-grant", expected=503)
        waiting = """SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING(pid)
            WHERE l.relation='provider_concurrency_grant'::regclass AND l.mode='RowExclusiveLock' AND NOT l.granted
              AND lower(ltrim(a.query)) LIKE 'insert into provider_concurrency_grant(%'"""
        wait_for(lambda: query(waiting), lambda count: count == "1", "Control still holds the timed-out grant request")
        assert not cluster.seen("lost-grant"), "the timed-out request reached the supplier"
        assert query(select) == "", "the held grant was already visible"
    receipt = wait_for(lambda: query(select), bool, "committed grant after HTTP timeout")
    assert cluster.send(cluster.b, "route-reserve", "retry-grant")["id"] == "reserve"
    assert cluster.seen("retry-grant") == ["reserve"]
    assert query(select) == receipt, "retry changed the original grant receipt"
    observed = scrape(cluster, cluster.control)[approvals] - baseline
    assert observed == 2, f"expected the original grant and its replay to both reach Control, observed {observed}"
    rid, amount, start, end = json.loads(receipt)
    assert amount == 5 and end - start == 305_000
    return {"requestId": rid, "approvalReplies": int(observed), "grantRows": 1, "granted": amount, "ttlMs": end - start}


def scheduled_retention(cluster, stack, database):
    query = cluster.query
    pod = query("SELECT pod_id FROM provider_concurrency_latest_pod WHERE pod_id LIKE 'quota-b-%'")
    old, exhausted, recent = (str(uuid.uuid4()) for _ in range(3))
    day, first = query("""SELECT to_char(d,'YYYYMMDD'),extract(epoch FROM d AT TIME ZONE 'UTC')::bigint/60
        FROM (SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date-4 AS d) old""").split("|")
    first = int(first)
    old_start = (first + 10) * 60_000
    old_expiry = old_start + 305_000
    old_round = old_start // 60_000
    recent_start = int(query("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint")) - 30_000
    query(f"""CREATE TABLE provider_grant_d_{day} PARTITION OF provider_concurrency_grant FOR VALUES FROM ({first}) TO ({first + 1440});
        CREATE TABLE provider_node_d_{day} PARTITION OF provider_concurrency_pod FOR VALUES
            FROM (to_date('{day}','YYYYMMDD')) TO (to_date('{day}','YYYYMMDD')+1);
        INSERT INTO provider_concurrency_pod(pod_id,heartbeat_day,seen_round,last_update_time) VALUES
        ('retired',to_date('{day}','YYYYMMDD'),0,now()-interval '4 days'),
        ('referenced',to_date('{day}','YYYYMMDD'),0,now()-interval '4 days');
        INSERT INTO provider_concurrency_grant
        (request_id,provider_concurrency_key,pod_id,allocation_round,granted,remaining,granted_at_ms,expires_at_ms) VALUES
        ('{old}','pool-b','{pod}',{old_round},5,5,{old_start},{old_expiry}),
        ('{exhausted}','pool-b','retired',{old_round},0,0,{old_start},{old_expiry}),
        ('{recent}','pool-b','referenced',{recent_start // 60_000},1,1,{recent_start},{recent_start + 305_000})""")
    # A second Control joins the running cluster. Its normal scheduler starts immediately on the shared DB.
    replica = cluster.launch(stack, "control", "control-retention", {**database,
        "CONTROL_ACCOUNTS_ADMIN_TOKEN": cluster.admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": cluster.token,
        "CONTROL_CATALOG_SERVICE_TOKEN": cluster.token, "ZOOWAY_LOG_REPORT_TOKEN": cluster.token})
    aged = f"SELECT count(*) FROM provider_concurrency_grant WHERE request_id IN ('{old}','{exhausted}')"
    wait_for(lambda: query(aged), lambda n: n == "0", "old grant partition reclaimed")
    # Startup only prepares heartbeat days. Simulate the completed night drop here; the PG
    # integration test drives the actual scheduled maintainer with a clock across midnight.
    assert query("SELECT count(*) FROM provider_concurrency_pod WHERE pod_id='retired'") == "1"
    query(f"DROP TABLE provider_node_d_{day}")
    assert query(f"SELECT count(*) FROM provider_concurrency_grant WHERE request_id='{recent}' AND pod_id='referenced'") == "1"
    assert query("SELECT count(*) FROM provider_concurrency_latest_pod") == "2"
    repeat = {"podId":"referenced","providerConcurrencyKey":"pool-b","round":recent_start//60000,"requestId":recent}
    for _ in range(2):
        assert call(replica,"POST","/internal/provider-concurrency/grants",cluster.token,repeat)["status"] == "granted"
    assert query(f"SELECT count(*)||'|'||sum(remaining) FROM provider_concurrency_grant WHERE request_id='{recent}'") == "1|1"
    replay = call(replica, "POST", "/internal/provider-concurrency/grants", cluster.token,
                  {"podId": pod, "providerConcurrencyKey": "pool-b", "round": old_round, "requestId": old})
    assert replay["status"] == "stale" and query(aged) == "0", replay
    return {"grantRowsRemoved": 2, "recentReceiptKept": True, "offlinePodRemoved": True, "activePodsKept": 2,
            "lateReplay": replay["status"], "v1Checksum": int(query("SELECT checksum FROM flyway_schema_history WHERE version='1'"))}


def shared_endpoint_binding(cluster):
    path = "/admin/v1/api/provider-concurrency"
    pool = path + "/pool-final"
    endpoints = {"endpoints": ["debt", "denied"]}
    call(cluster.b, "PUT", pool, cluster.admin, {"grantPercent": 25}, expect=400)
    call(cluster.a, "PUT", pool, cluster.admin, endpoints, expect=204)
    published = call(cluster.b, "GET", path, cluster.admin)["pool-final"]
    assert (published["total"], published["basePercent"], published["grantPercent"]) == (100, 80, 1)
    assert published["endpoints"] == endpoints["endpoints"]
    call(cluster.a, "PUT", pool, cluster.admin, {"grantPercent": 25}, expect=204)
    call(cluster.b, "PUT", pool, cluster.admin, {"total": 77, "basePercent": 40, "endpoints": None}, expect=204)
    call(cluster.a, "PUT", pool, cluster.admin, {**endpoints, "total": None, "grantPercent": None}, expect=204)
    current = call(cluster.b, "GET", path, cluster.admin)["pool-final"]
    assert (current["total"], current["basePercent"], current["grantPercent"], current["endpoints"]) == (77, 40, 25, endpoints["endpoints"])
    for invalid in ({"batchSize": 5}, {"grantPercent": 0}, {"grantPercent": 101}):
        call(cluster.b, "PUT", pool, cluster.admin, {**endpoints, **invalid}, expect=400)
    call(cluster.a, "PUT", path + "/conflict", cluster.admin, {"endpoints": ["sick", "debt"]}, expect=409)
    assert "conflict" not in call(cluster.b, "GET", path, cluster.admin)

    # A new pool starts with one immediately available mobile slot. Both endpoints must spend this same slot.
    call(cluster.b, "DELETE", pool, cluster.admin, expect=204)
    pool_key = "shared-final"
    cluster.put("provider-concurrency/" + pool_key, {**endpoints, "total": 1, "basePercent": 0})
    cutoff = cluster.query("SELECT extract(epoch FROM clock_timestamp())")
    after_both_heartbeats(cluster, cutoff)
    gate = cluster.mock.gates["holding-last-slot"] = threading.Event()
    with ThreadPoolExecutor(max_workers=1) as worker:
        first = worker.submit(cluster.send, cluster.a, "route-debt", "holding-last-slot")
        try:
            assert cluster.wait_calls("holding-last-slot") == ["debt"]
            cluster.send(cluster.b, "route-denied", "same-pool-full", expected=503)
            assert not cluster.seen("same-pool-full")
            assert cluster.query("SELECT sum(remaining) FROM provider_concurrency_grant WHERE "
                                 f"provider_concurrency_key='{pool_key}'") == "1"
        finally:
            gate.set()
        assert first.result(timeout=5)["id"] == "debt"
    return {"defaults": {"total": 100, "basePercent": 80, "grantPercent": 1}, "competingBinding": 409,
            "partialEdit": {"total": 77, "basePercent": 40, "grantPercent": 25}, "oldFixedSize": 400,
            "endpoints": published["endpoints"], "outboundRequestsForFinalSlot": 1}


def main():
    root = ROOT / "logs" / "provider-concurrency" / (time.strftime("%Y%m%d-%H%M%S") + "-dual-" + uuid.uuid4().hex[:5])
    root.mkdir(parents=True)
    print("Artifacts:", root, flush=True)
    try:
        with postgres(retain_on_failure=root) as (db, container, docker), supplier(root) as mock, ExitStack() as stack:
            def query(sql):
                return docker("exec", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)
            cluster = Cluster(root, stack, db, query, mock, remote_gateway={"GATEWAY_PROVIDER_CONCURRENCY_POD_NAME": "quota-b",
                              "GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL": "8s", "GATEWAY_PROVIDER_CONCURRENCY_BUSY_BACKOFF": "150ms"})
            result = {"isolation": isolated_pools(cluster, container), "replay": timed_out_grant(cluster, container),
                      "scheduledRetention": scheduled_retention(cluster, stack, db), "shared": shared_endpoint_binding(cluster)}
            (root / "result.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
            print(json.dumps(result), flush=True)
    except BaseException:
        (root / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
        raise


if __name__ == "__main__":
    main()
