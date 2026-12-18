"""Measure mock JSON/SSE settlement on PostgreSQL by the request ID returned to each client."""
import json
import math
import random
import secrets
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from decimal import Decimal
from pathlib import Path

from accounts_smoke import WalletRecord, call, postgres, wait_for_model_key, wait_for_wallet_records
from chat_chain_smoke import HOST, fake_deepseek, post, service, service_directory
from control_modes_smoke import unused_port

MODEL = "deepseek-flash"
# Input freeze matches ChatInputTokens.kt: min(contextWindow, bodyBytes + 128) × 2 + 16 × 4 per million.
# Actual sale: (80 × 1 + 20 × 2 + 12 × 4) per million.
SALE = Decimal("0.000168")


def chat_body(stream):
    return {"model": MODEL, "stream": stream, "max_tokens": 16, "messages": [{"role": "user", "content": "ping"}]}


def settled_record(body):
    raw = body if isinstance(body, bytes) else json.dumps(body).encode()
    estimated_input = min(4096, len(raw) + 128)
    frozen = (Decimal(estimated_input) * 2 + Decimal(16) * 4) / Decimal("1000000")
    return WalletRecord(16, frozen, "settled", "priced", SALE, 1, -SALE)


def configure(control, upstream, admin):
    def api(method, path, body, status=204):
        return call(control, method, path, admin, body, expect=status)
    origin = f"http://{HOST}:{upstream.server_port}"
    api("PUT", "/admin/catalog/providers/deepseek-official", {"name": "Mock", "baseUrl": origin, "apiKeyEnv": "DEEPSEEK_API_KEY"})
    api("PUT", "/admin/catalog/models/" + MODEL, {"vendorId": "deepseek", "displayName": MODEL, "category": "chat",
                                                "contextWindow": 4096, "maxOutputTokens": 128})
    api("PUT", "/admin/catalog/publications/" + MODEL, {"modelId": MODEL, "endpoints": [{"endpointId": "ds-flash"}]})
    api("POST", "/admin/pricing/cards?id=latency", {"currency": "CNY", "rates": {"cacheHit": "1", "cacheMiss": "2", "output": "4"}}, 201)
    api("POST", "/admin/pricing/endpoints?id=ds-flash&purpose=PURCHASE", {"mode": "CARD", "cardId": "latency"}, 201)
    api("POST", "/admin/pricing/models?id=" + MODEL, {"rules": [{"id": "list", "mode": "FIXED_LIST", "cardId": "latency"}]}, 201)
    login = {"login": "latency", "password": secrets.token_urlsafe(24)}
    user = api("POST", "/admin/accounts/users", login, 201)["id"]
    team = api("POST", "/admin/accounts/teams", {"name": "latency", "billingMode": "PREPAID"}, 201)["id"]
    api("PUT", f"/admin/accounts/teams/{team}/members/{user}", None)
    api("PUT", f"/admin/accounts/teams/{team}/models", {"models": [MODEL]})
    api("PUT", f"/admin/billing/wallets/{team}/entries/{uuid.uuid4()}", {"amount": "1000", "currency": "CNY", "reason": "test"})
    session = call(control, "POST", "/portal/v1/api/account/login", body=login)["sessionToken"]
    key = call(control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "latency"}, expect=201)["apiKey"]
    return team, key


def chat(gateway, key, stream):
    body = chat_body(stream)
    with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
        payload = response.read()
        eof = time.time()
        assert response.status == 200, response.status
        if stream:
            assert b"data: [DONE]" in payload and b'"usage"' in payload
        else:
            assert json.loads(payload)["usage"]["total_tokens"] == 112
        return response.getheader("X-Request-Id"), eof, stream


def local_completion_times(files, stop):
    events = {}
    while True:
        last_read = stop.is_set()
        for file in files:
            while True:
                pos = file.tell()
                line = file.readline()
                if not line.endswith(b"\n"):
                    file.seek(pos)
                    break
                row = json.loads(line)
                if row["event"] in ("request_outcome", "attempt_finished"):
                    events.setdefault(row["requestId"], {})[row["event"]] = time.time()
        if last_read:
            return {rid: max(seen.values()) for rid, seen in events.items() if len(seen) == 2}
        stop.wait(.005)


def milliseconds(seconds):
    values = sorted(x * 1000 for x in seconds)
    return {name: round(values[math.ceil(len(values) * q) - 1], 1) for name, q in [("p50", .5), ("p95", .95), ("max", 1)]}


def run_case(name, gateway, team, key, paths, query):
    wait_for_model_key(gateway, key)
    warm = [(chat(gateway, key, i % 2 == 0)[0], i % 2 == 0) for i in range(6)]
    assert len({rid for rid, _ in warm}) == 6
    wait_for_wallet_records(query, team, {rid: settled_record(chat_body(stream)) for rid, stream in warm})
    modes = [False, True] * 100
    rng = random.Random(20261201)
    rng.shuffle(modes)
    with ExitStack() as stack:
        files = [stack.enter_context(path.open("rb")) for folder in paths for path in folder.glob("billing*.jsonl")]
        for file in files:
            file.seek(0, 2)
        observer = stack.enter_context(ThreadPoolExecutor(max_workers=1))
        stop = threading.Event()
        finished = observer.submit(local_completion_times, files, stop)
        stack.callback(stop.set)
        with ThreadPoolExecutor(max_workers=4) as clients:
            due = time.monotonic()
            futures = []
            for stream in modes:
                time.sleep(max(0, due - time.monotonic()))
                futures.append(clients.submit(chat, gateway, key, stream))
                due += rng.uniform(.090, .210)
            receipts = [f.result() for f in futures]
        expected = {rid: settled_record(chat_body(stream)) for rid, _, stream in receipts}
        assert len(expected) == len(modes) and {rid for rid, _ in warm}.isdisjoint(expected)
        wait_for_wallet_records(query, team, expected)
        stop.set()
        local = finished.result(timeout=5)
    assert local.keys() == expected.keys(), expected.keys() ^ local.keys()
    ids = ",".join("'" + str(uuid.UUID(rid)) + "'" for rid in expected)
    rows = query(f"""SELECT e.request_id,extract(epoch FROM pg_xact_commit_timestamp(e.xmin)),a.purchase_status,
        (SELECT extract(epoch FROM min(b.accepted_at)) FROM report_batch b JOIN report_source s ON s.id=b.source_id
         WHERE b.xmin=e.xmin AND s.stream='billing')
        FROM billing_wallet_entry e JOIN billing_request r USING(request_id)
        JOIN billing_attempt a ON a.request_id=r.request_id AND a.attempt_id=r.delivered_attempt_id
        WHERE e.team_id='{uuid.UUID(team)}' AND e.request_id IN ({ids}) AND e.kind='sale' AND NOT e.deleted""")
    commits, tx = {}, []
    for line in rows.splitlines():
        rid, at, purchase, accepted = line.split("|")
        assert purchase == "priced" and rid not in commits, (rid, purchase)
        commits[rid] = float(at)
        tx.append(commits[rid] - float(accepted))
    assert commits.keys() == expected.keys(), expected.keys() ^ commits.keys()
    summary = {"case": name, "settled": len(expected), "warmupSettled": len(warm), "billingTxMs": milliseconds(tx)}
    for stream in (False, True):
        times = [(rid, eof) for rid, eof, mode in receipts if mode == stream]
        summary["SSE" if stream else "JSON"] = {
            "eofToCommitMs": milliseconds(max(0, commits[rid] - eof) for rid, eof in times),
            "eofToLocalMs": milliseconds(max(0, local[rid] - eof) for rid, eof in times),
            "localToCommitMs": milliseconds(commits[rid] - local[rid] for rid, _ in times)}
    print(json.dumps(summary), flush=True)


def main():
    with postgres(measure_commits=True) as (db, container, docker), fake_deepseek() as upstream, service_directory() as tmp:
        def query(sql):
            return docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)
        assert query("SELECT current_setting('fsync'),current_setting('synchronous_commit'),current_setting('track_commit_timestamp')") == "on|on|on"
        admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        settings = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": token,
                    "CONTROL_CATALOG_SERVICE_TOKEN": token, "DEEPSEEK_API_KEY": secrets.token_urlsafe(32),
                    "DEEPSEEK_BASE_URL": f"http://{HOST}:{upstream.server_port}", "CONTROL_CATALOG_REFRESH_INTERVAL": "1s",
                    "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "1s"}
        upstream.stream.allow_usage.set()
        def launch(stack, module, instance, **options):
            folder = Path(tmp) / instance
            folder.mkdir()
            env = {**settings, **options, "ZOOWAY_INSTANCE_ID": instance, "ZOOWAY_LOG_DIR": str(folder / "logs")}
            port = stack.enter_context(service(module, env, folder, real_catalog=True))
            return port, folder / "logs" / module / instance
        with ExitStack() as stack:
            control = unused_port()
            gateway, log = launch(stack, "gateway", "embedded", GATEWAY_CONTROL_EMBEDDED_PORT=str(control))
            team, key = configure(control, upstream, admin)
            run_case("embedded-default", gateway, team, key, [log], query)
        with ExitStack() as stack:
            control, _ = launch(stack, "control", "separate-control")
            origin = f"http://{HOST}:{control}"
            for name, timing in [("remote-default", {}), ("remote-100ms", {"ZOOWAY_LOG_REPORT_INTERVAL": "100ms"})]:
                with ExitStack() as services:
                    protocol, plog = launch(services, "protocol", name + "-protocol", CONTROL_BASE_URL=origin, **timing)
                    gateway, glog = launch(services, "gateway", name + "-gateway", CONTROL_BASE_URL=origin,
                        GATEWAY_CONTROL_MODE="remote", GATEWAY_CONTROL_BASE_URL=origin, GATEWAY_PROTOCOL_MODE="remote",
                        GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}", **timing)
                    run_case(name, gateway, team, key, [glog, plog], query)
        assert upstream.calls.qsize() == 3 * 206


if __name__ == "__main__":
    main()
