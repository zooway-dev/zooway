"""Exercise the operator's actual week commands against a dedicated initialized PostgreSQL database."""
from datetime import date, datetime, timedelta, timezone
import json
import uuid
from decimal import Decimal
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from billing_week import billing_week_sql


def verify(sql, rejected, credit_view=None, cold_report=None):
    today = date.fromisoformat(sql("SELECT (now() AT TIME ZONE 'UTC')::date"))
    start = today-timedelta(days=today.weekday()+56)
    week = start.isoformat()
    team = str(uuid.uuid4())
    rid = "opaque-source-" + team
    held = "open-" + team
    prepaid = "prepaid-" + team
    sql(billing_week_sql("prepare", week))
    # A writer cannot bypass cross-week uniqueness by naming a different partition for a canonical UUIDv7.
    next_week = start+timedelta(days=7)
    sql(billing_week_sql("prepare",next_week.isoformat()))
    stamp = int(datetime.combine(start,datetime.min.time(),tzinfo=timezone.utc).timestamp())*1000
    v7 = str(uuid.UUID(int=(stamp<<80) | (7<<76) | (2<<62) | 12))
    assert sql(f"SELECT billing_uuid_week('{v7}')") == start.isoformat()
    rejected(f"""INSERT INTO billing_request(ledger_week,request_id,first_seen_at)
        VALUES ('{next_week}','{v7}',now())""","billing_request_identity_week")
    def insert_lease(lease, bucket):
        return f"""INSERT INTO billing_prepaid_lease(id,ledger_week,team_id,holder,currency,
            public_model,api,endpoints,max_input,max_output,per_request,amount,quote_at,valid_until,recover_at)
            VALUES ('{lease}','{bucket}','{team}','pod-a','CNY','chat','openai-chat',ARRAY['A'],1000,10,
            0.01,1,'{start}','{start}'::date+interval '60 seconds','{start}'::date+interval '10 minutes')"""
    rejected(insert_lease(v7, next_week), "prepaid_lease_identity_week")
    rejected(insert_lease(uuid.uuid4(), start), "prepaid_lease_identity_week")
    sql(insert_lease(v7, start))
    leaf = f"billing_prepaid_lease_w_{start:%Y%m%d}"
    for tail in ("", " FOR UPDATE"):
        explained = sql(f"""BEGIN; SET LOCAL plan_cache_mode='force_generic_plan';
            PREPARE lookup(uuid) AS SELECT id FROM billing_prepaid_lease
            WHERE ledger_week=billing_uuid_week($1::text) AND id=$1{tail};
            EXPLAIN (ANALYZE, FORMAT JSON) EXECUTE lookup('{v7}'); ROLLBACK""")
        plan = json.loads(explained)[0]["Plan"]
        queue, visited = [plan], []
        while queue:
            node = queue.pop()
            if "Relation Name" in node and node["Actual Loops"]:
                visited.append(node["Relation Name"])
            queue.extend(node.get("Plans", []))
        assert visited == [leaf], (visited, plan)
    sql(f"""BEGIN;
        INSERT INTO account_team(id,name,billing_mode,credit_currency,credit_limit) VALUES ('{team}','cold-test','POSTPAID','CNY',100);
        INSERT INTO billing_wallet(team_id,currency) VALUES ('{team}','CNY');
        INSERT INTO billing_credit_receipt(team_id,reference,currency,amount,reason,operator_id)
            VALUES ('{team}','{uuid.uuid4()}','CNY',2,'already collected','{uuid.uuid4()}');
        INSERT INTO billing_request(ledger_week,request_id,first_seen_at,team_id,sale_status,sale_currency,sale_amount)
            VALUES ('{start}','{rid}','{start}','{team}','priced','CNY',12.123456789012345678901),
                   ('{start}','{prepaid}','{start}','{team}','priced','CNY',19);
        INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,request_id,amount)
            VALUES ('{start}','{team}','sale','{prepaid}','{prepaid}',-19);
        INSERT INTO billing_request(ledger_week,request_id,first_seen_at,hold_state)
            VALUES ('{start}','{held}','{start}','held');
        INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,purchase_status)
            VALUES ('{start}','{rid}','one','awaiting_usage','awaiting_usage');
        COMMIT""")
    rejected(billing_week_sql("archive", week), "unresolved sale")
    sql(f"UPDATE billing_request SET hold_state='released',sale_status='not_billable' WHERE request_id='{held}'")
    rejected(billing_week_sql("archive", week), "unresolved supplier")
    sql(f"UPDATE billing_attempt SET purchase_status='priced',purchase_amount=1,usage_status='consistent' WHERE request_id='{rid}'")
    rejected(billing_week_sql("archive", week), "unreconciled prepaid lease")
    sql(f"UPDATE billing_prepaid_lease SET returned=amount,released=amount WHERE ledger_week='{start}' AND id='{v7}'")
    def same_credit():
        if credit_view:
            assert Decimal(credit_view(team)) == Decimal("10.123456789012345678901")
    same_credit()
    for _ in range(2):
        sql(billing_week_sql("archive", week))
        assert sql(f"SELECT count(*) FROM billing_request WHERE request_id='{rid}'") == "0"
        assert sql(f"SELECT count(*) FROM billing_prepaid_lease WHERE ledger_week='{start}' AND id='{v7}'") == "0"
        assert sql(f"SELECT cardinality(archived_relids),archived_counts[4] FROM billing_ledger_week WHERE ledger_week='{start}'") == "4|1"
        assert sql(f"SELECT amount FROM billing_archived_receivable WHERE team_id='{team}' AND NOT deleted") == "12.123456789012345678901"
        same_credit()
        if cold_report:
            cold_report(week,v7)
        rejected(billing_week_sql("prepare",week), "use restore")
        sql(billing_week_sql("restore", week))
        # The old-week wallet debit used its real posting day. Restoring an older backup rebuilds this lookup.
        assert sql(f"SELECT DATE '{today}'=ANY(history_extra_days) FROM billing_ledger_week WHERE ledger_week='{start}'")=="t"
        assert sql(f"SELECT count(*) FROM billing_request WHERE request_id='{rid}'") == "1"
        assert sql(f"SELECT amount,returned,released FROM billing_prepaid_lease WHERE ledger_week='{start}' AND id='{v7}'") == "1|1|1"
        assert sql(f"SELECT count(*) FROM billing_archived_receivable WHERE team_id='{team}' AND NOT deleted") == "0"
        same_credit()
    return week


if __name__ == "__main__":
    import argparse
    import http.client
    from contextlib import closing
    import secrets
    import subprocess
    import os
    from urllib.parse import urlparse
    import chat_chain_smoke
    from accounts_smoke import call
    from postgres_bench_storage import native_database

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg-bin", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, help="Built service modules")
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    root = args.output_dir.resolve()
    root.mkdir(parents=True, exist_ok=False)
    if args.artifacts:
        chat_chain_smoke.ROOT = args.artifacts.resolve()
    with native_database(root, args.pg_bin.resolve()) as (db, query, _):
        admin = secrets.token_urlsafe(32)
        token = secrets.token_urlsafe(32)
        settings = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                        CONTROL_CATALOG_SERVICE_TOKEN=token, ZOOWAY_LOG_DIR=str(root/"logs"))
        with chat_chain_smoke.service("control",settings,root,real_catalog=True) as port:
            def reject(statement, reason):
                url = urlparse(db["CONTROL_ACCOUNTS_JDBC_URL"].removeprefix("jdbc:"))
                command = [str(args.pg_bin/"psql"),"-XqAt","-v","ON_ERROR_STOP=1","-h",url.hostname,"-p",str(url.port),
                           "-U",db["CONTROL_ACCOUNTS_DB_USER"],"-d",url.path.lstrip("/")]
                conn_env = dict(os.environ,PGPASSWORD=db["CONTROL_ACCOUNTS_DB_PASSWORD"],LC_ALL="C")
                result = subprocess.run(command,input=statement,text=True,capture_output=True,env=conn_env,timeout=30)
                assert result.returncode and reason in result.stderr, result.stderr
            readings = []
            def read_credit(team):
                value = call(port,"GET","/admin/billing/wallets/"+team,admin)["creditUsed"]
                readings.append(value)
                return value
            def cold_report(week, rid):
                with closing(http.client.HTTPConnection("127.0.0.1",port,timeout=12)) as conn:
                    path = "/internal/observability/logs/protocol/week-replay/billing/"+"b"*64
                    auth = {"Authorization":"Bearer "+token}
                    receipt = dict(schemaVersion=2,event="attempt_started",service="protocol",requestId=rid,
                                   attemptId="one",timestamp=datetime.now(timezone.utc).isoformat())
                    conn.request("PUT",path,(json.dumps(receipt)+"\n").encode(),
                                 {**auth,"Upload-Offset":"0","Content-Type":"application/octet-stream","Accept":"application/problem+json"})
                    response = conn.getresponse()
                    failure = json.load(response)
                    assert response.status == 503 and failure["code"]=="BILLING_WEEK_ARCHIVED" and week in failure["detail"], failure
                    conn.request("HEAD",path,headers=auth)
                    cursor = conn.getresponse()
                    assert cursor.status == 404
                    cursor.read()
            week = verify(query,reject,read_credit,cold_report)
            result = dict(week=week,actualOutstanding=readings)
            (root/"result.json").write_text(json.dumps(result,indent=2)+"\n")
            print(json.dumps(result))
