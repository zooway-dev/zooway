"""Gateway routing and Control identities against PostgreSQL and loopback model servers."""
import hashlib
import http.client
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
import traceback
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urlencode, urlsplit
from contextlib import ExitStack, closing, contextmanager
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from email.utils import parsedate_to_datetime
from http.server import ThreadingHTTPServer
from pathlib import Path
from typing import NamedTuple

from chat_chain_smoke import (HOST, fake_deepseek, gateway_pair, jsonl_rows, native_reply, post, read_sse_frame,
                              service, service_directory, sse_frame, start_node)
from http_report_smoke import report_proxy
from local_mode_smoke import wait_for
from page_api import bootstrap_session, page_path, page_reply
from runtime_catalog_fixture import CatalogHandler, control_connection


def history_bounds():
    now = datetime.now(timezone.utc)
    return {"from": (now - timedelta(days=1)).isoformat(), "to": (now + timedelta(days=1)).isoformat()}


def history_url(path):
    separator = "&" if "?" in path else "?"
    return path + separator + urlencode(history_bounds())


class WalletRecord(NamedTuple):
    output_cap: int
    frozen_amount: Decimal
    hold_state: str
    sale_status: str
    sale_amount: Decimal
    debit_count: int
    wallet_delta: Decimal


def wait_for_wallet_records(query, team, expected):
    # A single transaction can post more debits than fit on a list page. Read every client ID in one snapshot.
    ids = ",".join("'" + str(uuid.UUID(rid)) + "'" for rid in expected)
    sql = f"""SELECT json_build_array(h.request_id,h.hold_max_output_tokens,h.hold_amount,h.hold_state,h.sale_status,
                     h.sale_amount,count(e.reference),coalesce(sum(e.amount),0))
        FROM billing_request h
        LEFT JOIN billing_wallet_entry e ON e.team_id=h.hold_team_id AND e.request_id=h.request_id
            AND e.kind='sale' AND NOT e.deleted
        WHERE h.hold_team_id='{uuid.UUID(team)}' AND h.request_id IN ({ids}) AND NOT h.deleted AND NOT h.hold_deleted
        GROUP BY h.request_id,h.ledger_week"""
    deadline = time.monotonic() + 30
    while True:
        records = {}
        for line in query(sql).splitlines():
            rid, *fields = json.loads(line, parse_float=Decimal)
            records[rid] = WalletRecord(*fields)
        if records == expected:
            return records
        if time.monotonic() >= deadline:
            raise AssertionError({rid: {"expected": row, "observed": records.get(rid)} for rid, row in expected.items()
                                  if records.get(rid) != row})
        time.sleep(.1)


def retain_postgres(root, cli, container, port, password):
    (root / "postgres-container.txt").write_text(container + "\n", encoding="utf-8")
    with (root / "postgres.log").open("wb") as output:
        try:
            subprocess.run([*cli, "logs", container], stdout=output, stderr=subprocess.STDOUT, timeout=20)
        except (OSError, subprocess.TimeoutExpired) as error:
            output.write((str(error) + "\n").encode())
    # Keep the live database even if Docker exec stalls. A local pg_dump can use its published TCP port.
    commands = [[*cli, "exec", container, "pg_dump", "-Fc", "-U", "postgres", "llm_gateway"]]
    native = shutil.which("pg_dump")
    if native and port:
        commands.append([native, "-Fc", "-h", HOST, "-p", str(port), "-U", "postgres", "-w", "llm_gateway"])
    partial = root / "database.dump.partial"
    for command in commands:
        with partial.open("wb") as output, (root / "pg_dump.log").open("ab") as errors:
            try:
                subprocess.run(command, stdout=output, stderr=errors, timeout=90, check=True,
                               env=dict(os.environ, PGPASSWORD=password, PGCONNECT_TIMEOUT="8"))
            except (OSError, subprocess.SubprocessError) as error:
                errors.write((str(error) + "\n").encode())
                continue
        with partial.open("rb") as archive:
            if archive.read(5) != b"PGDMP":
                continue
        partial.replace(root / "database.dump")
        break
    print(f"Retained running PostgreSQL {container} and service logs in {root}", flush=True)


@contextmanager
def postgres(*, measure_commits=False, measure_sql=False, retain_on_failure=None, data_dir=None, disposable=False):
    cli = ["wsl.exe", "-e", "docker"] if os.environ.get("ACCOUNTS_TEST_DOCKER") == "wsl" else ["docker"]
    password = secrets.token_urlsafe(36)
    env = dict(os.environ, POSTGRES_PASSWORD=password)
    env["WSLENV"] = ":".join(filter(None, (env.get("WSLENV"), "POSTGRES_PASSWORD")))
    def docker(*args, input=None, stderr=None):
        return subprocess.check_output([*cli, *args], env=env, input=input, stderr=stderr, encoding="utf-8", timeout=60).strip()
    def preserve():
        # A per-file PG template points to the *current* case's evidence directory.
        target = retain_on_failure() if callable(retain_on_failure) else retain_on_failure
        retain_postgres(Path(target), cli, container, port, password)
    # A failed disposable smoke keeps the live container and a host-side pg_dump.
    # Retained fixtures also include physical WAL replicas, so opt those callers in explicitly.
    transient = not measure_commits and data_dir is None and (disposable or not retain_on_failure)
    storage = ["--tmpfs", "/var/lib/postgresql/data"] if transient else []
    if data_dir is not None:
        data_dir.mkdir(mode=0o700)
        storage = ["--mount", f"type=bind,source={data_dir.resolve()},target=/var/lib/postgresql/data"]
    lifetime = [] if retain_on_failure else ["--rm"]
    settings = ["-c", "track_commit_timestamp=on"] if measure_commits else []
    if transient:
        settings += ["-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off"]
    if measure_sql:
        settings += ["-c", "shared_preload_libraries=pg_stat_statements", "-c", "log_lock_waits=on", "-c", "deadlock_timeout=5ms"]
    container = docker("run", *lifetime, "-d", *storage, "-p", "127.0.0.1::5432",
                       "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=llm_gateway", "postgres:15-alpine", *settings)
    port = None
    try:
        port = int(docker("port", container, "5432/tcp").splitlines()[0].rsplit(":", 1)[1])
        for _ in range(60):
            if subprocess.run([*cli, "exec", container, "pg_isready", "-h", "127.0.0.1"], capture_output=True).returncode == 0:
                break
            time.sleep(0.25)
        else:
            raise RuntimeError("Disposable PostgreSQL did not become ready")
        yield {"CONTROL_ACCOUNTS_JDBC_URL": f"jdbc:postgresql://{HOST}:{port}/llm_gateway",
               "CONTROL_ACCOUNTS_DB_USER": "postgres", "CONTROL_ACCOUNTS_DB_PASSWORD": password}, container, docker
    except BaseException:
        if retain_on_failure:
            preserve()
        else:
            docker("stop", "--time", "5", container)
        raise
    else:
        if retain_on_failure and os.environ.get("ZOOWAY_TEST_KEEP_PG") == "1":
            preserve()
        elif transient:
            docker("rm", "-f", "-v", container)
        else:
            docker("stop", "--time", "5", container)
            if retain_on_failure:
                docker("rm", "-v", container)


_operator_sessions = {}


def fixture_operator(port, bootstrap):
    _operator_sessions[bootstrap] = bootstrap_session(HOST, port, bootstrap)


def fixture_session(token):
    return _operator_sessions.get(token,token)


def provision_operator(port, admin, login, permissions, user_id=None):
    initial, permanent = secrets.token_urlsafe(24), secrets.token_urlsafe(24)
    create = {"login": login, "password": initial, "permissions": permissions}
    if user_id is None:
        create["portalPassword"] = secrets.token_urlsafe(24)
    else:
        create["userId"] = user_id
    call(port, "POST", "/admin/v1/api/accounts/operators", admin, create, expect=201)
    raw_call(port, "POST", "/admin/v1/api/auth/change-password",
             body={"login": login, "currentPassword": initial, "newPassword": permanent}, expect=204)
    return raw_call(port, "POST", "/admin/v1/api/auth/login", body={"login": login, "password": permanent})


def prepare_fixture_diagnostics(port, admin, *, denied=()):
    operators = call(port, "GET", "/admin/v1/api/accounts/operators", admin)
    team = next(row["diagnosticTeamId"] for row in operators if row["login"] == "fixture-operator")
    call(port, "PUT", f"/admin/billing/wallets/{team}", admin, {"billingMode": "POSTPAID"}, expect=204)
    if denied:
        call(port, "PUT", f"/admin/accounts/teams/{team}/models", admin,
             {"deniedModels": list(denied), "expectedDeniedModels": []}, expect=204)


def confirmed_probe(gateway, admin, endpoint, protocol, *, expect=200):
    path = f"/admin/v1/api/diagnostics/endpoints/{endpoint}"
    plan = call(gateway, "POST", path + "/estimate", admin, {"protocol": protocol})
    quote = plan["estimate"]
    assert quote["endpointId"] == endpoint and quote["protocol"] == protocol and quote["calls"] > 0, quote
    assert not quote.get("blocked"), quote
    return call(gateway, "POST", path + "/probe", admin,
                {"protocol": protocol, "publicModel": quote["publicModel"], "confirmation": quote}, expect=expect)


def call(port, method, path, token=None, body=None, *, headers=None, expect=200):
    if path.startswith("/admin/"):
        token = fixture_session(token)
    return raw_call(port,method,path,token,body,headers=headers,expect=expect)


def raw_call(port, method, path, token=None, body=None, *, headers=None, expect=200):
    fields = {"Content-Type": "application/json", **(headers or {})}
    if token is not None:
        fields["Authorization"] = "Bearer " + token
    with closing(http.client.HTTPConnection(HOST, port, timeout=12)) as conn:
        conn.request(method, path, None if body is None else json.dumps(body).encode(), fields)
        with conn.getresponse() as response:
            raw = response.read()
            if response.getheader("X-Gateway-Attempt-Result") is not None:
                raise AssertionError("internal attempt header exposed")
            if page_path(path) and method != "HEAD" and response.status != 304:
                result = page_reply(response, raw)
                code = 200 if expect in (201, 202, 204) else expect
                assert result["code"] == code, (method, path, code, result["code"], result["message"])
                return result["data"] if code == 200 else result
            if response.status != expect:
                detail = raw[:400].decode("utf-8", "replace") if path == "/gateway/v1/chat/completions" and response.status >= 400 else ""
                raise AssertionError(f"{method} {path} expected {expect}, got {response.status} {detail}".rstrip())
            if not raw:
                return None
            if response.headers.get_content_type() == "text/event-stream":
                return raw
            return json.loads(raw)


def wait_for_key_rate(query, key_id, unit, per_window):
    """Wait for both Gateway boots to be in a fresh ten-second allocation before testing a live limit."""
    assert unit in ("rpm", "tpm")
    sql = f"""SELECT coalesce(quotas->'grants'->'key/{key_id}'->>'{unit}', 'unset')
        FROM customer_rate_epoch WHERE bucket=floor(extract(epoch FROM clock_timestamp())/10)::bigint
        AND cardinality(owners)=2 AND mod(extract(epoch FROM clock_timestamp()),10)<2"""
    # A reduced limit can take six ten-second buckets to replace previously issued shares.
    # Poll several times inside the original two-second window without spawning psql every 50ms.
    wait_for(lambda: query(sql), lambda value: value == str(per_window),
             "new two-Gateway Key rate allocation", timeout=75, interval=.35)


def wait_for_catalog_revision(control, token, *logs, timeout=12):
    # CatalogRefresh emits this marker after all local consumers install the snapshot.
    revision = call(control, "GET", "/internal/catalog/snapshot", token)["revision"]

    def installed(log):
        tail = log.read_text(encoding="utf-8", errors="replace").rpartition("Loaded Control catalog revision=")
        number = tail[2].partition(" ")[0]
        return int(number) if tail[1] and number.isdecimal() else -1

    wait_for(lambda: [installed(log) for log in logs], lambda values: min(values) >= revision,
             f"installed catalog revision {revision} in {logs}", timeout=timeout)


def wait_for_model_key(gateway, key, expected_models=()):
    expected = set(expected_models)

    def visible_models():
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=3)) as conn:
            conn.request("GET", "/gateway/v1/models", headers={"Authorization": "Bearer " + key})
            with conn.getresponse() as response:
                raw = response.read()
                if response.status == 200:
                    return {model["id"] for model in json.loads(raw)["data"]}
                if response.status in (401, 503):
                    return None
                raise AssertionError(f"Model discovery returned {response.status}")

    wait_for(visible_models, lambda models: models is not None and expected <= models,
             f"Gateway to publish the model key and its requested models {sorted(expected)}", timeout=32)


def issue_model_key(port, admin, models, *, wait_for_gateway=True):
    name, password = secrets.token_hex(8), secrets.token_urlsafe(24)
    user = call(port, "POST", "/admin/accounts/users", admin, {"login": name, "password": password}, expect=201)["id"]
    team = call(port, "POST", "/admin/accounts/teams", admin, {"name": name, "billingMode": "POSTPAID"}, expect=201)["id"]
    call(port, "PUT", f"/admin/accounts/teams/{team}/members/{user}", admin, expect=204)
    call(port, "PUT", f"/admin/accounts/teams/{team}/models", admin, {"models": models}, expect=204)
    session = call(port, "POST", "/portal/v1/api/account/login", body={"login": name, "password": password})["sessionToken"]
    key = call(port, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "fixture"}, expect=201)["apiKey"]
    if wait_for_gateway:
        wait_for_model_key(port, key)
    return key


def start_class_cluster(cls, root, setup):
    root.mkdir(parents=True)
    print(f"{cls.__name__} artifacts: {root}", flush=True)
    stack = ExitStack()
    cls.retain_scene = True

    def close_cluster():
        if cls.retain_scene:
            error = AssertionError(f"{cls.__name__} regression failed")
            stack.__exit__(type(error), error, None)
        else:
            stack.close()

    cls.addClassCleanup(close_cluster)
    try:
        setup(stack)
    except BaseException:
        # unittest never calls TestCase.run when setUpClass fails.
        (root / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
        raise
    cls.retain_scene = False


def record_failure(root, test, result):
    with (root / "failure.txt").open("a", encoding="utf-8") as output:
        for case, trace in result.errors + result.failures:
            if case is test or getattr(case, "test_case", None) is test:
                print(case, trace, file=output)


class AccountsFixture(unittest.TestCase):
    account_settings = {"refresh-interval": "100ms", "snapshot-ttl": "3s", "web-session-ttl": "3s",
                        "affinity-cache-ttl": "200ms"}

    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(__file__).resolve().parents[1] / "logs" / "accounts-regression" / uuid.uuid4().hex[:12]
        start_class_cluster(cls, cls.tmp, cls.start_services)

    @classmethod
    def start_services(cls, resources):
        cls.upstreams = {name: resources.enter_context(fake_deepseek()) for name in "ABC"}
        native = os.environ.get("ZOOWAY_TEST_PG15_BIN")
        if native:
            from postgres_bench_storage import native_database
            db_root = Path(tempfile.mkdtemp(prefix="llmgw-accounts-pg-"))
            (cls.tmp / "postgres-directory.txt").write_text(str(db_root) + "\n", encoding="utf-8")
            db, query, _ = resources.enter_context(native_database(db_root, Path(native)))
        else:
            db, instance, docker = resources.enter_context(postgres(retain_on_failure=cls.tmp, disposable=True))
            def query(statement):
                return docker("exec", instance, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", statement)
        cls.query_db = staticmethod(query)
        cls.admin, cls.service_token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        report_token = secrets.token_urlsafe(32)
        cls.control_env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": cls.admin, "CONTROL_INFERENCE_KEYWORD_SEARCH":"true",
                           "ZOOWAY_LOG_REPORT_TOKEN": report_token, "CONTROL_BILLING_HOLD_ALERT_AFTER": "1s",
                           "CONTROL_BILLING_REPORT_STALL_AFTER": "1s", "CONTROL_BILLING_ALERT_INTERVAL": "1s",
                           "CONTROL_ROUTING_RATE_COOLDOWN": "5m",
                           # The timeout diagnostic holds the row for 6s so the 2s Gateway deadline must fire first.
                           "CONTROL_WALLET_RESERVE_LOCK_TIMEOUT": "10s",
                           "CONTROL_ACCOUNTS_SERVICE_TOKEN": cls.service_token}
        cls.control = start_node(resources, cls.tmp, "control", "control", cls.control_env)
        cls.report_proxy = resources.enter_context(report_proxy(cls.control))
        cls.report_proxy.online.set()
        reporter = {"ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{cls.report_proxy.server_port}",
                    "ZOOWAY_LOG_REPORT_TOKEN": report_token, "ZOOWAY_LOG_REPORT_INTERVAL": "100ms"}
        providers = [{"id": name, "base-url": f"http://{HOST}:{s.server_port}",
                      "protocols": [{"id": "openai-chat", "usage-format": "deepseek"}, {"id": "openai-responses"},
                                    {"id": "anthropic-messages", "base-url": f"http://{HOST}:{s.server_port}/anthropic"}],
                      "upstream-header-generators": {"Date": "http-date", "X-Time": "unix-millis"},
                      "endpoints": [{"id": name, "model": "native", "api-key-env": "MOCK_MODEL_KEY"}]}
                     for name, s in cls.upstreams.items()]
        providers[1]["upstream-headers"] = {"X-Override": "provider"}
        providers[1]["endpoints"][0].update({"upstream-headers": {"date": "endpoint-fixed"},
                                            "upstream-header-generators": {"x-override": "unix-seconds"}})
        def publish(path, body):
            call(cls.control, "PUT", "/admin/catalog/" + path, cls.admin, body, expect=204)
        publish("vendors/fixture", {"name": "Loopback vendor"})
        publish("models/native", {"vendorId": "fixture", "displayName": "Loopback model", "category": "chat"})
        for p in providers:
            publish("providers/" + p["id"], {"name": p["id"], "baseUrl": p["base-url"], "apiKeyEnv": "MOCK_MODEL_KEY"})
            publish("endpoints/" + p["id"], {"modelId": "native", "providerId": p["id"], "protocols": [a["id"] for a in p["protocols"]]})
        for name in ("chat", "second", "hidden"):
            publish("publications/" + name, {"modelId": "native", "endpoints": [{"endpointId": p["id"]} for p in providers]})
        protocol = {"protocol": {"providers": providers}}
        gateway = {"gateway": {"accounts": cls.account_settings}}
        catalog = control_connection(cls.control, cls.service_token)
        cls.metrics_token = secrets.token_urlsafe(32)
        cls.gateway_env = {**catalog, "ZOOWAY_LOG_REPORT_TOKEN": report_token,
                           "GATEWAY_ROUTING_REFRESH_INTERVAL": "150ms", "ZOOWAY_METRICS_TOKEN": cls.metrics_token}
        # These account/ownership cases inspect the exact provider frames, including the detached tail.
        upstream_env = {"MOCK_MODEL_KEY": secrets.token_urlsafe(32), "CONTROL_INFERENCE_CAPTURE": "raw-frames"}
        cls.embedded, cls.remote, cls.protocol = resources.enter_context(gateway_pair(
            cls.tmp,
            {**upstream_env, **catalog, **reporter, "ZOOWAY_INSTANCE_ID": "billing-protocol",
             "SPRING_APPLICATION_JSON": json.dumps(protocol)},
            {**cls.gateway_env, **upstream_env, "SPRING_APPLICATION_JSON": json.dumps({**gateway, **protocol})},
            {**cls.gateway_env, **reporter, "ZOOWAY_INSTANCE_ID": "billing-gateway",
             "SPRING_APPLICATION_JSON": json.dumps(gateway)}))

    def run(self, result=None):
        result = result or self.defaultTestResult()
        before = len(result.errors) + len(result.failures)
        super().run(result)
        if len(result.errors) + len(result.failures) > before:
            type(self).retain_scene = True
            record_failure(self.tmp, self, result)
            result.stop()  # The next case rewrites the shared fixture. Preserve this database at the first failure.
        return result

    def setUp(self):
        # Each test restores a healthy mock A/B/C. Fence reports left by the previous independent case.
        changed = self.query_db("""UPDATE routing_channel_health SET epoch=epoch+1,reason='',cooldown_until=DEFAULT,
            strikes=0,server_samples='{}',probe_token=DEFAULT,lease_until=DEFAULT
            WHERE NOT deleted AND (cooldown_until<>TIMESTAMPTZ 'epoch' OR server_samples<>'{}'::jsonb)""")
        if changed != "UPDATE 0":
            from operations_checks import scrape
            def healthy(values):
                return values["zooway_gateway_channel_snapshot_available"] == 1 and all(
                    values["zooway_gateway_channel_" + name] == 0 for name in ("cooling", "half_open", "probing"))
            for port in (self.embedded, self.remote):
                wait_for(lambda: scrape(self, port), healthy, "channel recovery on both Gateways")
        name = secrets.token_hex(6)
        self.password = secrets.token_urlsafe(24)
        self.login_name = name
        self.user = self.admin_post("users", {"login": name, "password": self.password})
        self.team = self.admin_post("teams", {"name": name, "billingMode": "POSTPAID"})
        self.membership = f"/admin/accounts/teams/{self.team}/members/{self.user}"
        call(self.control, "PUT", self.membership, self.admin, expect=204)
        self.models(["chat", "second"])
        self.session = call(self.control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": self.password})["sessionToken"]
        for server in self.upstreams.values():
            server.stream.force_sse_status = None
            server.stream.allow_usage.set()
            server.json_reply = None
            while not server.calls.empty():
                server.calls.get_nowait()

    def admin_post(self, resource, data):
        return call(self.control, "POST", "/admin/accounts/" + resource, self.admin, data, expect=201)["id"]

    def models(self, models):
        call(self.control, "PUT", f"/admin/accounts/teams/{self.team}/models", self.admin, {"models": models}, expect=204)

    def key(self, **policy):
        return call(self.control, "POST", "/portal/v1/api/account/keys", self.session, {"teamId": self.team, "name": "test", **policy}, expect=201)

    def wait_for_published_catalog(self):
        # Model visibility and channel health can both precede a subsequent rewrite or failover change.
        wait_for_catalog_revision(self.control, self.service_token, self.tmp / "protocol" / "protocol.log",
                                  self.tmp / "embedded" / "gateway.log", self.tmp / "remote" / "gateway.log")

    def wait_for_chat_key(self, key):
        for gateway in (self.embedded, self.remote):
            wait_for_model_key(gateway, key, ["chat"])

    def assert_wallet_records(self, expected):
        return wait_for_wallet_records(self.query_db, self.team, expected)

    def check_short_response(self, response, scenario):
        rid = response.getheader("X-Request-Id")
        if response.status == 200:
            return rid
        # Keep this isolated fixture's failed response and metadata before the disposable workdirs and PG go away.
        # No request bodies, inference log, connection settings or headers enter the evidence file.
        sample = response.read(768).decode("utf-8", "replace")
        evidence = {"scenario": scenario, "status": response.status, "requestId": rid, "mockResponsePrefix": sample}
        artifact = Path(__file__).resolve().parents[1] / "logs" / "short-503"
        artifact.mkdir(parents=True, exist_ok=True)
        path = artifact / f"failed-{uuid.uuid4()}.json"
        try:
            request = str(uuid.UUID(rid))
            fields = ("service", "event", "timestamp", "requestId", "attemptId", "api", "endpointId", "httpStatus",
                      "failureStage", "failureCode", "causeType", "controlHttpStatus", "providerStatus",
                      "providerRequestId", "delivery", "dispatched", "signal")
            rows = []
            until = time.monotonic() + 2
            while time.monotonic() < until:
                rows = [r for stream in ("trace", "billing") for r in jsonl_rows(self.tmp, stream) if r.get("requestId") == request]
                if any(r["event"] == "gateway_request_finished" for r in rows):
                    break
                time.sleep(.05)
            evidence["events"] = [{k: r[k] for k in fields if k in r} for r in rows]
            evidence["controlRejections"] = [line for line in (self.tmp / "control" / "control.log").read_text(
                encoding="utf-8", errors="replace").splitlines() if request in line and "wallet_reserve_rejected" in line]
            evidence["wallet"] = json.loads(self.query_db(f"""SELECT json_build_object(
                'holdState',(SELECT hold_state FROM billing_request WHERE request_id='{request}'),
                'saleStatus',(SELECT sale_status FROM billing_request WHERE request_id='{request}'),
                'debitCount',(SELECT count(*) FROM billing_wallet_entry WHERE request_id='{request}' AND kind='sale'))"""))
        except (ValueError, TypeError, OSError, subprocess.SubprocessError) as error:
            evidence["collectionError"] = type(error).__name__
        path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")
        self.fail(f"{scenario} returned HTTP {response.status}, requestId={rid}. Evidence: {path}")

    def assert_gateway_503(self, gateway, directory, key, body, stage, code, control_status=None):
        with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(503, response.status)
            rid = response.getheader("X-Request-Id")
            self.assertEqual("server_error", json.load(response)["error"]["type"])
        events = wait_for(lambda: [r for r in jsonl_rows(directory, "trace") if r.get("requestId") == rid],
                          lambda rows: any(r["event"] == "gateway_request_finished" for r in rows), "request finish")
        error, = [r for r in events if r["event"] == "gateway_request_error"]
        finish, = [r for r in events if r["event"] == "gateway_request_finished"]
        self.assertEqual((stage, code, 503, control_status, finish["attemptId"]),
                         (error["failureStage"], error["failureCode"], error["httpStatus"], error.get("controlHttpStatus"), error["attemptId"]))
        self.assertFalse(any(r["event"] == "gateway_route_selected" for r in events))
        self.assertTrue(any(rid in line and "gateway_request_error" in line for line in
                            (directory / "gateway.log").read_text(encoding="utf-8", errors="replace").splitlines()))
        self.seen("")
        return rid

    def chat(self, gateway, key, *, model="chat", stream=False, status=200):
        return call(gateway, "POST", "/gateway/v1/chat/completions", key, {"model": model, "stream": stream,
                    "messages": [{"role": "user", "content": "test"}]}, expect=status)

    def seen(self, expected):
        found = {}
        for name in expected:
            _, body, headers, _ = self.upstreams[name].calls.get(timeout=2)
            self.assertEqual(body["model"], "native")
            found[name] = headers
        self.assertTrue(all(s.calls.empty() for s in self.upstreams.values()), "another model was called")
        return found

    def inference_events(self, request_id, limit=2):
        path = f"/admin/observability/requests/{request_id}/inference?limit={limit}"
        events, after = [], "0"
        while after is not None:
            page = call(self.remote, "GET", path + "&after=" + after, self.admin)
            self.assertEqual(page["requestId"], request_id)
            events.extend(page["events"])
            after = page["nextCursor"]
        return events


class AccountsSmoke(AccountsFixture):
    def test_navigation_conflicts_and_inheritance_across_gateways(self):
        defaults = "/admin/v1/api/settings/site/navigation"
        personal = "/admin/v1/api/me/navigation-preferences"
        session = "/admin/v1/api/auth/session"
        token = provision_operator(self.remote, self.admin, "prefs-" + self.login_name, ["pricing"])["sessionToken"]
        original = call(self.embedded, "GET", defaults, self.admin)
        call(self.remote, "GET", defaults, token, expect=403)
        call(self.embedded, "PUT", defaults, token, {"revision": original["revision"], "pins": []}, expect=403)
        site = call(self.embedded, "PUT", defaults, self.admin, {
            "revision": original["revision"], "pins": ["pricing.cards"], "packages": {"routing": True, "operations": False}
        })
        restore = {**original, "revision": site["revision"]}
        if "packages" not in original:
            restore["resetFields"] = ["packages"]
        self.addCleanup(call, self.remote, "PUT", defaults, self.admin, restore)
        self.assertEqual({"routing": True, "operations": False}, site["packages"])
        login = call(self.remote, "GET", session, token)
        self.assertEqual(site, login["navigationDefaults"])
        self.assertNotIn("pins", login["navigationPreferences"])
        initial = call(self.embedded, "GET", personal, token)
        self.assertNotIn("packages", initial)
        for switches in ({"security": "false"}, {"unknown": True}, ["routing"]):
            call(self.remote, "PUT", personal, token, {"revision": initial["revision"], "packages": switches}, expect=400)
        first = call(self.remote, "PUT", personal, token, {
            "revision": initial["revision"], "pins": [], "packages": {"routing": False}
        })
        self.assertEqual([], first["pins"])
        self.assertEqual({"routing": False}, first["packages"])
        call(self.embedded, "PUT", personal, token, {"revision": initial["revision"], "pins": ["pricing.teams"]}, expect=409)
        self.assertEqual(first, call(self.embedded, "GET", session, token)["navigationPreferences"])
        self.assertNotIn("pins", call(self.remote, "GET", personal, self.admin))
        call(self.embedded, "PUT", personal, token, {"revision": first["revision"], "userId": self.user}, expect=400)
        reset = call(self.remote, "PUT", personal, token, {"revision": first["revision"], "resetFields": ["pins", "packages"]})
        self.assertNotIn("pins", reset)
        self.assertNotIn("packages", reset)
        self.assertEqual(reset, call(self.embedded, "GET", session, token)["navigationPreferences"])

    def test_internal_department_without_sales_or_credit(self):
        preset = "/admin/v1/api/settings/site/preset"
        teams = "/admin/v1/api/accounts/teams"
        portal = "/portal/v1/api/account"
        token = provision_operator(self.remote, self.admin, "org-" + self.login_name, ["accounts"])["sessionToken"]
        original = call(self.embedded, "GET", preset, self.admin)
        self.addCleanup(call, self.remote, "PUT", preset, self.admin, original)
        call(self.embedded, "PUT", preset, self.admin, {"sitePreset": "internal"})
        call(self.remote, "POST", teams, token, {"name": "client", "billingMode": "POSTPAID"}, expect=403)
        call(self.remote, "POST", teams, token, {"name": "dept", "internalUse": True, "creditLimit": "1"}, expect=400)
        team = call(self.remote, "POST", teams, token, {"name": "dept-" + self.login_name, "internalUse": True})["id"]
        path = teams + "/" + team
        self.assertTrue(call(self.embedded, "GET", path, token)["internalUse"])
        call(self.embedded, "PUT", path + "/members/" + self.user, token)
        call(self.remote, "PUT", path + "/models", token, {"models": ["chat"]})
        mine = call(self.remote, "GET", portal + "/me", self.session)["teams"]
        self.assertTrue(next(row for row in mine if row["id"] == team)["internalUse"])
        new_key = {"teamId": team, "name": "usage-only"}
        call(self.remote, "POST", portal + "/keys", self.session, {**new_key, "budgetLimit": "10"}, expect=400)
        issued = call(self.remote, "POST", portal + "/keys", self.session, {**new_key, "rpmLimit": 24})
        # Both model lists and the chat consume quota. Start with two grants per Gateway.
        wait_for_key_rate(self.query_db, issued["id"], "rpm", 4)
        key = issued["apiKey"]
        self.wait_for_chat_key(key)
        call(self.remote, "PUT", preset, self.admin, {"sitePreset": "b2b"})
        call(self.embedded, "POST", teams, token, {"name": "not-internal", "internalUse": True}, expect=403)
        body = {"model": "chat", "messages": [{"role": "user", "content": "usage"}]}
        with post(self.embedded, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(200, response.status)
            request = response.getheader("X-Request-Id")
            response.read()
        receipt = portal + "/teams/" + team + "/billing/requests/" + request
        bill = wait_for(lambda: call(self.remote, "GET", receipt, self.session),
                        lambda row: row.get("ready") and row.get("saleStatus") == "not_billable", "department usage receipt")
        self.assertTrue(bill["delivered"])
        self.assertEqual("personal", bill["credentialKind"])
        self.assertGreater(int(bill["outputTokens"]), 0)
        self.assertEqual("-1", bill["saleAmount"])
        self.assertEqual("none", bill["holdState"])
        self.assertNotIn("purchaseAmount", bill)
        self.assertEqual("0", self.query_db(f"SELECT count(*) FROM billing_wallet_entry WHERE team_id='{team}'"))

    def test_default_receiver_archives_refusal_across_gateway_nodes(self):
        key = self.key()["apiKey"]
        rejected = {"error": {"type": "content_policy", "message": "mock provider refuses the prompt"}}
        self.upstreams["A"].json_reply = 400, rejected
        body = {"model": "chat", "messages": [{"role": "user", "content": "fixture-" + uuid.uuid4().hex}]}
        self.wait_for_chat_key(key)
        # Embedded has no reporting URL override. Read back via the other Gateway and the shared Control.
        with post(self.embedded, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(400, response.status)
            request = response.getheader("X-Request-Id")
            self.assertEqual(rejected, json.loads(response.read()))
        events = wait_for(lambda: self.inference_events(request), lambda rows:
            {"chat_requesting", "send_to_provider", "received_no_stream_info"} <= {row["event"] for row in rows if row["complete"]},
            "default destination to archive prompt, outbound request and provider refusal")
        by_kind = {row["event"]: row["payload"] for row in events}
        self.assertEqual(body, by_kind["chat_requesting"])
        self.assertEqual(body["messages"], by_kind["send_to_provider"]["messages"])
        self.assertEqual("native", by_kind["send_to_provider"]["model"])
        self.assertEqual(rejected, by_kind["received_no_stream_info"])
        call(self.remote, "GET", f"/portal/v1/api/account/teams/{self.team}/inference-logs/{request}", self.session, expect=404)

    def finish_timing(self, request_id):
        url = f"/portal/v1/api/account/teams/{self.team}/analytics/requests/{request_id}/timing"
        timing = wait_for(lambda: call(self.remote, "GET", url, self.session), lambda r: r["ready"], "Protocol timing")
        audit = call(self.remote, "GET", "/admin/observability/requests/" + request_id, self.admin)["events"]
        finish, = (e for e in audit if e["event"] == "upstream_attempt_finished")
        self.assertEqual(timing["ttftMs"], finish["ttftMs"])
        self.assertFalse(any("logText" in e or "payload" in e for e in audit))
        return finish

    def test_delayed_model_output_and_full_inference_through_gateway(self):
        key = self.key()["apiKey"]
        call(self.remote, "PUT", "/portal/v1/api/account/me/inference-visibility", self.session, {"visible": True}, expect=204)
        headers = {"Authorization": "Bearer " + key}
        self.wait_for_chat_key(key)
        prompt = "test prompt " + secrets.token_hex(8)
        text = "分片 " + secrets.token_hex(8)
        message = [{"role": "user", "content": prompt}]
        role = b'data: {"choices":[{"delta":{"role":"assistant","content":null}}]}\n\n'
        chat = ('data: ' + json.dumps({"choices": [{"delta": {"reasoning_content": text}}]}, ensure_ascii=False) + '\r\n\r\n').encode()
        cases = [
            ("chat/completions", {"messages": message}, role, chat, b"data: [DONE]\r\n\r\n"),
            ("responses", {"input": prompt}, sse_frame("response.created", response={"model": "native"}),
             sse_frame("response.function_call_arguments.delta", delta=text), sse_frame("response.completed", response={"status": "completed"})),
            ("messages", {"messages": message, "max_tokens": 32}, sse_frame("message_start", message={"content": []}),
             sse_frame("content_block_delta", delta={"type": "text_delta", "text": text}), sse_frame("message_stop")),
        ]
        server = self.upstreams["A"]
        self.addCleanup(setattr, server, "native_stream", None)
        self.addCleanup(server.stream.allow_usage.set)
        for api, body, initial, output, terminal in cases:
            with self.subTest(api=api):
                server.native_stream = initial, [output, terminal]
                server.stream.allow_usage.clear()
                request = {"model": "chat", "stream": True, **body}
                with post(self.remote, "/gateway/v1/" + api, request, headers) as response:
                    self.assertEqual(response.status, 200)
                    request_id = response.getheader("X-Request-Id")
                    self.assertTrue(read_sse_frame(response))
                    # The metadata event already crossed both services. Only now allow model output.
                    time.sleep(.30)
                    server.stream.allow_usage.set()
                    self.assertIn(terminal.rstrip(), response.read())
                finish = self.finish_timing(request_id)
                self.assertGreaterEqual(finish["ttftMs"] - finish["upstreamHeadersMs"], 270)
                print(f"{api}: headers={finish['upstreamHeadersMs']} ms, ttft={finish['ttftMs']} ms", flush=True)
                records = wait_for(lambda: self.inference_events(request_id), lambda es:
                    any(e["logText"] == terminal.decode() for e in es) and any(e["event"] == "chat_requesting" for e in es),
                    "complete inference via Control")
                by_kind = {e["event"]: e for e in records}
                self.assertEqual(by_kind["chat_requesting"]["payload"], request)
                self.assertEqual(by_kind["send_to_provider"]["payload"]["model"], "native")
                frames = [e for e in records if e["event"] == "sse_chunk"]
                self.assertTrue(all(e["attemptId"] == finish["attemptId"] and e["complete"] for e in frames))
                self.assertEqual([e["sseIndex"] for e in frames], list(range(1, len(frames) + 1)))
                self.assertEqual([e["sseDelta"] for e in frames if "sseDelta" in e], [text])
                self.assertIn(output.decode(), [e["logText"] for e in frames])
                own = call(self.remote, "GET", f"/portal/v1/api/account/teams/{self.team}/inference-logs/{request_id}", self.session)["events"]
                self.assertEqual([text], [e["sseDelta"] for e in own if "sseDelta" in e])
                self.assertTrue(all("logText" not in e for e in own if e["event"] == "sse_chunk"))
                self.assertNotIn(key, json.dumps(records))
                self.seen("A")
        path = f"/admin/observability/requests/{request_id}/inference"
        for token in (None, self.session, key, self.service_token):
            call(self.remote, "GET", path, token, expect=401)

    def test_json_and_metadata_only_stream_have_no_ttft(self):
        key = self.key()["apiKey"]
        call(self.remote, "PUT", "/portal/v1/api/account/me/inference-visibility", self.session, {"visible": True}, expect=204)
        server = self.upstreams["A"]
        self.addCleanup(setattr, server, "native_stream", None)
        self.wait_for_chat_key(key)
        for streaming in (False, True):
            request = {"model": "chat", "stream": streaming, "messages": [{"role": "user", "content": "ordinary"}]}
            server.native_stream = (b'data: {"choices":[],"usage":{"output_tokens":0}}\n\n', [b'data: [DONE]\n\n'])
            with post(self.remote, "/gateway/v1/chat/completions", request, {"Authorization": "Bearer " + key}) as response:
                self.assertEqual(response.status, 200)
                request_id = response.getheader("X-Request-Id")
                raw = response.read()
            finish = self.finish_timing(request_id)
            self.assertEqual(-1, finish["ttftMs"])
            self.assertGreaterEqual(finish["upstreamHeadersMs"], 0)
            if not streaming:
                def response_body():
                    return next((e for e in self.inference_events(request_id) if e["event"] == "received_no_stream_info"), None)
                captured = wait_for(response_body, lambda e: e is not None and e["complete"], "non-stream response")
                expected = json.loads(raw)
                expected["model"] = "native"
                self.assertEqual(captured["payload"], expected)
                own = call(self.remote, "GET", f"/portal/v1/api/account/teams/{self.team}/inference-logs/{request_id}", self.session)["events"]
                own_reply, = (e for e in own if e["event"] == "received_no_stream_info")
                self.assertEqual(json.loads(raw), own_reply["payload"])
                self.assertNotIn("logText", own_reply)

        rejected = {"messages": [{"role": "user", "content": "missing model"}]}
        with post(self.remote, "/gateway/v1/chat/completions", rejected, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(400, response.status)
            request_id = response.getheader("X-Request-Id")
            error = json.loads(response.read())
        events = wait_for(lambda: self.inference_events(request_id), lambda es: len(es) == 2, "rejected request and response")
        self.assertEqual({"chat_requesting": rejected, "gateway_error_response": error}, {e["event"]: e["payload"] for e in events})

    def test_inference_keeps_sse_received_after_client_disconnect(self):
        key = self.key()["apiKey"]
        server = self.upstreams["A"]
        self.addCleanup(setattr, server, "native_stream", None)
        self.addCleanup(server.stream.allow_usage.set)
        initial = b'data: {"choices":[{"delta":{"content":"first"}}]}\r\n\r\n'
        late = b'data: {"choices":[{"delta":{"content":"late"}}],"usage":{"completion_tokens":2}}\r\n\r\n'
        terminal = b'data: [DONE]\r\n\r\n'
        server.native_stream = initial, [late, terminal]
        server.stream.allow_usage.clear()
        request = {"model": "chat", "stream": True, "messages": [{"role": "user", "content": "disconnect"}]}
        self.wait_for_chat_key(key)
        with post(self.remote, "/gateway/v1/chat/completions", request, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(initial, read_sse_frame(response))
            request_id = response.getheader("X-Request-Id")
        server.stream.allow_usage.set()
        events = wait_for(lambda: self.inference_events(request_id), lambda es:
                          any(e["logText"] == terminal.decode() for e in es), "detached inference through Control")
        frames = sorted((e for e in events if e["event"] == "sse_chunk"), key=lambda e: e["sseIndex"])
        self.assertEqual(["first", "late"], [e["sseDelta"] for e in frames if "sseDelta" in e])
        self.assertEqual(1, len({e["attemptId"] for e in frames}))
        self.seen("A")

    def test_moderation_refusal_is_retained_with_portal_visibility_off(self):
        login = lambda username: call(self.remote, "POST", "/portal/v1/api/account/login", body={"login": username, "password": self.password})["sessionToken"]
        peer_name = secrets.token_hex(8)
        peer = self.admin_post("users", {"login": peer_name, "password": self.password})
        call(self.control, "PUT", f"/admin/accounts/teams/{self.team}/members/{peer}", self.admin, expect=204)
        peer_session = login(peer_name)
        peer_team = self.admin_post("teams", {"name": "other-" + peer_name})
        call(self.control, "PUT", f"/admin/accounts/teams/{peer_team}/members/{self.user}", self.admin, expect=204)
        issued = self.key()
        key = issued["apiKey"]
        session_check = "/admin/auth/session"
        session_info = call(self.remote, "GET", session_check, self.admin)
        self.assertTrue(session_info["catalog"] and session_info["accounts"])
        self.assertIn("audit", session_info["permissions"])
        for token in (None, secrets.token_urlsafe(32), self.session, key, self.service_token):
            call(self.remote, "GET", session_check, token, expect=401)

        preference = "/portal/v1/api/account/me/inference-visibility"
        own = f"/portal/v1/api/account/teams/{self.team}/inference-logs"
        own_list = own + "?" + urlencode(history_bounds())
        self.assertFalse(call(self.remote, "GET", "/portal/v1/api/account/me", self.session)["showInferenceLogs"])
        call(self.remote, "GET", own_list, self.session, expect=404)
        call(self.remote, "PUT", preference, key, {"visible": True}, expect=401)
        refused = {"error": {"type": "content_policy", "message": "rejected by mock provider"}}
        self.upstreams["A"].json_reply = 400, refused
        self.wait_for_chat_key(key)

        def send():
            body = {"model": "chat", "messages": [{"role": "user", "content": "mock policy fixture " + secrets.token_hex(8)}]}
            headers = {"Authorization": "Bearer " + key, "X-Team-Id": peer_team, "X-User-Id": peer}
            with post(self.remote, "/gateway/v1/chat/completions", body, headers) as response:
                self.assertEqual(400, response.status)
                self.assertEqual(refused, json.loads(response.read()))
                request = response.getheader("X-Request-Id")
            events = wait_for(lambda: self.inference_events(request), lambda es:
                              {"chat_requesting", "received_no_stream_info"} <= {e["event"] for e in es if e["complete"]},
                              "admin sees both the prompt and the supplier refusal")
            by_kind = {e["event"]: e["payload"] for e in events}
            self.assertEqual(body, by_kind["chat_requesting"])
            self.assertEqual(refused, by_kind["received_no_stream_info"])
            return request

        first = send()
        call(self.remote, "GET", own + "/" + first, self.session, expect=404)
        call(self.remote, "PUT", preference, self.session, {"visible": True}, expect=204)
        page = wait_for(lambda: call(self.remote, "GET", own_list, self.session), lambda data: data["total"] == 1, "verified Gateway owner")
        self.assertEqual(first, page["items"][0]["requestId"])
        events = call(self.remote, "GET", own + "/" + first, self.session)["events"]
        self.assertEqual({"chat_requesting", "received_no_stream_info"}, {e["event"] for e in events})
        call(self.remote, "PUT", preference, peer_session, {"visible": True}, expect=204)
        self.assertEqual([], call(self.remote, "GET", own_list, peer_session)["items"])
        call(self.remote, "GET", own + "/" + first, peer_session, expect=404)
        call(self.remote, "GET", f"/portal/v1/api/account/teams/{peer_team}/inference-logs/{first}", self.session, expect=404)
        call(self.remote, "GET", own + "/" + first, key, expect=401)
        admin_list = "/admin/observability/requests?" + urlencode(history_bounds() | {"size": 1, "teamId": self.team})
        call(self.remote, "GET", admin_list, self.session, expect=401)
        call(self.remote, "PUT", preference, self.session, {"visible": False}, expect=204)
        second = send()
        call(self.remote, "GET", own + "/" + first, self.session, expect=404)
        call(self.remote, "GET", own + "/" + second + "?after=1", self.session, expect=404)
        result = wait_for(lambda: call(self.remote, "GET", admin_list, self.admin), lambda data: data["total"] == 2, "both refusals listed once")
        self.assertEqual(second, result["items"][0]["requestId"])
        self.assertEqual(first, call(self.remote, "GET", admin_list + "&page=2", self.admin)["items"][0]["requestId"])
        # Search only the visible part of this untagged Key, never a fifth random character.
        filters = {"keyword": "rejected by mock provider", "authKey": key[:len("sk-") + 4], "publicModel": "chat", "endpointId": "A",
                   "stream": "false", "outcome": "error", "durationMin": 0, "includeEvents": "true", "sort": "ttft_desc"}
        found = call(self.remote, "GET", admin_list + "&" + urlencode(filters), self.admin)
        self.assertEqual(2, found["total"])
        self.assertEqual({found["items"][0]["requestId"]}, {e["requestId"] for e in found["events"]})
        self.assertFalse(any("logText" in e for e in found["events"]))
        self.assertEqual(0, call(self.remote, "GET", admin_list + "&keyword=absent-evidence", self.admin)["total"])
        key_info, = call(self.remote, "GET", "/portal/v1/api/account/keys", self.session)
        self.assertEqual(key[:7] + "••••" + key[-4:], key_info["keyPrefix"])
        self.assertTrue(key_info["createTime"] and key_info["lastUsedAt"])
        call(self.remote, "PUT", preference, self.session, {"visible": True}, expect=204)
        call(self.remote, "DELETE", "/portal/v1/api/account/keys/" + issued["id"], self.session, expect=204)
        self.assertEqual(2, call(self.remote, "GET", own_list, self.session)["total"])
        call(self.remote, "DELETE", self.membership, self.admin, expect=204)
        call(self.remote, "GET", own + "/" + first, self.session, expect=404)
        self.assertTrue(self.inference_events(first))
        marker = "unattributed-" + secrets.token_hex(8)
        with post(self.remote, "/gateway/v1/chat/completions", {"model": "chat", "messages": [{"role": "user", "content": marker}]},
                  {"X-Request-Id": first, "X-User-Id": peer, "X-Team-Id": self.team}) as rejected:
            self.assertEqual(401, rejected.status)
            unowned = rejected.getheader("X-Request-Id")
            self.assertNotEqual(first, unowned)
            rejected.read()
        search = "/admin/observability/requests?" + urlencode(history_bounds() | {"keyword": marker})
        wait_for(lambda: call(self.remote, "GET", "/admin/observability/requests?" + urlencode(history_bounds()), self.admin),
                 lambda data: any(row["requestId"] == unowned for row in data["items"]), "unauthenticated refusal metadata")
        self.assertEqual(0, call(self.remote, "GET", search, self.admin)["total"])
        call(self.remote, "GET", own + "/" + unowned, peer_session, expect=404)

    def test_portal_task_pages_and_concurrency_require_team_membership(self):
        team_url = f"/portal/v1/api/account/teams/{self.team}"
        key_id = self.key()["id"]
        # Real task registration now derives the deadline from the async API or Batch window.
        for kind, api in (("media", "dashscope-video"), ("batch", "openai-batch")):
            request_id = str(uuid.uuid4())
            args = {"owner": self.team, "attempt": str(uuid.uuid4()), "api": api, "endpoint": "A", "model": "chat",
                    "createdAt": int(time.time() * 1000), "keyId": key_id, "gatewayInstance": "fixture"}
            body = {"model": "chat", "input": {"prompt": "fixture"}}
            if kind == "batch":
                args["file"] = "fixture-file"
                body = {"input_file_id": args["file"], "endpoint": "/v1/chat/completions", "completion_window": "24h"}
            call(self.control, "PUT", "/internal/task-submissions/" + request_id + "?" + urlencode(args),
                 self.service_token, body, headers={"Content-Type": "application/octet-stream"})
        batch = call(self.control, "POST", f"/internal/media-batches/teams/{self.team}", self.service_token,
                     {"idempotencyKey": "fixture", "fingerprint": "0" * 64, "keyId": key_id,
                      "items": [{"customId": "bad", "model": "chat", "api": "fixture-media", "rejectedStatus": 400}]})
        first = call(self.remote, "GET", history_url(team_url + "/tasks?size=1"), self.session)
        self.assertEqual(3, first["total"])
        ids = {first["items"][0]["id"]}
        for page in (2, 3):
            ids.add(call(self.remote, "GET", history_url(team_url + f"/tasks?size=1&page={page}"), self.session)["items"][0]["id"])
        self.assertEqual(3, len(ids))
        media_group, = call(self.remote, "GET", history_url(team_url + "/tasks?kind=media_batch"), self.session)["items"]
        self.assertEqual((batch["id"], "failed"), (media_group["id"], media_group["taskStatus"]))
        media, = call(self.remote, "GET", history_url(team_url + "/tasks?kind=media"), self.session)["items"]
        self.assertEqual("pending_submission", media["taskStatus"])
        limit_url = "/admin/accounts/customer-concurrency-limits/" + str(uuid.uuid4())
        call(self.remote, "PUT", limit_url, self.admin, {"teamId": self.team, "scope": "team", "limit": 7}, expect=204)
        limit, = call(self.remote, "GET", team_url + "/concurrency", self.session)
        self.assertEqual(("team", None, 7, 0),
                         (limit["scope"], limit["target"], limit["maxConcurrent"], limit["currentInFlight"]))
        sampled_at = datetime.fromisoformat(limit["sampledAt"].replace("Z", "+00:00"))
        self.assertIsNotNone(sampled_at.utcoffset())
        other = self.admin_post("teams", {"name": "other-" + self.login_name})
        for route in (history_url("/tasks"), "/concurrency"):
            call(self.remote, "GET", team_url + route, self.service_token, expect=401)
            call(self.remote, "GET", f"/portal/v1/api/account/teams/{other}" + route, self.session, expect=404)

    def test_catalog_operator_cannot_read_inference(self):
        login = {"login": "catalog-" + self.login_name, "password": self.password}
        user = self.admin_post("users", login)
        catalog = provision_operator(self.remote, self.admin, login["login"], ["catalog"], user)["sessionToken"]
        session = call(self.remote, "GET", "/admin/auth/session", catalog)
        self.assertEqual((user, ["catalog"]), (session["userId"], session["permissions"]))
        call(self.remote, "GET", "/admin/catalog/providers", catalog)
        call(self.embedded, "GET", "/admin/observability/requests?keyword=fixture", catalog, expect=403)
        call(self.remote, "GET", "/admin/observability/requests/fixture/inference", catalog, expect=403)
        raw_call(self.remote, "GET", "/admin/catalog/providers", self.admin, expect=401)

    def test_live_dashboard_and_member_statistics_through_gateway(self):
        admin_url = "/admin/analytics/overview?range=15m&teamId=" + self.team
        call(self.remote, "GET", admin_url, self.session, expect=401)
        call(self.remote, "GET", "/admin/dashboard/summary", expect=401)
        before = call(self.remote, "GET", "/portal/v1/api/account/keys", self.session)
        call(self.remote, "POST", "/portal/v1/api/account/keys", self.session,
             {"teamId": self.team, "name": "unsupported limit", "unrecognisedLimit": 10}, expect=400)
        self.assertEqual(before, call(self.remote, "GET", "/portal/v1/api/account/keys", self.session))
        key = self.key()
        self.wait_for_chat_key(key["apiKey"])
        reply = self.chat(self.remote, key["apiKey"])
        self.seen("A")
        tenant_url = f"/portal/v1/api/account/teams/{self.team}/analytics/overview?range=15m&keyIds={key['id']}"
        result = wait_for(lambda: call(self.remote, "GET", tenant_url, self.session),
                          lambda page: page["summary"].get("knownUsageRequests") == 1, "metered model request in tenant statistics")
        self.assertEqual(1, result["summary"]["count2xx"])
        self.assertEqual(1, sum(bucket["total"] for bucket in result["timeSeries"]))
        usage = reply["usage"]
        self.assertEqual(usage["total_tokens"], result["summary"]["totalTokens"])
        self.assertEqual(usage["prompt_cache_hit_tokens"] / usage["prompt_tokens"], result["summary"]["cacheHitRate"])
        model, = result["byModel"]
        self.assertEqual(("chat", usage["total_tokens"], -1), (model["publicModel"], model["tokens"], model["ttftMs"]))
        slow, = result["slowRequests"]
        self.assertEqual(key["id"], slow["keyId"])
        self.assertNotIn("endpointId", slow)
        listing, = call(self.remote, "GET", "/portal/v1/api/account/keys", self.session)
        self.assertEqual((self.user, 1), (listing["userId"], listing["requests24h"]))
        admin = call(self.remote, "GET", admin_url + "&endpointId=A", self.admin)
        self.assertEqual(1, admin["summary"]["totalRequests"])
        self.assertEqual(("chat", "A"), (admin["byModel"][0]["id"], admin["slowRequests"][0]["endpointId"]))
        self.assertEqual(0, call(self.remote, "GET", admin_url + "&endpointId=B", self.admin)["summary"]["totalRequests"])
        # An explicit historical window must win over the original preset on both read paths.
        yesterday = datetime.now(timezone.utc).date() - timedelta(days=1)
        start = datetime.combine(yesterday, datetime.min.time(), timezone.utc) - timedelta(seconds=1)
        end = start + timedelta(seconds=61)
        for path, token in ((tenant_url, self.session), (admin_url, self.admin)):
            dates = urlencode({"from": start.isoformat(), "to": end.isoformat()})
            report = call(self.remote, "GET", path + "&" + dates, token)
            self.assertEqual(report["summary"]["totalRequests"], 0)
            self.assertEqual(len(report["timeSeries"]), 2)
            for field, expected in (("from", start), ("to", end)):
                self.assertEqual(datetime.fromisoformat(report[field].replace("Z", "+00:00")), expected)
            too_long = urlencode({"from": start.isoformat(), "to": (end + timedelta(days=32)).isoformat()})
            call(self.remote, "GET", path + "&" + too_long, token, expect=400)
            call(self.remote, "GET", path + "&" + urlencode({"from": start.isoformat()}), token, expect=400)
        dashboard = call(self.remote, "GET", "/admin/dashboard/summary", self.admin)
        self.assertGreaterEqual(dashboard["traffic"]["summary"]["totalRequests"], 1)

    def test_management_pages_publications_and_dashboards_across_gateways(self):
        published = {"title": self.login_name, "content": "fixture", "scope": "authenticated", "level": "info", "active": True}
        notice = call(self.embedded, "PUT", "/admin/announcements", self.admin, published)["id"]
        self.assertNotIn(notice, [row["id"] for row in call(self.remote, "GET", "/portal/v1/api/announcements/active")["items"]])
        self.assertIn(notice, [row["id"] for row in call(self.remote, "GET", "/portal/v1/api/announcements/active", self.session)["items"]])
        dashboards = [{"id":"graf","name":"Traffic","kind":"grafana","url":"https://charts.example/d/traffic","embed":True}]
        path = "/admin/observability/external-dashboards"
        call(self.remote, "PUT", path, self.admin, dashboards, expect=204)
        self.assertEqual(dashboards, call(self.embedded, "GET", path, self.admin))
        call(self.remote, "GET", "/admin/alerts/overview", self.session, expect=401)
        rule_ids = self.query_db("SELECT id FROM alert_rule WHERE NOT deleted ORDER BY id").splitlines()
        rules = call(self.embedded, "GET", "/admin/alerts/overview", self.admin)["rules"]
        self.assertIn("rule-provider-credential", rule_ids)
        self.assertCountEqual(rule_ids, [rule["id"] for rule in rules])
        for path in ("/admin/accounts/users", "/admin/accounts/teams", "/admin/billing/pending", "/admin/billing/tasks",
                     "/admin/pricing/groups", "/admin/catalog/models", "/admin/billing/requests"):
            url = path + "?page=1&size=1"
            if path in ("/admin/billing/tasks", "/admin/billing/requests"):
                url = history_url(url)
            result = call(self.remote, "GET", url, self.admin)
            self.assertIn("total", result, path)
            self.assertLessEqual(len(result["items"]), 1, path)
        cost = call(self.embedded, "GET", "/admin/analytics/cost?range=7d&currency=CNY", self.admin)
        self.assertEqual("CNY",cost["currency"])
        self.assertIn("grossProfit",cost["summary"])

    def test_personal_operator_and_team_key_permissions_across_gateways(self):
        role = f"/admin/accounts/operators/{self.user}/accounts"
        auth = provision_operator(self.embedded, self.admin, self.login_name, ["accounts"], self.user)
        operator = auth["sessionToken"]
        self.assertEqual((self.user, True, False), (auth["userId"], auth["accounts"], auth["catalog"]))
        self.assertEqual(self.user, call(self.remote, "GET", "/admin/auth/session", operator)["userId"])
        call(self.remote, "PUT", role, operator, {"enabled": True}, expect=403)

        peer_name = "peer-" + self.login_name
        peer = call(self.remote, "POST", "/admin/accounts/users", operator,
                    {"login": peer_name, "password": self.password}, expect=201)["id"]
        call(self.embedded, "PUT", f"/admin/accounts/teams/{self.team}/members/{peer}", operator, expect=204)
        peer_session = call(self.embedded, "POST", "/portal/v1/api/account/login", body={"login": peer_name, "password": self.password})["sessionToken"]
        peer_key = call(self.remote, "POST", "/portal/v1/api/account/keys", peer_session, {"teamId": self.team, "name": "peer"}, expect=201)
        own = self.key()
        listing = f"/portal/v1/api/account/keys?teamId={self.team}&scope=team"
        call(self.remote, "GET", listing, self.session, expect=403)
        call(self.remote, "PUT", self.membership, operator, {"teamAdmin": True}, expect=204)
        team_keys = call(self.embedded, "GET", listing, self.session)
        self.assertEqual({peer_key["id"], own["id"]}, {row["id"] for row in team_keys})
        self.assertNotIn(peer_key["apiKey"], json.dumps(team_keys))
        self.assertEqual([own["id"]], [row["id"] for row in call(self.remote, "GET", "/portal/v1/api/account/keys", self.session)])
        call(self.remote, "DELETE", "/portal/v1/api/account/keys/" + peer_key["id"], self.session, expect=404)
        call(self.embedded, "PUT", self.membership, operator, {"teamAdmin": False}, expect=204)
        call(self.remote, "GET", listing, self.session, expect=403)

        audit = call(self.remote, "GET", history_url(f"/admin/accounts/operator-audit?userId={self.user}"), self.admin)
        # Page API success is HTTP 200. Match the actual creation, including its target.
        self.assertTrue(any(row["route"] == "/admin/accounts/users" and row["status"] == 200
                            and row["method"] == "POST" and row["action"] == "user.created" and row["targetId"] == peer
                            and row["requestId"] and row["login"] == self.login_name for row in audit))
        call(self.embedded, "DELETE", "/admin/auth/session", operator, expect=204)
        call(self.embedded, "GET", "/admin/auth/session", operator, expect=401)
        self.wait_session_expired(self.remote, "/admin/auth/session", operator)

    def wait_session_expired(self, port, path, token, *, refreshed=None):
        def status():
            with closing(http.client.HTTPConnection(HOST, port, timeout=3)) as client:
                client.request("GET", path, headers={"Authorization": "Bearer " + token})
                with client.getresponse() as response:
                    return page_reply(response, response.read())["code"]
        wait_for(status, lambda code: code == 401 and (refreshed is None or refreshed()),
                 "other Gateway to drop the logged-out session", timeout=5)

    def test_public_auth_boundaries_and_configurable_key_headers(self):
        portal = "/portal/v1/api/account"
        admin = "/admin/v1/api"
        settings = admin + "/settings/model-key-headers"
        path = "/gateway/v1/models"
        key = self.key()["apiKey"]
        second = self.key()
        operator = provision_operator(self.control, self.admin, self.login_name, ["catalog", "audit"], self.user)["sessionToken"]
        lookup = {"audience": "PORTAL", "digest": hashlib.sha256(self.session.encode()).hexdigest()}
        raw_call(self.control, "POST", "/internal/accounts/web-sessions", self.session, lookup, expect=401)
        for port in (self.embedded, self.remote):
            wait_for_model_key(port, key)
            wait_for_model_key(port, second["apiKey"])
            for header in ("ApiKey", "API-KEY", "X-Api-Key", "X-Goog-Api-Key"):
                self.assertTrue(raw_call(port, "GET", path, headers={header: key})["data"])
            self.assertTrue(raw_call(port, "GET", path, headers={"api-key": key, "apikey": key})["data"])
            self.assertTrue(raw_call(port, "GET", path, key, headers={"api-key": key})["data"])
            raw_call(port, "GET", path, headers={"api-key": key, "apikey": second["apiKey"]}, expect=401)
            raw_call(port, "GET", path, key, headers={"api-key": second["apiKey"]}, expect=401)
            raw_call(port, "GET", path, headers={"Authorization": "Basic ignored", "api-key": "placeholder"}, expect=401)
            raw_call(port, "GET", portal + "/me", headers={"x-goog-api-key": key}, expect=401)
            raw_call(port, "GET", admin + "/auth/session", headers={"x-api-key": key}, expect=401)
            raw_call(port, "GET", portal + "/me", key, expect=401)
            raw_call(port, "GET", admin + "/auth/session", self.session, expect=401)
            raw_call(port, "GET", portal + "/me", headers={"X-Gateway-Web-Session": "untrusted"}, expect=401)
            restored = raw_call(port, "GET", portal + "/me", self.session, headers={"X-Gateway-Web-Session": "untrusted"})
            self.assertEqual(self.user, restored["id"])
            self.assertEqual(self.user, raw_call(port, "GET", admin + "/auth/session", operator)["userId"])
        raw_call(self.remote, "PUT", settings, operator, {"additionalHeaders": ["Tenant-Key"]}, expect=403)
        bad = call(self.embedded, "PUT", settings, self.admin, {"additionalHeaders": ["X-Forwarded-For"]}, expect=400)
        self.assertIn("additionalHeaders", bad["message"])
        update = {"additionalHeaders": ["Tenant-Key", "tenant-key"]}
        def tenant_key_status(port, value):
            with closing(http.client.HTTPConnection(HOST, port, timeout=3)) as conn:
                conn.request("GET", path, headers={"Tenant-Key": value})
                with conn.getresponse() as response:
                    response.read()
                    return response.status

        saved = call(self.embedded, "PUT", settings, self.admin, update)
        try:
            self.assertEqual(["tenant-key"], saved["additionalHeaders"])
            self.assertIn("api-key", saved["requiredHeaders"])
            self.assertEqual(saved, call(self.remote, "PUT", settings, self.admin, {"additionalHeaders": None}))
            for port in (self.embedded, self.remote):
                wait_for(lambda: tenant_key_status(port, key), lambda s: s == 200, "custom model header propagated")
                body = {"model": "chat", "messages": [{"role": "user", "content": "header-check"}]}
                raw_call(port, "POST", "/gateway/v1/chat/completions", second["apiKey"], body,
                         headers={"Tenant-Key": key}, expect=401)
                self.seen("")
                raw_call(port, "POST", "/gateway/v1/chat/completions", body=body,
                         headers={"Tenant-Key": key, "Authorization": "Basic ignored",
                                  "X-Api-Key": "placeholder", "x-goog-api-key": "external"})
                headers = self.seen("A")["A"]
                self.assertFalse(headers.get("tenant-key") or headers.get("api-key") or headers.get("apikey"))
                self.assertFalse(headers.get("x-api-key") or headers.get("x-goog-api-key"))
                self.assertNotEqual("Basic ignored", headers.get("Authorization"))
                self.assertNotEqual("Bearer " + key, headers.get("Authorization"))
            call(self.control, "DELETE", portal + "/keys/" + second["id"], self.session, expect=204)
            for port in (self.embedded, self.remote):
                wait_for(lambda: tenant_key_status(port, second["apiKey"]), lambda s: s == 401,
                         "revoked key removed from snapshot")
                self.assertTrue(raw_call(port, "GET", path, second["apiKey"], headers={"Tenant-Key": key})["data"])
        finally:
            call(self.embedded, "PUT", settings, self.admin, {"additionalHeaders": []})

        # A hot identity can survive logout elsewhere. Removing a permission takes effect on the very next request.
        call(self.embedded, "PUT", admin + f"/accounts/operators/{self.user}/catalog", self.admin, {"enabled": False}, expect=204)
        self.assertEqual(["audit"], raw_call(self.remote, "GET", admin + "/auth/session", operator)["permissions"])
        raw_call(self.remote, "PUT", admin + "/catalog/vendors/blocked", operator, {"name": "blocked"}, expect=403)
        call(self.embedded, "PUT", admin + f"/accounts/operators/{self.user}/status", self.admin, {"enabled": False}, expect=204)
        raw_call(self.remote, "GET", admin + "/auth/session", operator, expect=401)
        login = {"login": self.login_name, "password": self.password}
        active = raw_call(self.embedded, "POST", portal + "/login", body=login)["sessionToken"]
        raw_call(self.remote, "GET", portal + "/me", active)
        raw_call(self.embedded, "DELETE", portal + "/session", active, expect=204)
        raw_call(self.control, "GET", portal + "/me", active, expect=401)
        raw_call(self.embedded, "GET", portal + "/me", active, expect=401)
        # Portal reads recheck revocation in Control even on a Gateway cache hit.
        raw_call(self.remote, "GET", portal + "/me", active, expect=401)
        self.wait_session_expired(self.remote, portal + "/me", active)

    def test_default_prepaid_team_and_alerts_during_a_billing_upload_outage(self):
        def admin(method, path, body=None, status=200):
            return call(self.remote, method, path, self.admin, body, expect=status)
        team_name = "retail-" + self.login_name
        admin("POST", "/admin/accounts/teams", {"name": team_name, "billingMode": "unknown"}, 400)
        created = admin("POST", "/admin/accounts/teams", {"name": team_name}, 201)
        self.assertEqual("PREPAID", created["billingMode"])
        self.team = created["id"]
        wallet = "/admin/billing/wallets/" + self.team
        admin("PUT", f"/admin/accounts/teams/{self.team}/members/{self.user}", status=204)
        self.models(["chat"])
        key = self.key()["apiKey"]
        admin("PUT", "/admin/catalog/models/native", {"vendorId": "fixture", "displayName": "Native", "category": "chat",
                                                      "contextWindow": 128, "maxOutputTokens": 16}, 204)
        admin("POST", "/admin/pricing/cards?id=retail", {"currency": "CNY", "rates": {
            "cacheHit": "1000000", "cacheMiss": "1000000", "output": "1000000"}}, 201)
        admin("POST", "/admin/pricing/models?id=chat", {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": "retail"}]}, 201)
        self.wait_for_published_catalog()
        self.wait_for_chat_key(key)
        self.chat(self.remote, key, status=402)
        self.seen("")
        admin("PUT", wallet + "/entries/" + str(uuid.uuid4()), {"amount": "200", "currency": "CNY", "reason": "receipt"}, 204)

        self.report_proxy.pause_billing.set()
        self.addCleanup(self.report_proxy.pause_billing.clear)
        self.report_proxy.online.clear()
        self.addCleanup(self.report_proxy.online.set)
        body = {"model": "chat", "messages": [{"role": "user", "content": "test"}]}
        with post(self.remote, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(200, response.status)
            request_id = response.getheader("X-Request-Id")
            response.read()
        self.seen("A")
        self.assert_wallet_records({request_id: WalletRecord(16, 144, "held", "awaiting_outcome", -1, 0, 0)})
        def alerts():
            snapshot = admin("GET", "/admin/billing/alerts")
            snapshot["frozenTeams"] = [row for row in snapshot["frozenTeams"] if row["teamId"] == self.team]
            return snapshot
        call(self.remote, "GET", "/admin/billing/alerts", self.session, expect=401)
        sources = {"billing-gateway", "billing-protocol"}
        offline = wait_for(alerts, lambda v: bool(v["frozenTeams"]), "funds visible with the entire log transport offline")
        self.assertEqual("awaiting_outcome", offline["frozenTeams"][0]["oldestSaleStatus"])
        self.report_proxy.online.set()
        snapshot = wait_for(alerts, lambda v: bool(v["frozenTeams"]) and sources <= {r["instance"] for r in v["stalledReporters"]},
                            "overdue funds and both blocked billing uploads")
        team, = snapshot["frozenTeams"]
        self.assertEqual((self.team, team_name, "CNY", 144, 144, 1), (team["teamId"], team["teamName"], team["currency"],
                         Decimal(team["overdueAmount"]), Decimal(team["totalFrozen"]), team["requestCount"]))
        self.assertEqual("billing-gateway", team["oldestGatewayInstance"])
        self.assertGreaterEqual(team["oldestAgeSeconds"], 1)
        self.assertTrue(all(r["knownPendingBytes"] > 0 for r in snapshot["stalledReporters"]))
        logs = self.tmp / "control" / "control.log"
        wait_for(lambda: logs.read_text(encoding="utf-8", errors="replace"),
                 lambda s: "billing_hold_overdue" in s and "billing_report_stalled" in s, "scheduled billing warnings")
        self.report_proxy.pause_billing.clear()
        wait_for(alerts, lambda v: not v["frozenTeams"] and not v["stalledReporters"], "both alerts to clear on durable replay")
        funds = admin("GET", wallet)
        self.assertEqual((88, 0), (Decimal(funds["available"]), Decimal(funds["reserved"])))
        self.assertEqual(request_id, team["oldestRequestId"])
        self.assert_wallet_records({request_id: WalletRecord(16, 144, "settled", "priced", 112, 1, -112)})

    def test_customer_slot_replay_while_another_gateway_waits_for_the_team(self):
        rule = str(uuid.uuid4())
        call(self.control, "PUT", "/admin/accounts/customer-concurrency-limits/" + rule, self.admin,
             {"scope": "team", "teamId": self.team, "limit": 1}, expect=204)
        issued = self.key()
        for gateway in (self.embedded, self.remote):
            wait_for_model_key(gateway, issued["apiKey"], ("chat",))
        body = {"model": "chat", "stream": True, "messages": [{"role": "user", "content": "keep the customer slot"}]}
        resume = self.upstreams["A"].stream.allow_usage
        resume.clear()
        self.addCleanup(resume.set)
        receipt = f" FROM customer_concurrency_lease WHERE rule_id='{uuid.UUID(rule)}' AND NOT deleted"
        with post(self.embedded, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + issued["apiKey"]}) as response:
            self.assertEqual(200, response.status)
            self.assertIn(b"first token", read_sse_frame(response))
            saved = self.query_db("SELECT pod_id,operation_id,deadline_ms,revision,lease_id" + receipt + " AND remaining=1")
            pod, operation, deadline, revision, lease = saved.split("|")
            acquire = {"podId": pod, "operationId": operation, "deadlineMs": int(deadline),
                       "rules": [{"ruleId": rule, "revision": int(revision)}]}
            path = "/internal/customer-concurrency/acquire"
            replay = call(self.control, "POST", path, self.service_token, acquire)
            self.assertEqual(("granted", [lease]), (replay["status"], [item["leaseId"] for item in replay["leases"]]))
            call(self.control, "POST", path, self.service_token, {**acquire, "podId": pod + "-other"}, expect=409)
            self.chat(self.remote, issued["apiKey"], status=429)
            self.assertEqual("1|1", self.query_db("SELECT count(*),sum(remaining)" + receipt))
            resume.set()
            self.assertIn(b"[DONE]", response.read())
        wait_for(lambda: self.query_db("SELECT remaining" + receipt), lambda value: value == "0", "first Gateway returns its slot")
        release = {"podId": pod, "leases": [{"leaseId": lease, "remaining": 0}]}
        call(self.control, "POST", "/internal/customer-concurrency/release", self.service_token, release, expect=204)
        self.assertEqual("stale", call(self.control, "POST", path, self.service_token, acquire)["status"])
        self.chat(self.remote, issued["apiKey"])
        wait_for(lambda: self.query_db("SELECT count(*),count(DISTINCT pod_id),sum(remaining)" + receipt),
                 lambda totals: totals == "2|2|0", "both Gateway owners have returned their own leases")

    def test_prepaid_sse_stripped_usage_and_real_debits_across_gateways(self):
        def put(path, value):
            call(self.control, "PUT", "/admin/" + path, self.admin, value, expect=204)

        model = "usage-relay"
        stations = [("returns-usage", "A"), ("rejects-options", "B")]
        public_models = [endpoint for endpoint, _ in stations]
        put("catalog/models/" + model, {"vendorId": "fixture", "displayName": model, "category": "chat",
                                      "contextWindow": 128, "maxOutputTokens": 64})
        call(self.control, "POST", "/admin/pricing/cards?id=usage-relay", self.admin,
             {"currency": "CNY", "rates": {"cacheHit": "250000", "cacheMiss": "1000000", "output": "2000000"}}, expect=201)
        for ep, supplier in stations:
            put("catalog/endpoints/" + ep, {"modelId": model, "providerId": supplier, "protocols": ["openai-chat"],
                                          "upstreamModel": "native", "requestStreamUsage": True})
            put("catalog/publications/" + ep, {"modelId": model, "endpoints": [{"endpointId": ep}]})
            call(self.control, "POST", "/admin/pricing/models?id=" + ep, self.admin,
                 {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": "usage-relay"}]}, expect=201)
            call(self.control, "POST", "/admin/pricing/endpoints?id=" + ep + "&purpose=PURCHASE", self.admin,
                 {"mode": "CARD", "cardId": "usage-relay"}, expect=201)
        put("catalog/endpoints/rejects-options/compat-transform", {"stripFields": ["stream_options"],
            "rewriteRules": ["max_completion_tokens -> max_tokens"]})
        put("catalog/endpoints/returns-usage/compat-transform", {"stripFields": [], "rewriteRules": [], "hideUnrequestedUsageFrame": True})
        strict = self.upstreams["B"].stream
        strict.reject_stream_options = True
        self.addCleanup(setattr, strict, "reject_stream_options", False)
        self.models(public_models)
        wallet = "billing/wallets/" + self.team
        put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        put(wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": "1000", "reason": "fixture"})
        key = self.key()["apiKey"]
        self.wait_for_published_catalog()
        result, expected = {}, {}
        # Both endpoints are new in this fixture. Model listing and channel health refresh independently.
        # Wait on each Pod's published gauges before measuring the first billable request to each station.
        from operations_checks import scrape
        targets = call(self.control, "GET", "/internal/routing/view", self.service_token)["targets"]
        self.assertTrue(set(public_models).issubset(targets))
        health_gauges = ["zooway_gateway_channel_" + state for state in ("healthy", "cooling", "half_open", "probing")]
        for label, gateway in [("embedded", self.embedded), ("remote", self.remote)]:
            wait_for_model_key(gateway, key, public_models)
            wait_for(lambda: scrape(self, gateway),
                     lambda values: values["zooway_gateway_channel_snapshot_available"] == 1 and
                                    sum(values[name] for name in health_gauges) == len(targets),
                     f"{label} Gateway to load the two new channel health targets")
            for ep, supplier in stations:
                supported = supplier == "A"
                body = {"model": ep, "messages": [{"role": "user", "content": "test"}], "stream": True}
                body["max_tokens" if supported else "max_completion_tokens"] = 16
                if not supported or label == "remote":
                    body["stream_options"] = {"include_usage": True}
                gate = self.upstreams[supplier].stream.allow_usage
                gate.clear()
                try:
                    with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
                        rid = self.check_short_response(response, ep)
                        self.assertIn(b"first token", read_sse_frame(response))
                        _, wire, _, _ = self.upstreams[supplier].calls.get(timeout=2)
                        self.assertEqual({"max_tokens": 16}, {k: wire[k] for k in ("max_tokens", "max_completion_tokens") if k in wire})
                        self.assertEqual({"include_usage": True} if supported else None, wire.get("stream_options"))
                        self.assertEqual(supported, "stream_options" in wire)
                        before = self.assert_wallet_records({rid: WalletRecord(16, 160, "held", "awaiting_outcome", -1, 0, 0)})[rid]
                        gate.set()
                        tail = response.read()
                        self.assertIn(b"[DONE]", tail)
                        self.assertEqual(supported and label == "remote", b'"usage"' in tail)
                finally:
                    gate.set()
                expected[rid] = (WalletRecord(16, 160, "settled", "priced", 64, 1, -64) if supported else
                                 WalletRecord(16, 160, "held", "missing_usage", -1, 0, 0))
                result[rid] = {"gateway": label, "endpoint": ep, "http": 200, "wireCap": wire["max_tokens"],
                               "wireStreamOptions": wire.get("stream_options"), "beforeFinalFrame": before._asdict()}
        self.assert_wallet_records(expected)
        for rid in expected:
            call(self.control, "POST", "/admin/billing/requests/" + rid + "/recheck", self.admin, expect=204)
        actual = self.assert_wallet_records(expected)
        balance = call(self.control, "GET", "/admin/" + wallet, self.admin)
        self.assertEqual((872, 320), (Decimal(balance["balance"]), Decimal(balance["reserved"])))
        portal = call(self.remote, "GET", history_url(f"/portal/v1/api/account/teams/{self.team}/billing/requests?page=1&size=100"), self.session)
        portal_by_id = {row["requestId"]: row for row in portal["items"]}
        for rid, ledger in actual.items():
            result[rid]["ledger"] = ledger._asdict()
            bill = call(self.embedded, "GET", "/admin/v1/api/billing/requests/" + rid, self.admin,
                        headers={"Accept": "application/vnd.llmgateway.control.v1+json"})
            attempt, = bill["attempts"]
            self.assertEqual((rid, ledger.sale_status, bill["deliveredAttemptId"]),
                             (bill["requestId"], bill["saleStatus"], attempt["attemptId"]))
            self.assertEqual(ledger.sale_status, attempt["purchaseStatus"])
            result[rid]["attemptId"] = attempt["attemptId"]
            counts = [attempt["cacheHit"], attempt["cacheMiss"], attempt["outputTokens"]]
            self.assertEqual([80, 20, 12] if ledger.hold_state == "settled" else [-1, -1, -1], counts)
            tenant_row = portal_by_id[rid]
            self.assertEqual(counts, [tenant_row[k] for k in ("cacheHitTokens", "cacheMissTokens", "outputTokens")])
            self.assertEqual(bill["saleAmount"], tenant_row["amount"])
            if ledger.sale_status == "missing_usage":
                stored = self.query_db(f"""SELECT cache_hit,cache_miss,cache_write,cache_write_1h,output_tokens,purchase_amount
                    FROM billing_attempt WHERE request_id='{uuid.UUID(rid)}' AND NOT deleted""")
                self.assertEqual("-1|-1|-1|-1|-1|-1", stored)
                self.assertEqual("-1", bill["saleAmount"])
            result[rid]["usage"] = dict(zip(("cacheHit", "cacheMiss", "output"), counts))
        (self.tmp / "prepaid-sse-by-request.json").write_text(json.dumps(result, indent=2, default=str), encoding="utf-8")
        self.check_disconnected_prepaid_stream(key)
        self.check_unset_and_free_prepaid_prices(key)

    def check_unset_and_free_prepaid_prices(self, key):
        path = "/gateway/v1/chat/completions"
        body = {"model": "returns-usage", "stream": True, "max_tokens": 16, "messages": [{"role": "user", "content": "test"}]}
        headers = {"Authorization": "Bearer " + key}
        def publish(output):
            call(self.control, "POST", "/admin/pricing/cards?id=usage-relay", self.admin,
                 {"currency": "CNY", "rates": {"cacheHit": "0", "cacheMiss": "0", "output": str(output)}}, expect=201)
            page = call(self.embedded, "GET", "/admin/v1/api/pricing/cards?id=usage-relay&page=1&size=1", self.admin)
            card = page["items"][0]
            offer = call(self.remote, "GET", f"/portal/v1/api/catalog/models/returns-usage?teamId={self.team}", self.session)
            payable = offer["price"]["prices"][0]["payableRates"]
            self.assertEqual((str(output), str(output), str(output), "0", "-1"),
                             (card["output"], card["rates"]["output"], payable["output"], payable["cacheHit"], payable["cacheWrite"]))
        upstream = self.upstreams["A"].calls
        pending_calls = upstream.qsize()
        publish(-1)
        with post(self.remote, path, body, headers) as response:
            self.assertEqual(503, response.status)
            response.read()
        self.assertEqual(pending_calls, upstream.qsize())

        publish(0)
        call(self.control, "POST", "/admin/pricing/cards?id=output-only", self.admin,
             {"currency": "CNY", "rates": {"output": "7"}}, expect=201)
        call(self.control, "POST", "/admin/pricing/models?id=rejects-options", self.admin,
             {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": "output-only"}]}, expect=201)
        directory = call(self.remote, "GET", f"/portal/v1/api/catalog/models?teamId={self.team}&sort=price_asc&byPublication=true", self.session)
        models = [m["publicModel"] for m in directory["items"]]
        self.assertLess(models.index("returns-usage"), models.index("rejects-options"))
        checks = {}
        for gateway in (self.embedded, self.remote):
            with post(gateway, path, body, headers) as response:
                rid = self.check_short_response(response, "zero-price SSE")
                self.assertIn(b"[DONE]", response.read())
            checks[rid] = WalletRecord(16, 0, "settled", "priced", 0, 1, 0)
        self.assert_wallet_records(checks)
        for rid in checks:
            call(self.control, "POST", "/admin/billing/requests/" + rid + "/recheck", self.admin, expect=204)
        final = self.assert_wallet_records(checks)
        (self.tmp / "zero-price-sse.json").write_text(json.dumps({rid: r._asdict() for rid, r in final.items()}, default=str), encoding="utf-8")

    def check_disconnected_prepaid_stream(self, key):
        gate = self.upstreams["A"].stream.allow_usage
        gate.clear()
        try:
            body = {"model": "returns-usage", "stream": True, "max_tokens": 16, "messages": [{"role": "user", "content": "disconnect"}]}
            with post(self.remote, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
                rid = self.check_short_response(response, "disconnect before usage")
                self.assertIn(b"first token", read_sse_frame(response))
            # Wait for the external connection to finish while the provider still withholds its usage.
            wait_for(lambda: self.query_db("SELECT payload->>'delivery' FROM billing_evidence WHERE "
                                          f"request_id='{uuid.UUID(rid)}' AND event='request_outcome' AND NOT deleted"),
                     lambda delivery: delivery == "delivered", "Gateway to record the delivered first output")
        finally:
            gate.set()
        check = {rid: WalletRecord(16, 160, "settled", "priced", 64, 1, -64)}
        self.assert_wallet_records(check)
        call(self.control, "POST", "/admin/billing/requests/" + rid + "/recheck", self.admin, expect=204)
        ledger = self.assert_wallet_records(check)[rid]
        (self.tmp / "prepaid-sse-disconnect.json").write_text(
            json.dumps({rid: ledger._asdict()}, indent=2, default=str), encoding="utf-8")

    def test_short_prepaid_requests_settle_once_by_id_after_failover(self):
        from operations_checks import scrape

        def admin(method, path, body=None, status=204):
            return call(self.control, method, path, self.admin, body, expect=status)

        def wait_for_remote_cooling(count):
            wait_for(lambda: scrape(self, self.remote),
                     lambda metrics: metrics["zooway_gateway_channel_snapshot_available"] == 1 and
                                     metrics["zooway_gateway_channel_cooling"] == count,
                     f"remote Gateway to observe {count} cooling endpoints")

        model = "prepaid-short"
        admin("PUT", "/admin/catalog/models/native", {"vendorId": "fixture", "displayName": "Native", "category": "chat",
                                                     "contextWindow": 128, "maxOutputTokens": 64})
        admin("PUT", "/admin/catalog/publications/" + model, {"modelId": "native", "endpoints": [{"endpointId": "A"}, {"endpointId": "B"}]})
        for endpoint, output_price in [("A", 1), ("B", 4)]:
            card = "short-" + endpoint
            admin("POST", "/admin/pricing/cards?id=" + card, {"currency": "CNY", "rates": {
                "cacheHit": "1000000", "cacheMiss": "1000000", "output": str(output_price * 1000000)}}, 201)
            admin("POST", f"/admin/pricing/endpoints?id={endpoint}&purpose=SALE", {"mode": "CARD", "cardId": card}, 201)
        admin("POST", "/admin/pricing/models?id=" + model, {"rules": [{"id": "retail", "mode": "ENDPOINT_LIST"}]}, 201)
        retry = "/admin/catalog/chat-failover"
        self.addCleanup(admin, "PUT", retry, admin("GET", retry, status=200))
        admin("PUT", retry, {"defaultStatuses": [], "endpointStatuses": {"A": [429]}})
        compat = "/admin/catalog/endpoints/B/compat-transform"
        self.addCleanup(admin, "PUT", compat, {"stripFields": [], "rewriteRules": []})
        admin("PUT", compat, {"stripFields": [], "rewriteRules": ["max_completion_tokens -> max_tokens"]})
        self.models([model])
        wallet = "/admin/billing/wallets/" + self.team
        admin("PUT", wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        def fund(amount):
            admin("PUT", wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": str(amount), "reason": "test"})
        fund(192)
        issued = self.key(retryEnabled=True)
        key = issued["apiKey"]
        self.wait_for_published_catalog()
        wait_for_model_key(self.remote, key)
        wait_for_model_key(self.embedded, key)
        headers = {"Authorization": "Bearer " + key, "X-Gateway-Prepaid-Max-Output-Tokens": "999999"}
        body = {"model": model, "messages": [{"role": "user", "content": "test"}]}
        path = "/gateway/v1/chat/completions"
        self.upstreams["A"].json_reply = 429, {"error": {"message": "busy"}}

        def seen_limits(first_field, cap, *, tried_a=True):
            delivered = [("B", "max_tokens")]
            if tried_a:
                delivered.insert(0, ("A", first_field))
            for endpoint, field in delivered:
                _, sent, _, _ = self.upstreams[endpoint].calls.get(timeout=2)
                limits = {name: sent[name] for name in ("max_tokens", "max_completion_tokens") if name in sent}
                self.assertEqual({field: cap}, limits, endpoint)
            self.seen("")

        # At the backup's price 192 covers 16 output tokens. The model's default of 64 needs 384.
        wait_for_remote_cooling(0)
        call(self.remote, "POST", path, key, body, expect=402)
        self.seen("")
        final_usage = self.upstreams["B"].stream.allow_usage
        final_usage.clear()
        self.addCleanup(final_usage.set)
        mirrored = {**headers, "x-api-key": key, "x-goog-api-key": "placeholder", "api-key": "sk-" + "Z" * 43}
        with post(self.embedded, path, {**body, "max_tokens": 16, "stream": True}, mirrored) as response:
            first = self.check_short_response(response, "opening prepaid SSE")
            self.assertIn(b"first token", read_sse_frame(response))
            seen_limits("max_tokens", 16)
            self.assert_wallet_records({first: WalletRecord(16, 192, "held", "awaiting_outcome", -1, 0, 0)})
            final_usage.set()
            self.assertIn(b"[DONE]", response.read())
        settled = {first: WalletRecord(16, 192, "settled", "priced", 148, 1, -148)}
        self.assert_wallet_records(settled)
        bill = admin("GET", "/admin/billing/requests/" + first, status=200)
        self.assertEqual(issued["id"], self.query_db("SELECT key_id FROM billing_request WHERE request_id='" + first + "'"))
        attempts = {row["endpoint_id"]: row["attempt_id"] for row in bill["attempts"]}
        self.assertEqual({"A", "B"}, set(attempts))
        self.assertEqual(attempts["B"], bill["delivered_attempt_id"])

        # The first 429 cools A for all gateways. Subsequent requests go directly to B with the same executable cap.
        wait_for(lambda: admin("GET", "/admin/catalog/channel-health", status=200),
                 lambda view: view.get("A", {}).get("endpoint", {}).get("reason") == "RATE_LIMIT", "shared rate limit")
        wait_for_remote_cooling(1)
        # Collect all client IDs before querying: a page of 24 used to miss at least two of these debits.
        fund(10000)
        self.report_proxy.pause_billing.set()
        self.addCleanup(self.report_proxy.pause_billing.clear)
        held = {}
        for i in range(26):
            field = (None, "max_tokens", "max_completion_tokens")[i % 3]
            cap = 64 if field is None else 16
            fields = {field: cap} if field else {}
            with post(self.remote, path, {**body, **fields, "stream": i % 2 == 0}, headers) as response:
                rid = self.check_short_response(response, f"request {i + 1}/26, cap {cap}, stream={i % 2 == 0}")
                response.read()
            seen_limits(field or "max_tokens", cap, tried_a=False)
            self.assertNotIn(rid, settled)
            amount = 128 + 4 * cap
            held[rid] = WalletRecord(cap, amount, "held", "awaiting_outcome", -1, 0, 0)
            settled[rid] = WalletRecord(cap, amount, "settled", "priced", 148, 1, -148)
        self.assert_wallet_records(held)
        self.report_proxy.pause_billing.clear()
        self.assert_wallet_records(settled)
        admin("POST", f"/admin/billing/requests/{first}/recheck")
        self.assert_wallet_records(settled)
        funds = admin("GET", wallet, status=200)
        self.assertEqual((10192 - len(settled) * 148, 0), (Decimal(funds["balance"]), Decimal(funds["reserved"])))

        # B reports 12 output tokens. The same 148 charge fits a 5-token reservation but exceeds a 4-token one.
        for expected in (
            WalletRecord(5, 148, "settled", "priced", 148, 1, -148),
            WalletRecord(4, 144, "review", "wallet_above_reservation", -1, 0, 0),
            WalletRecord(16, 192, "held", "missing_usage", -1, 0, 0),
        ):
            cap = expected.output_cap
            if expected.sale_status == "missing_usage":
                self.upstreams["B"].json_reply = 200, {"id": "incomplete-meter", "model": "native",
                    "choices": [{"index": 0, "message": {"role": "assistant", "content": "hello"}, "finish_reason": "stop"}]}
            with post(self.remote, path, {**body, "max_tokens": cap}, headers) as response:
                rid = self.check_short_response(response, f"reconciliation {expected.sale_status}, cap {cap}")
                response.read()
            seen_limits("max_tokens", cap, tried_a=False)
            self.assert_wallet_records({rid: expected})

    def test_short_prepaid_local_503_distinguishes_control_reply_from_timeout(self):
        name = "prepaid-diagnostics"
        def put(path, body):
            call(self.control, "PUT", path, self.admin, body, expect=204)
        put("/admin/catalog/models/" + name, {"vendorId": "fixture", "displayName": name, "category": "chat",
                                               "contextWindow": 128, "maxOutputTokens": 64})
        put("/admin/catalog/endpoints/" + name, {"modelId": name, "providerId": "A", "protocols": ["openai-chat"], "upstreamModel": "native"})
        put("/admin/catalog/publications/" + name, {"modelId": name, "endpoints": [{"endpointId": name}]})
        self.models([name])
        wallet = "/admin/billing/wallets/" + self.team
        put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        put(wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": "1000", "reason": "fixture"})
        key = self.key()["apiKey"]
        self.wait_for_published_catalog()
        wait_for_model_key(self.remote, key)
        wait_for(lambda: call(self.remote, "GET", "/gateway/v1/models", key)["data"], lambda rows: any(r["id"] == name for r in rows),
                 "validated and visible diagnostic endpoint")
        body = {"model": name, "max_tokens": 16, "messages": [{"role": "user", "content": "test"}]}
        args = self.remote, self.tmp / "remote", key, body, "wallet_reserve"
        missing = self.assert_gateway_503(*args, "control_http_error", control_status=503)
        control_log = (self.tmp / "control" / "control.log").read_text(encoding="utf-8", errors="replace")
        self.assertTrue(any(missing in line and "wallet_reserve_rejected stage=pricing" in line for line in control_log.splitlines()))
        call(self.control, "POST", "/admin/pricing/cards?id=" + name, self.admin,
             {"currency": "CNY", "rates": {"cacheHit": "1000000", "cacheMiss": "1000000", "output": "1000000"}}, expect=201)
        call(self.control, "POST", "/admin/pricing/models?id=" + name, self.admin,
             {"rules": [{"id": "sale", "mode": "FIXED_LIST", "cardId": name}]}, expect=201)
        # Hold only this fixture wallet row past the Gateway's 2s private HTTP deadline. All snapshots remain online.
        with ThreadPoolExecutor(1) as pool:
            blocker = pool.submit(self.query_db, f"""SET application_name='fixture_wallet_row_lock'; BEGIN;
                SELECT balance FROM billing_wallet WHERE team_id='{uuid.UUID(self.team)}' FOR UPDATE;
                SELECT pg_sleep(6); COMMIT""")
            wait_for(lambda: self.query_db("""SELECT count(*) FROM pg_stat_activity
                WHERE application_name='fixture_wallet_row_lock' AND wait_event='PgSleep'"""), lambda n: n == "1", "test wallet lock")
            timed_out = self.assert_gateway_503(*args, "control_timeout")
            blocker.result()
        # Control can commit after the caller times out. The durable, undispatched Gateway outcome releases that hold.
        wait_for(lambda: self.query_db(f"""SELECT hold_state FROM billing_request
            WHERE request_id='{uuid.UUID(timed_out)}'"""), lambda state: state == "released", "late hold release")
        self.assertEqual("0", self.query_db(f"""SELECT count(*) FROM billing_wallet_entry
            WHERE request_id IN ('{uuid.UUID(timed_out)}','{uuid.UUID(missing)}') AND kind='sale'"""))
        for request, code in [(missing, "control_http_error"), (timed_out, "control_timeout")]:
            wait_for(lambda: self.query_db(f"""SELECT count(*) FROM report_trace_event WHERE request_id='{uuid.UUID(request)}'
                AND event_name='gateway_request_error'"""), lambda count: count == "1", "Control to persist the Gateway error")
            stored = call(self.control, "GET", "/admin/observability/requests/" + request, self.admin)
            error, = [r for r in stored["events"] if r["event"] == "gateway_request_error"]
            self.assertEqual(("wallet_reserve", code), (error["failureStage"], error["failureCode"]))
        provider_error = {"error": {"message": "fixture station temporarily unavailable"}}
        self.upstreams["A"].json_reply = 503, provider_error
        with post(self.remote, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
            self.assertEqual(503, response.status)
            provider_request = response.getheader("X-Request-Id")
            self.assertEqual(provider_error, json.load(response))
        self.seen("A")
        trace = wait_for(lambda: [r for r in jsonl_rows(self.tmp, "trace") if r.get("requestId") == provider_request],
                         lambda rows: {"gateway_request_finished", "upstream_attempt_finished"} <= {r["event"] for r in rows},
                         "complete provider failure trace")
        self.assertFalse(any(r["event"] == "gateway_request_error" for r in trace))
        provider, = [r for r in trace if r["event"] == "upstream_attempt_finished"]
        self.assertEqual((name, 503, "http_error"), (provider["endpointId"], provider["httpStatus"], provider["reason"]))

    def test_prepaid_messages_tool_roundtrip_and_converted_backup_use_one_hold_per_turn(self):
        public = "tool-account"
        native = "anthropic-messages"
        chat = "openai-chat"

        def put(path, body):
            call(self.control, "PUT", path, self.admin, body, expect=204)

        put("/admin/catalog/models/" + public, {"vendorId": "fixture", "displayName": "Tool test", "category": "chat",
                                                "contextWindow": 100, "maxOutputTokens": 16})
        put("/admin/catalog/endpoints/tool-native", {"modelId": public, "providerId": "A", "protocols": [native], "upstreamModel": "native"})
        put("/admin/catalog/endpoints/tool-bridge", {"modelId": public, "providerId": "B", "protocols": [chat], "upstreamModel": "native",
                                                   "protocolConversions": {native: chat, "google-gemini": chat}})
        put("/admin/catalog/publications/" + public, {"modelId": public, "guestVisible": True,
            "endpoints": [{"endpointId": "tool-native"}, {"endpointId": "tool-bridge"}],
            "apiEndpoints": {native: ["tool-native", "tool-bridge"], "google-gemini": ["tool-bridge"]}})
        converted = "tool-converted-only"
        put("/admin/catalog/publications/" + converted, {"modelId": public, "guestVisible": True,
            "endpoints": [{"endpointId": "tool-bridge"}], "apiEndpoints": {"google-gemini": ["tool-bridge"]}})
        retry = "/admin/catalog/chat-failover"
        self.addCleanup(put, retry, call(self.control, "GET", retry, self.admin))
        put(retry, {"defaultStatuses": [], "endpointStatuses": {"tool-native": [429]}})
        call(self.control, "POST", "/admin/pricing/cards?id=" + public, self.admin,
             {"currency": "CNY", "rates": {"cacheHit": "1000000", "cacheMiss": "1000000", "output": "1000000"}}, expect=201)
        call(self.control, "POST", "/admin/pricing/models?id=" + public, self.admin,
             {"rules": [{"id": "tools", "mode": "FIXED_LIST", "cardId": public}]}, expect=201)
        wallet = "/admin/billing/wallets/" + self.team
        put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        put(wallet + "/entries/" + str(uuid.uuid4()), {"amount": "400", "currency": "CNY", "reason": "tool rounds"})
        self.models([public, converted])
        signed = self.key(retryEnabled=True)
        key = signed["apiKey"]
        native_key = self.key(retryEnabled=True, allowProtocolConversion=False)["apiKey"]
        self.wait_for_published_catalog()
        for gw in (self.embedded, self.remote):
            wait_for_model_key(gw, key)
        wait_for(lambda: call(self.control, "GET", "/admin/catalog/endpoints/tool-bridge", self.admin),
                 lambda e: e["validationStatus"] == "passed", "Protocol approval for the converted candidate")
        card = call(self.control, "GET", "/portal/v1/api/catalog/models/" + public)
        modes = {item["protocol"]: item["mode"] for item in card["protocolSupport"]}
        self.assertEqual({native: "mixed", "google-gemini": "converted"}, modes)
        admin_card = call(self.remote, "GET", "/admin/v1/api/catalog/publications/" + public, self.admin)
        self.assertEqual(card["protocolSupport"], admin_card["protocolSupport"])
        owner_url = "/admin/v1/api/accounts/keys/" + signed["id"] + "/owner"
        initial = call(self.embedded, "GET", owner_url, self.admin)
        self.assertTrue(initial["allowProtocolConversion"])
        self.assertTrue(initial["teamAllowsProtocolConversion"])
        self.assertTrue(initial["protocolConversionEffective"])
        team_policy = "/portal/v1/api/account/teams/" + self.team + "/protocol-conversion"
        key_policy = "/portal/v1/api/account/keys/" + signed["id"] + "/protocol-conversion"
        on, off = {"allowProtocolConversion": True}, {"allowProtocolConversion": False}

        def discovery(gw, token):
            return {m["id"] for m in call(gw, "GET", "/gateway/v1/models", token)["data"]}

        def active_on_both(expected):
            for gw in (self.remote, self.embedded):
                wait_for(lambda: discovery(gw, key), lambda names: public in names and (converted in names) == expected,
                         f"conversion permission {expected} on Gateway {gw}")

        def denied(gw, token):
            call(gw, "POST", "/gateway/v1beta/models/" + converted + ":generateContent", token,
                 {"contents": [{"parts": [{"text": "hi"}]}]}, headers={"X-Gateway-Allow-Protocol-Conversion": "true"}, expect=404)
            self.seen("")

        active_on_both(True)
        call(self.embedded, "PUT", key_policy, self.session, off, expect=204)
        active_on_both(False)
        call(self.control, "PUT", self.membership, self.admin, {"teamAdmin": True}, expect=204)
        call(self.remote, "PUT", team_policy, self.session, off, expect=204)
        call(self.control, "PUT", self.membership, self.admin, {"teamAdmin": False}, expect=204)
        denied(self.remote, key)
        call(self.remote, "PUT", team_policy, self.session, on, expect=403)
        call(self.embedded, "PUT", key_policy, self.session, on, expect=204)
        prefs = next(k for k in call(self.remote, "GET", "/portal/v1/api/account/keys", self.session) if k["id"] == signed["id"])
        self.assertTrue(prefs["allowProtocolConversion"])
        self.assertFalse(prefs["protocolConversionEffective"])
        owner = call(self.remote, "GET", owner_url, self.admin)
        self.assertTrue(owner["allowProtocolConversion"])
        self.assertFalse(owner["teamAllowsProtocolConversion"])
        self.assertFalse(owner["protocolConversionEffective"])
        denied(self.embedded, key)
        call(self.control, "PUT", self.membership, self.admin, {"teamAdmin": True}, expect=204)
        call(self.remote, "PUT", team_policy, self.session, on, expect=204)
        self.assertTrue(next(t for t in call(self.embedded, "GET", "/portal/v1/api/account/me", self.session)["teams"]
                             if t["id"] == self.team)["allowProtocolConversion"])
        self.assertTrue(call(self.embedded, "GET", "/admin/v1/api/accounts/teams/" + self.team, self.admin)["allowProtocolConversion"])
        self.assertTrue(call(self.remote, "GET", owner_url, self.admin)["protocolConversionEffective"])
        active_on_both(True)
        denied(self.remote, native_key)
        call(self.remote, "POST", "/gateway/v1beta/models/" + public + ":countTokens", key,
             {"contents": [{"parts": [{"text": "hi"}]}]}, expect=404)
        self.seen("")

        tools = [{"name": "weather", "input_schema": {"type": "object", "properties": {}}}]
        tool_call = {"type": "tool_use", "id": "toolu_example", "name": "weather", "input": {}}
        history = [{"role": "user", "content": "weather?"}]
        first = {"model": public, "max_tokens": 8, "messages": history, "tools": tools}
        answer = {"id": "msg_example", "model": "native", "type": "message", "role": "assistant",
                  "content": [tool_call], "stop_reason": "tool_use",
                  "usage": {"input_tokens": 3, "cache_read_input_tokens": 2, "cache_creation_input_tokens": 0, "output_tokens": 2}}
        self.upstreams["A"].json_reply = 200, answer
        expected = {}

        def turn(gw, body):
            with post(gw, "/gateway/v1/messages", body, {"Authorization": "Bearer " + key}) as response:
                content = response.read()
                self.assertEqual(200, response.status, content[:320])
                expected[response.getheader("X-Request-Id")] = WalletRecord(8, 108, "settled", "priced", 7, 1, -7)
                return json.loads(content)

        result = turn(self.remote, first)
        self.assertEqual([tool_call], result["content"])
        _, wire, _, _ = self.upstreams["A"].calls.get(timeout=2)
        self.assertEqual((tools, 8), (wire["tools"], wire["max_tokens"]))
        self.seen("")
        history.extend([{"role": "assistant", "content": result["content"]},
                        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "toolu_example", "content": "rain"}]}])
        self.upstreams["A"].json_reply = 429, {"error": {"type": "rate_limit_error", "message": "busy"}}
        self.upstreams["B"].json_reply = 200, {"id": "chatcmpl_b", "model": "native", "object": "chat.completion",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": "rain"}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": 5, "prompt_cache_hit_tokens": 2, "prompt_cache_miss_tokens": 3,
                      "completion_tokens": 2, "total_tokens": 7}}
        result = turn(self.embedded, first)
        self.assertEqual((public, "rain"), (result["model"], result["content"][0]["text"]))
        self.upstreams["A"].calls.get(timeout=2)
        path, wire, provider_headers, _ = self.upstreams["B"].calls.get(timeout=2)
        self.assertNotIn("x-gateway-allow-protocol-conversion", {h.lower() for h in provider_headers})
        self.assertTrue(path.endswith("/chat/completions"), path)
        self.assertEqual(8, wire.get("max_tokens", wire.get("max_completion_tokens")))
        self.assertEqual(("tool", "toolu_example", "rain"), tuple(wire["messages"][-1][k] for k in ("role", "tool_call_id", "content")))
        self.assertEqual("weather", wire["tools"][0]["function"]["name"])
        self.seen("")
        self.assertEqual(2, len(expected))
        self.assert_wallet_records(expected)
        # The native endpoint is cooling on both Pods. A forged conversion header cannot admit the backup.
        wait_for(lambda: call(self.control, "GET", "/admin/catalog/channel-health", self.admin),
                 lambda view: view.get("tool-native", {}).get("endpoint", {}).get("reason") == "RATE_LIMIT",
                 "native endpoint cooldown after the second turn")
        time.sleep(1.6)  # Let any already issued 1.5 s healthy view expire.
        call(self.remote, "POST", "/gateway/v1/messages", native_key, first,
             headers={"X-Gateway-Allow-Protocol-Conversion": "true"}, expect=503)
        self.seen("")
        call(self.remote, "POST", "/gateway/v1/messages", key, {**first, "tools": [{"type": "web_search_20250305", "name": "web_search"}]}, expect=400)
        self.seen("")
        call(self.control, "PUT", key_policy, self.session, off, expect=204)
        active_on_both(False)
        call(self.control, "PUT", key_policy, self.session, on, expect=204)
        active_on_both(True)
        call(self.control, "PUT", team_policy, self.session, off, expect=204)
        active_on_both(False)
        denied(self.remote, key)

    def test_system_prompt_scopes_follow_identity_model_and_selected_endpoint(self):
        base = "/admin/v1/api/outbound/system-prompt-prefixes"
        native_path = "/admin/catalog/models/native"
        native = call(self.control, "GET", native_path, self.admin)
        call(self.control, "PUT", native_path, self.admin, {"contextWindow": 4096, "maxOutputTokens": 32}, expect=204)
        settings = [("global", "", "global"), ("team", self.team, "team"), ("user", self.user, "user"),
                    ("public_model", "chat", "model"), ("endpoint", "A", "station A"), ("endpoint", "B", "station B")]
        refresh = "/admin/catalog/chat-failover"
        old_retry = call(self.control, "GET", refresh, self.admin)
        call(self.control, "PUT", refresh, self.admin, {"defaultStatuses": [], "endpointStatuses": {"A": [429]}}, expect=204)
        foreign = issue_model_key(self.control, self.admin, ["chat", "second"], wait_for_gateway=False)
        own = self.key(retryEnabled=True)["apiKey"]
        for scope, value, text in settings:
            path = f"{base}/{scope}?" + urlencode({"target": value})
            call(self.remote, "PUT", path, self.admin, {"prefix": text}, expect=204)
        call(self.remote, "PUT", base + "/global", self.admin, {"prefix": None}, expect=204)
        denied = provision_operator(self.control, self.admin, "read-" + self.login_name, ["audit"])["sessionToken"]
        call(self.embedded, "PUT", base + "/global", denied, {"prefix": "wrong"}, expect=403)
        error = call(self.remote, "PUT", base + "/team?target=" + str(uuid.uuid4()), self.admin, {"prefix": "x"}, expect=400)
        self.assertIn("target", error["message"])
        rules = call(self.remote, "GET", base, self.admin)
        forged = next(row["version"] for row in rules if row["scope"] == "user" and row["target"] == self.user)
        def wait_prefix_refresh():
            revision = call(self.control, "GET", "/internal/catalog/snapshot", self.service_token)["revision"]
            for directory, app in (("embedded", "gateway"), ("remote", "gateway"), ("protocol", "protocol")):
                logfile = self.tmp / directory / (app + ".log")
                wait_for(lambda: logfile.read_text(encoding="utf-8", errors="replace"),
                         lambda data: f"Loaded Control catalog revision={revision} " in data, directory + " prompt snapshot")
        wait_prefix_refresh()
        wait_for_model_key(self.embedded, own, ["chat"])
        wait_for_model_key(self.remote, foreign, ["second"])

        def wire(station, lines):
            _, sent, headers, _ = self.upstreams[station].calls.get(timeout=2)
            self.assertEqual({"role": "system", "content": "\n\n".join(lines + ["caller"])}, sent["messages"][0])
            self.assertEqual([{"role": "user", "content": "test"}], sent["messages"][1:])
            self.assertNotIn("X-Gateway-System-Prompt-Versions", headers)

        body = {"model": "second", "messages": [{"role": "system", "content": "caller"}, {"role": "user", "content": "test"}]}
        path = "/gateway/v1/chat/completions"
        limited_body = {**body, "max_tokens": 1}
        bare_estimate = len(json.dumps(limited_body).encode()) + 128 + 1
        limited_info = self.key(tpmLimit=bare_estimate * 6 * 2)
        limited = limited_info["apiKey"]
        wait_for_model_key(self.embedded, limited, ["second"])
        wait_for_key_rate(self.query_db, limited_info["id"], "tpm", bare_estimate * 2)
        call(self.embedded, "POST", path, limited, limited_body, expect=429)
        self.seen("")
        call(self.remote, "POST", path, foreign, body, headers={"X-Gateway-System-Prompt-Versions": forged})
        wire("A", ["global", "station A"])
        self.upstreams["A"].json_reply = 429, {"error": {"message": "busy"}}
        result = call(self.embedded, "POST", path, own, {**body, "model": "chat", "stream": True})
        self.assertIn(b"[DONE]", result)
        for station in "AB":
            wire(station, ["global", "team", "user", "model", "station " + station])
        self.seen("")
        audit = call(self.control, "GET", history_url("/admin/accounts/operator-audit"), self.admin)
        self.assertTrue(any(row["login"] == "fixture-operator" and row["status"] == 200
                            and row["method"] == "PUT" and row["action"] == "catalog.system_prompt_prefix_updated"
                            and row["targetId"] == "team:" + self.team
                            and row["target"] == "scope=team, target=" + self.team for row in audit))
        for scope, target, _ in settings:
            call(self.remote, "DELETE", f"{base}/{scope}?" + urlencode({"target": target}), self.admin, expect=204)
        wait_prefix_refresh()
        self.upstreams["A"].json_reply = None
        call(self.embedded, "POST", path, limited, limited_body)
        called = [p for p in self.upstreams.values() if not p.calls.empty()]
        self.assertEqual(len(called), 1)
        self.assertEqual(limited_body["messages"], called[0].calls.get_nowait()[1]["messages"])
        call(self.control, "PUT", native_path, self.admin,
             {field: native[field] for field in ("contextWindow", "maxOutputTokens")}, expect=204)
        call(self.control, "PUT", refresh, self.admin, old_retry, expect=204)

    def test_global_group_and_team_business_routes_across_gateways(self):
        model = "audience-" + uuid.uuid4().hex[:12]
        group = "group-" + uuid.uuid4().hex[:12]
        call(self.control, "PUT", "/admin/catalog/publications/" + model, self.admin,
             {"modelId": "native", "endpoints": [{"endpointId": name} for name in "ABC"]}, expect=204)
        self.models([model])
        call(self.control, "POST", "/admin/pricing/groups?id=" + group, self.admin, {"discount": "1"}, expect=201)
        call(self.control, "POST", "/admin/pricing/teams?id=" + self.team, self.admin, {"groupId": group}, expect=201)

        def pool(business, endpoints, **scope):
            call(self.control, "PUT", "/admin/accounts/business-pools/" + str(uuid.uuid4()), self.admin,
                 {"publicModel": model, "api": "openai-chat", "businessId": business, "endpoints": endpoints, **scope}, expect=204)

        pool("support", ["A"])
        pool("support", ["B", "C"], groupId=group)
        pool("support", ["C"], teamId=self.team)
        pool("reports", ["A"])
        pool("reports", ["B"], groupId=group)
        member = self.key()["apiKey"]
        other = issue_model_key(self.control, self.admin, [model], wait_for_gateway=False)
        body = {"model": model, "messages": [{"role": "user", "content": "test"}]}
        for gateway in (self.embedded, self.remote):
            for key in (member, other):
                wait_for_model_key(gateway, key, [model])
            for key, business, expected in ((member, "support", "C"), (member, "reports", "B"), (other, "support", "A")):
                call(gateway, "POST", "/gateway/v1/chat/completions", key, body, headers={"X-Business-Id": business})
                self.seen(expected)

    def test_order_affinity_across_gateway_pods_and_dynamic_headers(self):
        sticky = self.key(retryEnabled=True, affinityEnabled=True)
        ordinary = self.key(retryEnabled=True)["apiKey"]
        only_a = self.key()["apiKey"]
        self.wait_for_chat_key(only_a)
        self.upstreams["A"].stream.force_sse_status = 200
        self.chat(self.embedded, only_a, status=502)
        self.seen("A")
        self.chat(self.embedded, sticky["apiKey"])
        headers = self.seen("AB")
        timestamp = int(headers["A"]["X-Time"])
        self.assertLess(abs(time.time() - timestamp / 1000), 5)
        date = parsedate_to_datetime(headers["A"]["Date"])
        self.assertEqual(date.tzinfo, timezone.utc)
        self.assertEqual(int(date.timestamp()), timestamp // 1000)
        self.assertEqual(headers["B"]["Date"], "endpoint-fixed")
        self.assertEqual(int(headers["B"]["X-Override"]), int(headers["B"]["X-Time"]) // 1000)
        affinity = f"/internal/accounts/keys/{sticky['id']}/affinity?model=chat&api=openai-chat&revision=1"
        wait_for(lambda: call(self.control, "GET", affinity, self.service_token)["endpointId"], lambda ep: ep == "B",
                 "asynchronous cross-Pod affinity confirmation")
        self.chat(self.remote, sticky["apiKey"])
        self.assertGreater(int(self.seen("B")["B"]["X-Time"]), int(headers["B"]["X-Time"]))
        self.assertIn(b"[DONE]", self.chat(self.remote, sticky["apiKey"], stream=True))
        self.seen("B")
        self.upstreams["A"].json_reply = (200, {"object": "response", "status": "incomplete", "model": "native"})
        reply = call(self.remote, "POST", "/gateway/v1/responses", sticky["apiKey"], {"model": "chat", "input": "test"})
        self.assertEqual(reply["status"], "incomplete")
        self.seen("A")
        path = f"/internal/accounts/keys/{sticky['id']}/affinity?model=chat&api=openai-responses&revision=1"
        self.assertIsNone(call(self.control, "GET", path, self.service_token)["endpointId"])
        self.upstreams["A"].json_reply = None
        with post(self.remote, "/gateway/v1/chat/completions", {"model": "chat", "messages": [{"role": "user", "content": "switch"}]},
                  {"Authorization": "Bearer " + ordinary}) as response:
            self.assertEqual(200, response.status)
            switched = response.getheader("X-Request-Id")
            response.read()
        self.seen("AB")
        def attempts():
            events = self.inference_events(switched)
            return [(e["event"], e["attemptId"]) for e in events if e["complete"]]
        records = wait_for(attempts, lambda es: {k for k, _ in es} >= {
            "chat_requesting", "send_to_provider", "protocol_error_response", "received_no_stream_info"}, "both switch attempts")
        self.assertEqual(1, sum(k == "chat_requesting" for k, _ in records))
        sent = {a for k, a in records if k == "send_to_provider"}
        self.assertEqual(2, len(sent))
        self.assertEqual(sent, {a for k, a in records if k in ("received_no_stream_info", "protocol_error_response")})
        self.upstreams["A"].stream.force_sse_status = None
        self.chat(self.remote, ordinary)
        self.seen("A")
        self.chat(self.remote, sticky["apiKey"], model="second")
        self.seen("A")
        self.upstreams["B"].stream.force_sse_status = 200
        self.chat(self.remote, sticky["apiKey"])
        self.seen("BA")
        wait_for(lambda: call(self.control, "GET", affinity, self.service_token)["endpointId"], lambda ep: ep == "A",
                 "newer delivery wins across Gateway Pods")
        time.sleep(.21)  # The other Pod may have cached B for its configured 200 ms.
        self.chat(self.embedded, sticky["apiKey"])
        self.seen("A")
        traces = jsonl_rows(self.tmp / "remote" / "logs", "trace")
        self.assertTrue(any(t.get("keyId") == sticky["id"] and t.get("userId") == self.user and t.get("teamId") == self.team for t in traces))

    def test_key_guardrails_and_key_budget_across_gateways(self):
        model = "guarded-" + self.login_name
        price = model + "-retail"
        call(self.control, "PUT", "/admin/catalog/models/native", self.admin,
             {"vendorId": "fixture", "displayName": "Native", "category": "chat", "contextWindow": 128, "maxOutputTokens": 16}, expect=204)
        call(self.control, "PUT", "/admin/catalog/publications/" + model, self.admin,
             {"modelId": "native", "endpoints": [{"endpointId": "A"}]}, expect=204)
        self.models([model, "second"])
        call(self.control, "POST", "/admin/pricing/cards?id=" + price, self.admin,
             {"currency": "CNY", "rates": {"cacheHit": "1000000", "cacheMiss": "1000000", "output": "1000000"}}, expect=201)
        call(self.control, "POST", "/admin/pricing/models?id=" + model, self.admin,
             {"rules": [{"id": "sale", "mode": "FIXED_LIST", "cardId": price}]}, expect=201)
        prices = call(self.remote, "GET", "/admin/pricing/cards?id=" + price + "&page=1&size=1", self.admin)
        self.assertEqual(1, prices["total"])
        self.assertEqual(price, prices["items"][0]["cardId"])
        self.assertEqual("1000000", prices["items"][0]["rates"]["cacheHit"])
        self.assertEqual([], call(self.embedded, "GET", "/admin/pricing/cards?id=" + price + "&page=2&size=1", self.admin)["items"])
        call(self.remote, "POST", "/portal/v1/api/account/keys", self.session,
             {"teamId": self.team, "name": "invalid-budget", "budgetLimit": "-1"}, expect=400)
        self.assertFalse(any(k["name"] == "invalid-budget" for k in call(self.embedded, "GET", "/portal/v1/api/account/keys", self.session)))
        limited = self.key(allowedModels=[model], rpmLimit=12)
        capped = self.key(allowedModels=[model], budgetPeriod="daily", budgetLimit="144")
        path = "/portal/v1/api/account/keys/" + limited["id"] + "/guardrails"
        call(self.remote, "PUT", path, self.session, {"allowedModels": ["hidden"]}, expect=400)
        call(self.remote, "PUT", path, self.session, {"unknownLimit": 1}, expect=400)
        wait_for_key_rate(self.query_db, limited["id"], "rpm", 2)
        for port in (self.embedded, self.remote):
            visible = call(port, "GET", "/gateway/v1/models", limited["apiKey"])
            self.assertEqual([model], [r["id"] for r in visible["data"]])
        self.chat(self.remote, limited["apiKey"], model=model, status=429)
        self.chat(self.embedded, limited["apiKey"], model=model, status=429)
        call(self.remote, "GET", "/gateway/v1/models", secrets.token_hex(32), expect=401)
        call(self.remote, "PUT", path, self.session, {"allowedModels": [model]}, expect=204)
        saved = next(k for k in call(self.embedded, "GET", "/portal/v1/api/account/keys", self.session) if k["id"] == limited["id"])
        self.assertEqual(12, saved["rpmLimit"])
        # Release only the minute limit before checking the independent model restriction.
        call(self.remote, "PUT", path, self.session, {"rpmLimit": -1}, expect=204)
        wait_for_key_rate(self.query_db, limited["id"], "rpm", "unset")
        self.chat(self.embedded, limited["apiKey"], model="second", status=403)
        call(self.remote, "PUT", path, self.session, {"expiresAt": "2000-01-01T00:00:00Z"}, expect=204)
        time.sleep(.3)
        self.chat(self.remote, limited["apiKey"], model=model, status=401)
        self.seen("")
        self.report_proxy.pause_billing.set()
        self.addCleanup(self.report_proxy.pause_billing.clear)
        self.chat(self.remote, capped["apiKey"], model=model)
        self.seen("A")
        self.chat(self.embedded, capped["apiKey"], model=model, status=402)
        self.seen("")
        self.report_proxy.pause_billing.clear()
        def budget():
            return next(k for k in call(self.embedded, "GET", "/portal/v1/api/account/keys", self.session) if k["id"] == capped["id"])
        wait_for(budget, lambda k: k["budgetUsed"] is not None and Decimal(k["budgetUsed"]) == 112, "settled key budget")
        notices = call(self.remote, "GET", "/portal/v1/api/account/inbox", self.session)["items"]
        self.assertEqual(1, sum(n["title"] == "API Key 预算提醒" for n in notices))
        self.assertEqual("POSTPAID", call(self.remote, "GET", "/portal/v1/api/account/teams/" + self.team + "/wallet", self.session)["billingMode"])
        admin = call(self.embedded, "GET", history_url("/admin/billing/requests?teamId=" + self.team + "&status=priced&page=1&size=1"), self.admin)
        self.assertEqual(1, admin["total"])
        self.assertEqual(model, admin["items"][0]["publicModel"])
        bill_path = "/admin/billing/requests/" + admin["items"][0]["requestId"]
        legacy = call(self.remote, "GET", bill_path, self.admin)
        current = call(self.embedded, "GET", bill_path, self.admin, headers={"Accept": "application/vnd.llmgateway.control.v1+json"})
        self.assertEqual(legacy["request_id"], current["requestId"])
        self.assertEqual(legacy["attempts"][0]["purchase_status"], current["attempts"][0]["purchaseStatus"])
        self.assertNotIn("request_id", current)
        self.assertTrue(legacy["evidence"])
        self.assertEqual(legacy["evidence"], current["evidence"])

    def test_partial_catalog_and_contact_edits_preserve_state_across_gateways(self):
        root = "/admin/v1/api/catalog/"
        def put(path, body, port=None, expect=204):
            return call(port or self.remote, "PUT", root + path, self.admin, body, expect=expect)
        def get(path):
            return call(self.embedded, "GET", root + path, self.admin)
        name = "edit-" + self.login_name
        release = "publications/" + name
        put(release, {"modelId": "native", "endpoints": [{"endpointId": "A", "publicQuote": True}, {"endpointId": "B"}],
                      "active": False, "guestVisible": True, "guestPriceMode": "MIN", "contractTags": ["signed"],
                      "apiEndpoints": {"openai-chat": ["B"]}, "requestProfiles": {"openai-chat": "deepseek-chat"}})
        before = get(release)
        other_model = name + "-other"
        put("models/" + other_model, {"vendorId": "fixture", "displayName": other_model, "category": "chat"})
        # The revision is site-wide. Only committed edits advance it, even across gateways.
        before = {**before, "catalogRevision": before["catalogRevision"] + 1}
        self.assertEqual(before, get(release))
        error = put(release, {"modelId": other_model}, expect=409)
        self.assertTrue(any(field in error["message"] for field in ("endpoints[0].endpointId", "endpoints[1].endpointId")))
        self.assertEqual(before, get(release))
        error = call(self.embedded, "POST", "/admin/v1/api/pricing/endpoints?id=A&purpose=PURCHASE", self.admin,
                     {"mode": "CARD", "cardId": name + "-missing-card"}, expect=409)
        self.assertIn("cardId", error["message"])
        links = [{"endpointId": "C"}, {"endpointId": "B", "publicQuote": None}, {"endpointId": "A"}]
        put(release, {"endpoints": links, "active": None, "modelId": None, "contractTags": None,
                      "guestPriceMode": None, "requestProfiles": None, "apiEndpoints": None})
        after = get(release)
        self.assertEqual({**before, "catalogRevision": before["catalogRevision"] + 1,
                          "endpoints": [{"endpointId": "C", "publicQuote": False, "modelId": "native"}, *reversed(before["endpoints"])]}, after)
        call(self.embedded, "GET", "/portal/v1/api/catalog/models/" + name, expect=404)
        put(release, {"endpoints": [{"endpointId": "A"}]}, expect=400)
        self.assertEqual(after, get(release))
        with ThreadPoolExecutor(2) as pool:
            one = pool.submit(put, release, {"contractTags": ["enterprise"]})
            two = pool.submit(put, release, {"guestPriceMode": "MAX"}, self.embedded)
            one.result()
            two.result()
        self.assertEqual({**after, "catalogRevision": after["catalogRevision"] + 2,
                          "contractTags": ["enterprise"], "guestPriceMode": "MAX"}, get(release))
        put(release, {"endpoints": [], "apiEndpoints": {}, "requestProfiles": {}, "contractTags": []})
        cleared = get(release)
        self.assertEqual([False, [], {}, {}, []], [cleared[k] for k in ("active", "endpoints", "apiEndpoints", "requestProfiles", "contractTags")])
        put(release, {"active": True}, expect=400)
        put(release, {"endpoints": [{"endpointId": "A"}], "active": True})
        call(self.embedded, "DELETE", root + release, self.admin, expect=204)
        put(release, {"endpoints": [{"endpointId": "B"}]})
        call(self.remote, "GET", root + release, self.admin, expect=404)
        put(release, {"active": True})
        self.assertEqual("B", get(release)["endpoints"][0]["endpointId"])

        provider, model = "providers/" + name, "models/" + name
        put(provider, {"baseUrl": "https://example.invalid"}, expect=400)
        put(provider, {"name": "Test", "baseUrl": "https://example.invalid", "apiKeyEnv": "TEST_CREDENTIAL"})
        put(provider, {"name": "Edited", "baseUrl": None})
        self.assertEqual(["Edited", "https://example.invalid", "TEST_CREDENTIAL"], [get(provider)[k] for k in ("name","baseUrl","apiKeyEnv")])
        put(provider, {"apiKeyEnv": "", "baseUrl": ""})
        self.assertIsNone(get(provider)["apiKeyEnv"])
        self.assertIsNone(get(provider)["baseUrl"])
        put(model, {"displayName": "Incomplete"}, expect=400)
        put(model, {"vendorId": "fixture", "displayName": "Test", "category": "chat", "contextWindow": 16384,
                    "maxOutputTokens": 1024, "tags": ["one"], "releaseDate": "2026-01-01", "description": "original"})
        old_model = get(model)
        put(model, {"displayName": "Edited", "tags": None, "contextWindow": None, "releaseDate": None})
        self.assertEqual({**old_model, "displayName": "Edited"}, get(model))
        put(model, {"contextWindow": -1, "maxOutputTokens": -1, "tags": [], "clearReleaseDate": True, "description": ""})
        saved = get(model)
        self.assertEqual([-1, -1, [], "1970-01-01", None], [saved[k] for k in ("contextWindow","maxOutputTokens","tags","releaseDate","description")])
        put(model, {"maxOutputTokens": 0, "displayName": "Invalid"}, expect=400)
        self.assertEqual(saved, get(model))

        me = "/portal/v1/api/account/me"
        def contacts(port, **fields):
            call(port, "PUT", me + "/contacts", self.session, fields, expect=204)
        email = self.login_name + "@example.org"
        phone = "+1555" + str(secrets.randbelow(10**7)).zfill(7)
        call(self.remote, "PUT", me + "/contacts", self.session, {"email": email}, expect=400)
        code = secrets.token_urlsafe(32)
        digest = hashlib.sha256(code.encode()).hexdigest()
        self.query_db(f"""INSERT INTO account_email_verification(email,purpose,subject_id,subject_epoch,issued_day,token_digest,expires_at,next_send_at)
            SELECT '{email}','contact_email',id,session_epoch,CURRENT_DATE,'{digest}',now()+interval '10 minutes',now()+interval '1 minute'
            FROM account_user WHERE id='{self.user}'""")
        with ThreadPoolExecutor(2) as pool:
            one = pool.submit(contacts, self.remote, email=email, code=code)
            two = pool.submit(contacts, self.embedded, phone=phone, email=None)
            one.result()
            two.result()
        profile = call(self.embedded, "GET", me, self.session)
        self.assertEqual((email, phone), (profile["email"], profile["phone"]))
        peer = {"login": name + "-peer", "password": secrets.token_urlsafe(24)}
        user_path = "/admin/v1/api/accounts/users"
        call(self.remote, "POST", user_path, self.admin, {**peer, "email": email}, expect=409)
        contacts(self.remote, email="", phone=None)
        profile = call(self.embedded, "GET", me, self.session)
        self.assertEqual((None, phone), (profile["email"], profile["phone"]))
        call(self.embedded, "POST", user_path, self.admin, {**peer, "email": email}, expect=201)
        contacts(self.remote, phone="")
        self.assertIsNone(call(self.embedded, "GET", me, self.session)["phone"])

    def test_accounts_permissions_revocation_and_policy(self):
        call(self.control, "GET", "/admin/accounts/users", self.session, expect=401)
        call(self.control, "GET", "/internal/accounts/access", self.admin, expect=401)
        call(self.control, "POST", "/portal/v1/api/account/login", body={"login": self.login_name, "password": "wrong"}, expect=401)
        contact = {"email": self.login_name + "@example.org", "phone": "+1555" + str(secrets.randbelow(10**7)).zfill(7)}
        call(self.control, "PUT", "/portal/v1/api/account/me/contacts", self.session, contact, expect=400)
        call(self.control, "PUT", "/portal/v1/api/account/me/contacts", self.session, {"phone": contact["phone"]}, expect=204)
        me = call(self.control, "GET", "/portal/v1/api/account/me", self.session)
        self.assertEqual([me["email"], me["phone"], me["teams"][0]["models"]], [None, contact["phone"], ["chat", "second"]])
        team = call(self.control, "GET", f"/admin/accounts/teams/{self.team}", self.admin)
        self.assertEqual(team["members"], [{"id": self.user, "login": self.login_name, "status": "active",
                                            "displayName": "", "teamAdmin": False}])
        self.assertEqual(team["models"], ["chat", "second"])
        key = self.key()
        self.chat(self.embedded, None, status=401)
        self.chat(self.embedded, self.session, status=401)
        self.wait_for_chat_key(key["apiKey"])
        self.chat(self.embedded, key["apiKey"], model="hidden", status=403)
        visible = call(self.remote, "GET", "/gateway/v1/models", headers={"x-api-key": key["apiKey"]})
        self.assertEqual([x["id"] for x in visible["data"]], ["chat", "second"])
        self.assertTrue(all(s.calls.empty() for s in self.upstreams.values()))
        keys = call(self.control, "GET", "/portal/v1/api/account/keys", self.session)
        self.assertTrue(key["apiKey"] not in json.dumps(keys))
        self.assertFalse(keys[0]["retryEnabled"] or keys[0]["affinityEnabled"])
        listed = self.query_db("SELECT digest FROM account_api_key WHERE id='" + key["id"] + "'")
        self.assertTrue(listed == hashlib.sha256(key["apiKey"].encode()).hexdigest())
        path = "/portal/v1/api/account/keys/" + key["id"]
        call(self.control, "PUT", path + "/policy", self.session, {"retryEnabled": False, "affinityEnabled": True}, expect=400)
        call(self.control, "PUT", path + "/policy", self.session, {"retryEnabled": True, "affinityEnabled": True}, expect=204)
        other = self.admin_post("teams", {"name": secrets.token_hex(8)})
        call(self.control, "POST", "/portal/v1/api/account/keys", self.session, {"name": "foreign", "teamId": other}, expect=403)
        self.models(["second"])
        time.sleep(.25)
        self.chat(self.embedded, key["apiKey"], status=403)
        call(self.control, "DELETE", path, self.session, expect=204)
        time.sleep(.25)
        self.chat(self.remote, key["apiKey"], model="second", status=401)
        another = self.key()
        call(self.control, "DELETE", self.membership, self.admin, expect=204)
        time.sleep(.25)
        self.chat(self.remote, another["apiKey"], model="second", status=401)
        call(self.control, "DELETE", "/portal/v1/api/account/session", self.session, expect=204)
        call(self.control, "GET", "/portal/v1/api/account/me", self.session, expect=401)
        sensitive = (key["apiKey"], self.password, self.session, self.admin, self.service_token)
        for file in self.tmp.rglob("*"):
            if file.suffix in (".log", ".jsonl"):
                contents = file.read_text(encoding="utf-8", errors="replace")
                self.assertTrue(all(value not in contents for value in sensitive), "credential was written to a service log")

    def test_stale_confirmation_and_foreign_key_management(self):
        key = self.key(retryEnabled=True, affinityEnabled=True)
        path = "/portal/v1/api/account/keys/" + key["id"]
        call(self.control, "PUT", path + "/policy", self.session, {"retryEnabled": False}, expect=204)
        call(self.control, "PUT", path + "/policy", self.session, {"retryEnabled": True, "affinityEnabled": True}, expect=204)
        affinity = f"/internal/accounts/keys/{key['id']}/affinity?model=chat&api=openai-chat&revision="
        call(self.control, "PUT", affinity + "1", self.service_token, {"endpointId": "C"}, expect=204)
        self.assertIsNone(call(self.control, "GET", affinity + "3", self.service_token)["endpointId"])
        # A Key issued after both policy changes fences the access snapshot at revision 3.
        self.wait_for_chat_key(self.key()["apiKey"])
        self.chat(self.remote, key["apiKey"])
        self.seen("A")
        wait_for(lambda: call(self.control, "GET", affinity + "3", self.service_token)["endpointId"], lambda ep: ep == "A",
                 "asynchronous affinity after a policy revision")
        other_name, password = secrets.token_hex(7), secrets.token_urlsafe(22)
        self.admin_post("users", {"login": other_name, "password": password})
        session = call(self.control, "POST", "/portal/v1/api/account/login", body={"login": other_name, "password": password})["sessionToken"]
        call(self.control, "PUT", path + "/policy", session, {"retryEnabled": False}, expect=404)
        call(self.control, "DELETE", path, session, expect=404)

    def test_every_public_model_entry_requires_a_platform_key(self):
        paths = [
            ("GET", "/gateway/v1/models"), ("POST", "/gateway/v1/chat/completions"), ("POST", "/gateway/v1/messages"),
            ("POST", "/gateway/v1/responses"), ("POST", "/gateway/v1/images/generations"), ("POST", "/gateway/api/v3/images/generations"),
            ("POST", "/gateway/api/v1/services/aigc/video-generation/video-synthesis"), ("GET", "/gateway/api/v1/tasks"),
            ("GET", "/gateway/api/v3/contents/generations/tasks"), ("GET", "/gateway/v1/realtime?model=chat"),
            ("POST", "/gateway/v1/batches"), ("GET", "/gateway/v1/files"), ("POST", "/gateway/v1/media/batches"),
        ]
        for port in (self.embedded, self.remote):
            for method, path in paths:
                with self.subTest(port=port, path=path):
                    call(port, method, path, body={} if method == "POST" else None, expect=401)
            for wrong in (self.admin, self.session, self.service_token, "sk-" + secrets.token_urlsafe(32)):
                call(port, "GET", "/gateway/v1/models", wrong, expect=401)
            with post(port, "/gateway/v1/messages", b"malformed JSON") as response:
                self.assertEqual(401, response.status)
                failure = json.load(response)
                self.assertEqual("authentication_error", failure["error"]["type"])
                self.assertEqual(response.getheader("X-Request-Id"), failure["request_id"])
        for path in ("/internal/chat/completions", "/internal/media/A/openai-images", "/internal/batch/A/files", "/internal/realtime"):
            call(self.protocol, "POST", path, body={}, expect=401)
        self.seen("")
        key = self.key()["apiKey"]
        self.wait_for_chat_key(key)
        self.chat(self.embedded, key)
        self.seen("A")
        self.chat(self.remote, key)
        self.seen("A")

    def test_expired_authorization_snapshot_fails_closed(self):
        key = self.key()
        with ExitStack() as apps:
            work = Path(apps.enter_context(service_directory()))
            gateway_dir = work / "gateway"
            replica = ExitStack()
            apps.callback(replica.close)
            control = start_node(replica, work, "control", "control", self.control_env)
            config = {**self.gateway_env, **control_connection(control, self.service_token), "GATEWAY_ACCOUNTS_CONTROL_URL": f"http://{HOST}:{control}",
                      "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{self.protocol}",
                      "SPRING_APPLICATION_JSON": json.dumps({"gateway": {"accounts": {"snapshot-ttl": "1s", "refresh-interval": "100ms"}}})}
            gateway = start_node(apps, work, "gateway", "gateway", config)
            wait_for_model_key(gateway, key["apiKey"])
            self.chat(gateway, key["apiKey"])
            self.seen("A")
            replica.close()
            time.sleep(1.1)
            body = {"model": "chat", "messages": [{"role": "user", "content": "test"}]}
            self.assert_gateway_503(gateway, gateway_dir, key["apiKey"], body, "account_snapshot", "expired")

    def test_default_logout_window_and_idle_polling(self):
        key, catalog = "/internal/accounts/access", "/internal/catalog/snapshot"
        health, media, faults = "/internal/routing/view", "/internal/media-batches/claim", "/internal/routing/faults"
        sessions_path = "/internal/accounts/web-sessions"
        calls = {path: [] for path in (key, catalog, health, media, faults, sessions_path)}
        operator = provision_operator(self.control, self.admin, self.login_name, ["audit"], self.user)["sessionToken"]
        sessions = [("/portal/v1/api/account", "/me", self.session), ("/admin/v1/api/auth", "/session", operator)]

        class Observer(CatalogHandler):
            def dispatch(handler):
                path = handler.path.partition("?")[0]
                if path in calls:
                    calls[path].append(time.monotonic())
                if path.startswith(("/portal/", "/admin/")):
                    return handler.forward_to_control()
                super().dispatch()

            do_GET = do_POST = dispatch

        with ThreadingHTTPServer((HOST, 0), Observer) as server, ExitStack() as apps:
            server.token = self.service_token
            server.snapshot = json.dumps(call(self.control, "GET", catalog, self.service_token)).encode()
            server.accounts = urlsplit(f"http://{HOST}:{self.control}")
            threading.Thread(target=server.serve_forever, daemon=True).start()
            apps.callback(server.shutdown)
            settings = {**control_connection(server.server_port, self.service_token),
                        "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{self.protocol}"}
            del settings["CONTROL_CATALOG_REFRESH_INTERVAL"]
            work = self.tmp / "idle-polling"
            gateway = start_node(apps, self.tmp, "gateway", "idle-polling", settings)
            for prefix, read, token in sessions:
                raw_call(gateway, "GET", prefix + read, token)
                raw_call(self.embedded, "DELETE", prefix + "/session", token, expect=204)
                raw_call(self.control, "GET", prefix + read, token, expect=401)
            wait_for(lambda: len(calls[health]), lambda n: n >= 5, "five regular health snapshots", timeout=26)
            # Both Gateway identities are still cached. Control rechecks the
            # digest before returning private profile or navigation data.
            self.assertEqual(2, len(calls[sessions_path]))
            raw_call(gateway, "GET", "/portal/v1/api/account/me", self.session, expect=401)
            raw_call(gateway, "GET", "/admin/v1/api/auth/session", operator, expect=401)
            raw_call(gateway, "GET", "/admin/v1/api/me/navigation-preferences", operator, expect=401)
            self.assertEqual(2, len(calls[sessions_path]))
            wait_for(lambda: [len(calls[p]) for p in (key, catalog, health, media)],
                     lambda n: all(got >= want for got, want in zip(n, (3, 2, 5, 6))),
                     "production polling intervals without model traffic", timeout=26)
            for prefix, read, token in sessions:
                previous = len(calls[sessions_path])
                self.wait_session_expired(gateway, prefix + read, token,
                                          refreshed=lambda: len(calls[sessions_path]) > previous)
                self.assertGreater(len(calls[sessions_path]), previous)
            for path, min_seconds, workers in ((key, 14.8, 1), (catalog, 29, 1), (health, 4.8, 1), (media, 9.8, 2)):
                samples = calls[path][:]
                self.assertTrue(all(b - a >= min_seconds for a, b in zip(samples, samples[workers:])), (path, samples))
            self.assertEqual([], calls[faults])
            elapsed = {p: [round(stamp - times[0], 2) for stamp in times] for p, times in calls.items()}
            (work / "observed-seconds.json").write_text(json.dumps(elapsed, indent=2), encoding="utf-8")

    def test_authorization_refreshes_without_traffic_and_accepts_a_cold_key(self):
        key = self.key()["apiKey"]
        survivor = self.key()["apiKey"]
        digest = hashlib.sha256(key.encode()).hexdigest()
        survivor_digest = hashlib.sha256(survivor.encode()).hexdigest()
        snapshot = call(self.control, "GET", "/internal/accounts/access", self.service_token)
        client = snapshot["keys"][digest]
        other_client = snapshot["keys"][survivor_digest]
        # Put the freshly issued key after ten thousand distinct active digests.
        snapshot["keys"] = {hashlib.sha256(str(n).encode()).hexdigest(): {**client, "keyId": str(uuid.UUID(int=n))}
                            for n in range(10000)}
        snapshot["keys"][digest] = client
        snapshot["keys"][survivor_digest] = other_client
        body = json.dumps(snapshot).encode()
        reads = []
        pause, paused = threading.Event(), threading.Event()
        release = threading.Event()

        class SnapshotHandler(CatalogHandler):
            def do_GET(handler):
                if handler.path != "/internal/accounts/access":
                    return handler.dispatch()
                if handler.headers.get("Authorization") != "Bearer " + self.service_token:
                    return handler.send_error(401)
                reads.append(time.monotonic())
                if pause.is_set() and not paused.is_set():
                    paused.set()
                    release.wait(20)
                payload = body
                handler.send_response(200)
                handler.send_header("Content-Type", "application/json")
                handler.send_header("Content-Length", str(len(payload)))
                handler.end_headers()
                handler.wfile.write(payload)

        with ThreadingHTTPServer((HOST, 0), SnapshotHandler) as server, ExitStack() as apps:
            server.token = self.service_token
            server.snapshot = json.dumps(call(self.control, "GET", "/internal/catalog/snapshot", self.service_token)).encode()
            server.accounts = urlsplit(f"http://{HOST}:{self.control}")
            threading.Thread(target=server.serve_forever, daemon=True).start()
            apps.callback(server.shutdown)
            settings = {**self.gateway_env, **control_connection(server.server_port, self.service_token),
                        "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{self.protocol}",
                        "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "200ms", "GATEWAY_ACCOUNTS_TIMEOUT": "12s"}
            work = apps.enter_context(service_directory())
            gateway = start_node(apps, Path(work), "gateway", "cold-key", settings)
            apps.callback(release.set)
            wait_for(lambda: len(reads), lambda n: n >= 2, "two background reads before any client request")
            pause.set()
            self.assertTrue(paused.wait(10), "pause the next refresh after the Gateway is listening")
            before = len(reads)
            unknown = "sk-" + secrets.token_urlsafe(32)
            for _ in range(8):
                call(gateway, "GET", "/gateway/v1/models", key)
                call(gateway, "GET", "/gateway/v1/models", unknown, expect=401)
            self.assertEqual(len(reads), before)
            del snapshot["keys"][digest]
            body = json.dumps(snapshot).encode()
            release.set()
            wait_for(lambda: len(reads), lambda n: n > before, "revocation published before next client request")
            call(gateway, "GET", "/gateway/v1/models", key, expect=401)
            # A partial Control response must leave the last complete authorization snapshot in service.
            body = b'{}'
            before = len(reads)
            wait_for(lambda: len(reads), lambda n: n >= before + 2, "two incomplete refreshes")
            call(gateway, "GET", "/gateway/v1/models", survivor)
            call(gateway, "GET", "/gateway/v1/models", unknown, expect=401)

    def test_stateless_harness_requests_on_both_deployments(self):
        key = self.key(retryEnabled=True)["apiKey"]
        turns = [{"role": "user", "content": [{"type": "text", "text": "first", "cache_control": {"type": "ephemeral"}}]},
                 {"role": "assistant", "content": "answer"}, {"role": "user", "content": "next"}]
        replay = [{"type": "reasoning", "summary": [], "encrypted_content": "self-contained"},
                  {"role": "user", "content": "next"}]
        self.wait_for_chat_key(key)
        for gateway in (self.embedded, self.remote):
            for field, value, code in (("previous_response_id", "resp_private", "previous_response_not_found"),
                                       ("conversation", {"id": "conv_private"}, "stateful_not_supported"),
                                       ("background", True, "stateful_not_supported"),
                                       ("input", [{"type": "item_reference", "id": "msg_private"}], "stateful_not_supported")):
                error = call(gateway, "POST", "/gateway/v1/responses", key, {"model": "chat", "input": "full", field: value}, expect=400)["error"]
                self.assertEqual((error["type"], error["code"]), ("invalid_request_error", code))
                self.assertEqual(error["param"], "input[0]" if field == "input" else field)
            for field, value in (("container", "container_private"), ("container", {"id": "container_private"}), ("session_id", "session_private")):
                error = call(gateway, "POST", "/gateway/v1/messages", key, {"model": "chat", "messages": turns, "max_tokens": 32, field: value}, expect=400)
                self.assertEqual((error["type"], error["error"]["type"]), ("error", "invalid_request_error"))
                self.assertTrue(error["request_id"])
            for method, path in (("GET", "/gateway/v1/responses/resp_private"), ("DELETE", "/gateway/v1/responses/resp_private"),
                                 ("GET", "/gateway/v1/responses/resp_private/input_items"), ("POST", "/gateway/v1/responses/resp_private/cancel")):
                self.assertEqual(call(gateway, method, path, key, expect=404)["error"]["code"], "stateful_not_supported")
            upgrade = {"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ==", "Sec-WebSocket-Version": "13"}
            self.assertEqual(call(gateway, "GET", "/gateway/v1/responses", key, headers=upgrade, expect=426)["error"]["code"], "websocket_not_supported")
            call(gateway, "GET", "/gateway/v1/responses/resp_private", expect=401)
            self.seen("")
            self.upstreams["A"].json_reply = 200, native_reply("responses")
            for store in ({}, {"store": True}):
                body = {"model": "chat", "input": replay, "include": ["reasoning.encrypted_content"], **store}
                call(gateway, "POST", "/gateway/v1/responses", key, body)
                _, sent, _, _ = self.upstreams["A"].calls.get(timeout=2)
                self.assertEqual(sent, {**body, "model": "native", "store": False})
            self.upstreams["A"].json_reply = 200, native_reply("messages")
            body = {"model": "chat", "messages": turns, "max_tokens": 32}
            call(gateway, "POST", "/gateway/v1/messages", key, body)
            _, sent, _, _ = self.upstreams["A"].calls.get(timeout=2)
            self.assertEqual(sent, {**body, "model": "native"})
            self.seen("")

    def test_non_success_does_not_replace_affinity_and_restart_preserves_accounts(self):
        key = self.key(retryEnabled=True, affinityEnabled=True)
        self.wait_for_chat_key(key["apiKey"])
        self.upstreams["A"].stream.force_sse_status = 200
        self.upstreams["B"].json_reply = (429, {"error": {"message": "busy"}})
        self.chat(self.remote, key["apiKey"], status=429)
        self.seen("AB")
        self.upstreams["B"].json_reply = None
        self.upstreams["A"].stream.force_sse_status = None
        self.chat(self.embedded, key["apiKey"])
        self.seen("A")
        with service_directory() as folder, service("control", self.control_env, folder, port=0, wait_ready=True) as other:
            profile = call(other, "GET", "/portal/v1/api/account/me", self.session)
            self.assertEqual(profile["id"], self.user)
            self.assertTrue(any(k["id"] == key["id"] for k in call(other, "GET", "/portal/v1/api/account/keys", self.session)))


if __name__ == "__main__":
    # The service launcher imports this module to register the named operator's test session.
    unittest.main(module="accounts_smoke")
