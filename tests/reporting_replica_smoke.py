"""Exercise the admin reports with a real PostgreSQL streaming standby and paused WAL replay."""
import http.client
import json
import secrets
import time
import uuid
from contextlib import ExitStack, closing, contextmanager
from pathlib import Path

from accounts_smoke import call, history_url, fixture_session, postgres, provision_operator, raw_call
from chat_chain_smoke import HOST, service
from control_modes_smoke import unused_port
from local_mode_smoke import wait_for
from page_api import page_reply


def sql(docker, container, statement):
    return docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                  "-d", "llm_gateway", "-c", statement)


def team_auditor(port, admin):
    credentials = {"login": "team-auditor", "password": secrets.token_urlsafe(24)}
    user = call(port, "POST", "/admin/accounts/users", admin, credentials, expect=201)["id"]
    team = call(port, "POST", "/admin/accounts/teams", admin, {"name": "replica-audit"}, expect=201)["id"]
    member = f"/admin/accounts/teams/{team}/members/{user}"
    call(port, "PUT", member, admin, {"teamAdmin": True}, expect=204)
    session = call(port, "POST", "/portal/v1/api/account/login", body=credentials)["sessionToken"]
    records = history_url(f"/portal/v1/api/account/teams/{team}/audit-logs?action=team.member_role_updated")
    audit = history_url(f"/admin/v1/api/accounts/operator-audit?targetId={user}&action=team.member_role_updated")
    return member, session, records, audit


@contextmanager
def standby(docker, primary, root):
    address = docker("inspect", "-f", "{{.NetworkSettings.Networks.bridge.IPAddress}}", primary)
    docker("exec", "-u", "postgres", primary, "sh", "-ec",
           """echo 'host replication postgres samenet scram-sha-256' >> "$PGDATA/pg_hba.conf" """)
    sql(docker, primary, "SELECT pg_reload_conf()")
    port = unused_port()
    replica = docker("run", "-d", "-p", f"127.0.0.1:{port}:5432", "-e", "POSTGRES_PASSWORD",
                     "--user", "postgres", "--entrypoint", "sh", "postgres:15-alpine", "-ec",
                     'export PGPASSWORD="$POSTGRES_PASSWORD"; dir=/tmp/report-standby; '
                     'if [ ! -s "$dir/PG_VERSION" ]; then pg_basebackup -h "$1" -U postgres -D "$dir" -R -X stream -c fast; fi; '
                     'exec postgres -D "$dir" -c listen_addresses=*', "standby", address)
    try:
        wait_for(lambda: sql(docker, primary, "SELECT count(*) FROM pg_stat_replication WHERE state='streaming'"),
                 lambda value: value == "1", "standby startup", timeout=45)
        # pg_basebackup can already be streaming WAL while the new standby still has no SQL listener.
        wait_for(lambda: docker("exec", replica, "sh", "-c", "pg_isready -q -U postgres -d llm_gateway && echo ready || echo waiting"),
                 lambda value: value == "ready", "standby accepting SQL", timeout=45)
        assert sql(docker, replica, "SELECT pg_is_in_recovery()") == "t"
        yield replica, port
    except BaseException:
        (root / "standby-container.txt").write_text(replica + "\n", encoding="utf-8")
        raise
    else:
        docker("rm", "-f", "-v", replica)


def run():
    root = Path(__file__).resolve().parents[1] / "logs" / "reporting-replica" / uuid.uuid4().hex[:12]
    root.mkdir(parents=True)
    print("Report regression:", root, flush=True)
    with ExitStack() as stack:
        env, primary, docker = stack.enter_context(postgres(retain_on_failure=root))
        password = secrets.token_urlsafe(32)
        sql(docker, primary, f"CREATE ROLE report_reader LOGIN PASSWORD '{password}'")
        sql(docker, primary, "ALTER DEFAULT PRIVILEGES GRANT SELECT ON TABLES TO report_reader")
        replica, port = stack.enter_context(standby(docker, primary, root))
        admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        cfg = {**env, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": token,
               "CONTROL_CATALOG_SERVICE_TOKEN": token, "CONTROL_READ_REPLICA_JDBC_URL": f"jdbc:postgresql://{HOST}:{port}/llm_gateway",
               "CONTROL_READ_REPLICA_DB_USER": "report_reader", "CONTROL_READ_REPLICA_DB_PASSWORD": password,
               "CONTROL_READ_REPLICA_CONNECTION_TIMEOUT": "500ms", "CONTROL_READ_REPLICA_MAX_POOL_SIZE": "2"}
        ports = []
        for module in ("control", "gateway"):
            folder = root / module
            folder.mkdir()
            ports.append(stack.enter_context(service(module, dict(cfg, GATEWAY_CONTROL_EMBEDDED_PORT=str(unused_port())),
                                                     folder, real_catalog=True)))
        admin_api = "/admin/v1/api"
        bills = history_url(admin_api + "/billing/requests")
        member, session, team_audit, operator_audit = team_auditor(ports[0], admin)
        lsn = sql(docker, primary, "SELECT pg_current_wal_lsn()")
        wait_for(lambda: sql(docker, replica, f"SELECT pg_last_wal_replay_lsn()>='{lsn}'::pg_lsn"),
                 lambda v: v == "t", "standby migrations and roles")
        for p in ports:
            for path in ("/analytics/overview?range=15m", "/analytics/cost", "/cluster/nodes", "/dashboard/summary"):
                call(p, "GET", admin_api + path, admin)
        sql(docker, replica, "SELECT pg_wal_replay_pause()")
        wait_for(lambda: sql(docker, replica, "SELECT pg_get_wal_replay_pause_state()"), lambda v: v == "paused", "replay pause")
        call(ports[0], "PUT", member, admin, {"teamAdmin": True}, expect=204)
        for p in ports:
            assert call(p, "GET", team_audit, session)["total"] == 1
            assert len(call(p, "GET", operator_audit, admin)) == 1
        call(ports[0], "PUT", member, admin, {"teamAdmin": False}, expect=204)
        new_team = call(ports[0], "POST", admin_api + "/accounts/teams", admin, {"name": "new cost center"}, expect=201)["id"]
        org_cost = admin_api + "/analytics/cost?orgTeamId=" + new_team
        for p in ports:
            call(p, "GET", team_audit, session, expect=403)
            call(p, "GET", org_cost, admin, expect=404)
        rid = str(uuid.uuid4())
        # Non-UUIDv7 requests get their week reference in the same transaction as the ledger row.
        sql(docker, primary, f"""WITH bill AS (
                INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,sale_status,sale_currency,sale_amount)
                VALUES ('{rid}',now(),now(),'{new_team}','priced','CNY',1.25) RETURNING request_id,ledger_week)
            INSERT INTO billing_reference_week(kind,reference,ledger_week) SELECT 'request',request_id,ledger_week FROM bill""")
        # A current-tree read would now attribute this bill to the renamed department.
        call(ports[0], "POST", admin_api + "/accounts/org/import?dryRun=false", admin,
             {"items": [{"type": "team", "teamId": new_team, "name": "renamed cost center"}]})
        changed = sql(docker, primary, "SELECT pg_current_wal_lsn()")
        def listed(p):
            return [r["requestId"] for r in call(p, "GET", bills, admin)["items"]]
        for p in ports:
            assert rid not in listed(p)
            assert call(p, "GET", admin_api + "/billing/requests/" + rid, admin)["request_id"] == rid
        operator = provision_operator(ports[0], admin, "report-auditor", ["audit", "finance"])["sessionToken"]
        raw_call(ports[1], "GET", bills, operator)
        uid = raw_call(ports[0], "GET", admin_api + "/auth/session", operator)["userId"]
        call(ports[0], "PUT", f"{admin_api}/accounts/operators/{uid}/status", admin, {"enabled": False}, expect=204)
        raw_call(ports[1], "GET", bills, operator, expect=401)
        sql(docker, replica, "SELECT pg_wal_replay_resume()")
        wait_for(lambda: sql(docker, replica, f"SELECT pg_last_wal_replay_lsn()>='{changed}'::pg_lsn"),
                 lambda value: value == "t", "standby has replayed the organization change")
        assert sql(docker, replica, f"SELECT name FROM account_team WHERE id='{new_team}'") == "renamed cost center"
        for p in ports:
            wait_for(lambda: listed(p), lambda ids: rid in ids, "visible after WAL replay")
            assert len(call(p, "GET", operator_audit, admin)) == 3
            scope = call(p, "GET", org_cost, admin)
            assert (scope["orgTeamId"], scope["orgAttribution"]) == (new_team, "historical")
            allocation, = scope["byTeam"]
            assert (allocation["id"], allocation["name"], allocation["orgAttribution"]) == (new_team, "new cost center", "historical")
            assert allocation["orgVersionId"] and allocation["revenue"] == "1.25"
        docker("stop", "--time", "3", replica)
        for p in ports:
            started = time.monotonic()
            result = call(p, "GET", bills, admin, expect=503)
            assert "reporting" in result["message"] and time.monotonic() - started < 5, result
            assert call(p, "GET", admin_api + "/billing/requests/" + rid, admin)["request_id"] == rid
            raw_call(p, "GET", bills, expect=401)
        docker("start", replica)
        wait_for(lambda: sql(docker, primary, "SELECT count(*) FROM pg_stat_replication WHERE state='streaming'"),
                 lambda value: value == "1", "standby reconnect", timeout=30)
        def recovered(p):
            with closing(http.client.HTTPConnection(HOST, p, timeout=5)) as conn:
                conn.request("GET", bills, headers={"Authorization": "Bearer " + fixture_session(admin)})
                with conn.getresponse() as response:
                    body = page_reply(response, response.read())
                    if body["code"] == 503:
                        return False
                    assert body["code"] == 200, body["message"]
                    return any(r["requestId"] == rid for r in body["data"]["items"])
        for p in ports:
            wait_for(lambda: recovered(p), bool, "report pool reconnect", timeout=15)
        print("Standalone and embedded reports passed paused replay, team revocation, catch-up, outage and recovery.")


if __name__ == "__main__":
    run()
