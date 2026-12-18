"""Operator storage actions through a real Gateway, Control and a disposable PG15. Retain failed runs."""
import base64
import hashlib
import json
import secrets
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone

from accounts_smoke import call, postgres, provision_operator
from chat_chain_smoke import ROOT, service
from http_report_smoke import transfer
from runtime_catalog_fixture import control_connection
from billing_week_archive import billing_week_sql


ROOT_PATH = "/admin/v1/api/operations/storage"


class StorageManagement(unittest.TestCase):
    def test_actual_permissions_retention_late_replay_and_week_release(self):
        work = ROOT / "logs" / "storage-management" / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Storage operations artifacts:", work, flush=True)
        with ExitStack() as stack:
            config, instance, pg = stack.enter_context(postgres(retain_on_failure=work))
            def sql(statement):
                return pg("exec", instance, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                          "-d", "llm_gateway", "-c", statement)
            admin, internal, report = (secrets.token_urlsafe(36) for _ in range(3))
            control = stack.enter_context(service("control", dict(config, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,
                CONTROL_ACCOUNTS_SERVICE_TOKEN=internal, ZOOWAY_LOG_REPORT_TOKEN=report), work))
            gateway = stack.enter_context(service("gateway", dict(control_connection(control, internal),
                GATEWAY_PROTOCOL_MODE="remote", ZOOWAY_LOG_REPORT_TOKEN=report), work, real_catalog=True))
            def account(login, scopes):
                return provision_operator(control, admin, login, scopes)["sessionToken"]
            ops = account("storage-ops", ["operations"])
            finance = account("storage-finance", ["finance"])
            both = account("storage-owner", ["operations", "finance"])
            audit = account("storage-reader", ["audit"])
            overview = call(gateway, "GET", ROOT_PATH, ops)
            self.assertIn("availableDiskBytes", overview["preflight"])
            self.assertTrue(overview["weeks"])
            self.assertFalse(overview["elasticsearch"]["enabled"])
            for denied in (finance, audit):
                call(gateway, "GET", ROOT_PATH, denied, expect=403)
            self.check_days(control, gateway, report, ops, finance, overview, sql)
            self.check_weeks(gateway, ops, finance, both, sql)
            self.assertEqual("t", sql("""SELECT count(*) >= 3 FROM operator_audit
                WHERE route LIKE '%operations/storage%' AND http_status BETWEEN 200 AND 299 AND login='storage-owner'"""))

    def check_days(self, control, gateway, report, ops, finance, overview, sql):
        old = (datetime.now(timezone.utc) - timedelta(days=4)).replace(hour=12,minute=0,second=0,microsecond=0)
        rid, attempt = str(uuid.uuid4()), str(uuid.uuid4())
        event = dict(schemaVersion=2, service="protocol", event="sse_answer", requestId=rid, attemptId=attempt,
                     timestamp=old.isoformat(), eventIndex=0, piece=0, complete=True, body=base64.b64encode(b"old answer").decode())
        def send(label, row, stream="inference"):
            data = (json.dumps(row) + "\n").encode()
            path = f"/internal/observability/logs/{row['service']}/{label}/{stream}/" + hashlib.sha256(data).hexdigest()
            self.assertEqual((204, len(data)), transfer(control, "PUT", path, report, 0, data))
        def clean(family, day, expect=200, confirmed=True, token=ops):
            return call(gateway, "POST", ROOT_PATH + "/cleanup", token,
                        {"backend":"pg","family":family,"day":day,"confirm":confirmed}, expect=expect)
        send("initial-answer", event)
        def count():
            return sql(f"SELECT count(*) FROM report_inference_piece WHERE request_id='{rid}'")
        self.assertEqual("1", count())
        leaf = sql(f"SELECT tableoid::regclass FROM report_inference_piece WHERE request_id='{rid}'")
        day = next(row["day"] for row in overview["postgres"] if row["name"] == leaf)
        # Place an original received on the same historical day into its two physical leaves.
        identity = {field: str(uuid.uuid4()) for field in ("archiveId", "keyId", "teamId", "userId")}
        archive = dict(identity, service="gateway", event="archive_piece", kind="batch_upload", api="files",
                       requestId=rid, attemptId=attempt, schemaVersion=2, timestamp=old.isoformat(),
                       contentType="application/octet-stream", filename="source.jsonl", piece=0, complete=True,
                       body=base64.b64encode(b"retain this original").decode())
        send("original", archive)
        archive_id = identity["archiveId"]
        sql(f"""BEGIN;
            UPDATE report_archive SET create_time='{old.isoformat()}' WHERE id='{archive_id}';
            UPDATE report_archive_piece SET archived_at='{old.isoformat()}' WHERE archive_id='{archive_id}';
            COMMIT""")
        clean("inference", day, expect=403, token=finance)
        clean("inference", day, expect=400, confirmed=False)
        self.assertEqual("1", count())
        removed = clean("inference", day)
        self.assertEqual([leaf], [row["name"] for row in removed["objects"]])
        self.assertGreater(removed["releasedBytes"], 0)
        self.assertEqual("0", count())
        self.assertEqual(hashlib.sha256(b"retain this original").hexdigest(),
                         sql(f"SELECT encode(digest,'hex') FROM report_archive_piece WHERE archive_id='{archive_id}'"))
        send("late-answer", event)
        send("replayed-answer", event)
        self.assertEqual("1", count())
        archived = clean("archive", day)
        self.assertEqual(2, len(archived["objects"]))
        self.assertEqual("0|0", sql(f"""SELECT (SELECT count(*) FROM report_archive WHERE id='{archive_id}'),
              (SELECT count(*) FROM report_archive_piece WHERE archive_id='{archive_id}')"""))
        send("late-original", archive)
        send("replayed-original", archive)
        self.assertEqual("1|1", sql(f"""SELECT (SELECT count(*) FROM report_archive WHERE id='{archive_id}'),
              (SELECT count(*) FROM report_archive_piece WHERE archive_id='{archive_id}')"""))
        today = sql("SELECT (now() AT TIME ZONE 'UTC')::date")
        clean("audit", today, expect=409)
        evidence_day = sql("SELECT (now() AT TIME ZONE 'UTC')::date-1")
        self.assertIn("保留期", clean("billing-evidence", evidence_day, expect=409)["message"])
        call(gateway, "POST", ROOT_PATH+"/cleanup", ops, {"backend":"pg","family":"inference",
             "day":day,"before":today,"confirm":True}, expect=400)

    def check_weeks(self, gateway, ops, finance, both, sql):
        today = datetime.now(timezone.utc).date()
        week = (today - timedelta(days=today.weekday()+70)).isoformat()
        sql(billing_week_sql("prepare", week))
        url = ROOT_PATH + "/weeks/" + week
        for token in (ops, finance):
            call(gateway, "POST", url+"/precheck", token, {}, expect=403)
        self.assertTrue(call(gateway, "POST", url+"/precheck", both, {})["check"]["eligible"])
        unsupported = call(gateway, "POST", url+"/repack", both, {"acknowledgeExtraDisk":True}, expect=409)
        self.assertIn("pg_repack", unsupported["message"])
        call(gateway, "POST", url+"/drop-detached", both, {"backupConfirmed":True}, expect=409)
        sql(f"""INSERT INTO billing_request(ledger_week,request_id,first_seen_at,hold_state)
                VALUES ('{week}','storage-held','{week}','held')""")
        # A previously successful precheck is advisory. A new hold must block the actual transaction.
        self.assertIn("week", call(gateway, "POST", url+"/archive", both, {"confirm":True}, expect=409)["message"])
        sql("UPDATE billing_request SET hold_state='released',sale_status='not_billable' WHERE request_id='storage-held'")
        archived = call(gateway, "POST", url+"/archive", both, {"confirm":True})
        self.assertEqual(("detached", 0), (archived["state"], archived["releasedBytes"]))
        call(gateway, "POST", url+"/drop-detached", both, {"backupConfirmed":False}, expect=400)
        removed = call(gateway, "POST", url+"/drop-detached", both, {"backupConfirmed":True})
        self.assertEqual(4, len(removed["removed"]))
        self.assertGreater(removed["releasedBytes"], 0)
        self.assertEqual(0, call(gateway, "POST", url+"/drop-detached", both, {"backupConfirmed":True})["releasedBytes"])


if __name__ == "__main__":
    unittest.main()
