"""Deployment writer fencing and recovery over HTTP. Requires a private native PG 15 and packaged JARs."""
import hashlib
import json
import os
import secrets
import sys
import tempfile
import time
import unittest
import uuid
from contextlib import ExitStack
from decimal import Decimal
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

from accounts_smoke import fixture_operator, wait_for_model_key
from billing_latency_smoke import MODEL, chat, configure
from chat_chain_smoke import HOST, fake_deepseek, service
from control_modes_smoke import unused_port
from local_mode_smoke import wait_for
from postgres_bench_storage import native_database


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from postgres_migrations import migration_sql


def read(port, path, token=None, timeout=2):
    headers = {"Authorization": "Bearer " + token} if token else {}
    try:
        with urlopen(Request(f"http://{HOST}:{port}{path}", headers=headers), timeout=timeout) as response:
            return response.status, response.read()
    except HTTPError as error:
        return error.code, error.read()
    except (OSError, URLError):
        return 0, b""


class SlotSmoke(unittest.TestCase):
    def setUp(self):
        stack = self.stack = ExitStack()
        self.addCleanup(stack.close)
        self.root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.db, self.sql, _ = stack.enter_context(native_database(self.root, Path(os.environ["CAPTURE_TEST_PG_BIN"])))

    def test_two_empty_databases(self):
        snapshots = []
        for db in ("slot_empty_a", "slot_empty_b"):
            self.sql("CREATE DATABASE " + db, "postgres")
            self.sql(migration_sql(ROOT), db)
            def query(sql):
                return self.sql(sql, db)
            cols = query("""SELECT table_name,column_name,is_nullable,data_type,column_default FROM information_schema.columns
                WHERE table_schema='public' AND table_name IN (SELECT table_name FROM information_schema.tables
                WHERE table_schema='public' AND table_type='BASE TABLE') ORDER BY table_name,ordinal_position""")
            indices = query("SELECT indexdef FROM pg_indexes WHERE schemaname='public' ORDER BY indexname")
            seqs = query("SELECT sequencename FROM pg_sequences WHERE schemaname='public' ORDER BY sequencename").splitlines()
            values = [query("SELECT last_value,is_called FROM " + seq) for seq in seqs]
            self.assertTrue(seqs and all(v == "1|f" for v in values))
            nullable = [line.split("|")[:2] for line in cols.splitlines() if "|YES|" in line]
            self.assertEqual([], nullable)
            self.assertIn("runtime_node_slot_active_boot", indices)
            self.assertIn("holder_epoch|NO|bigint|0", cols)
            self.assertEqual("128|0", query("INSERT INTO runtime_node_slot_pool(scope,role) VALUES ('test','gateway') RETURNING slot_count,next_slot"))
            snapshots.append((cols, indices, values))
        self.assertEqual(*snapshots)
        print(f"fresh schema: {len({r.split('|')[0] for r in cols.splitlines()})} tables, {len(cols.splitlines())} non-null columns, {len(seqs)} untouched sequences, identical definitions")

    def node(self, stack, module, name, settings, **extra):
        work = self.root / name
        work.mkdir()
        config = dict(settings, **extra, POD_UID=name, ZOOWAY_INSTANCE_ID=name, ZOOWAY_LOG_DIR=str(work/"spool"))
        return stack.enter_context(service(module, config, work, real_catalog=True, controlled_shutdown=True))

    def ready(self, port):
        try:
            wait_for(lambda: read(port,"/readyz")[0], lambda s: s == 200, "slot ready", timeout=60)
        except AssertionError:
            for log in self.root.glob("*/*.log"):
                print(log.parent.name, "\n".join(line for line in log.read_text(errors="replace").splitlines()
                                                  if "slot_" in line or "Exception" in line)[-1200:])
            raise

    def test_crash_late_write_and_database_outage(self):
        upstream = self.stack.enter_context(fake_deepseek())
        upstream.stream.allow_usage.set()
        token, admin = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        mount = self.root/"billing"
        mount.mkdir()
        config = dict(self.db, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
                      ZOOWAY_LOG_REPORT_TOKEN=token, DEEPSEEK_API_KEY=secrets.token_urlsafe(32),
                      CONTROL_CATALOG_REFRESH_INTERVAL="1s", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="1s",
                      ZOOWAY_SLOT_TTL="8s", ZOOWAY_SLOT_RENEW_INTERVAL="500ms",
                      ZOOWAY_SLOT_GRACE="45s", ZOOWAY_SLOT_AUDIT_INTERVAL="1s",
                      ZOOWAY_STORAGE_MODE="nfs-slot", ZOOWAY_SLOT_SCOPE="east",
                      ZOOWAY_NFS_BILLING_DIR=str(mount), ZOOWAY_LOG_REPORT_BILLING_SHARDS="1",
                      ZOOWAY_METRICS_TOKEN=token, ZOOWAY_NODE_SAMPLE_INTERVAL="1s",
                      JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx384m")
        # Provision the published route through a real embedded Control, before other instances join.
        ctl = unused_port()
        with ExitStack() as setup:
            gateway, setup_process = self.node(setup,"gateway","setup",config,GATEWAY_CONTROL_EMBEDDED_PORT=str(ctl),
                                   **{"SPRING_APPLICATION_JSON": json.dumps({"control.accounts.admin-token": admin})})
            self.ready(gateway)
            fixture_operator(ctl,admin)
            team, key = configure(ctl,upstream,admin)
            wait_for_model_key(gateway,key,[MODEL])
            drained_request = chat(gateway,key,True)[0]
            setup_process.stdin.close()
            self.assertEqual(0,setup_process.wait(timeout=65))
        row = "scope='east' AND role='gateway'"
        self.assertEqual("clean",self.sql(f"SELECT state FROM runtime_node_slot WHERE {row} AND slot_id=0"))
        self.assertEqual("1",self.sql(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id='{drained_request}' AND kind='sale'"))
        self.assertEqual(Decimal(0),Decimal(self.sql(f"SELECT reserved FROM billing_wallet WHERE team_id='{team}'")))
        self.assertEqual("t", self.sql(f"SELECT retired FROM runtime_node_slot_archive WHERE {row} AND slot_id=0"))
        self.sql(f"UPDATE runtime_node_slot_pool SET next_slot=16 WHERE {row}")
        self.sql(f"UPDATE runtime_node_slot SET writer_epoch=41 WHERE {row} AND slot_id=17")
        ctrl, _ = self.node(self.stack,"control","ctrl",config,CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        origin = f"http://{HOST}:{ctrl}"
        signal = self.root/"termination-probe"
        signal.mkdir()  # An unreadable confirmation exercises automatic grace even when the optional probe fails.
        env = dict(config, CONTROL_BASE_URL=origin, GATEWAY_CONTROL_BASE_URL=origin, GATEWAY_CONTROL_MODE="remote",
                   SPRING_MAIN_SOURCES="org.zooway.smoke.TerminatedPodFixture", TEST_TERMINATED_POD_FILE=str(signal))
        a, proc_a = self.node(self.stack,"gateway","node16",env)
        self.ready(a)
        b, process = self.node(self.stack,"gateway","node17",env,ZOOWAY_LOG_REPORT_INTERVAL="1h")
        self.ready(b)
        wait_for_model_key(b,key,[MODEL])
        labels = 'zooway_slot_writer_epoch{scope="east",role="gateway",slot="17"}'
        self.assertIn(labels+" 42",read(b,"/internal/metrics",token)[1].decode())
        samples = " FROM runtime_node_sample WHERE data->>\'instance\'=\'nfs.east.gateway.17\' AND module=\'gateway\'"
        wait_for(lambda: self.sql("SELECT count(*)"+samples),lambda n: int(n)>0,"writer 42 node sample")
        rid = chat(b,key,True)[0]
        writer = self.sql(f"SELECT holder_boot_id FROM runtime_node_slot WHERE {row} AND slot_id=17")
        previous = mount/"gateway/slot-17/epoch-42"
        active = previous/"billing-0.jsonl"
        wait_for(lambda: active.read_bytes(), lambda data: b"request_outcome" in data, "billing fs flush")
        process.kill()
        process.wait(timeout=10)
        full = active.read_bytes().splitlines(keepends=True)
        sealed = previous/f"billing-0.{uuid.uuid4()}.jsonl"
        prefix = [line for line in full if json.loads(line)["event"] != "request_outcome"]
        tail = [line for line in full if json.loads(line)["event"] == "request_outcome"]
        self.assertTrue(prefix and tail)
        sealed.write_bytes(b"".join(prefix))
        active.write_bytes(b"".join(tail) + tail[0][:12])
        c, proc_c = self.node(self.stack,"gateway","node18",env)
        self.ready(c)
        self.assertEqual("18", self.sql(f"SELECT slot_id FROM runtime_node_slot WHERE {row} AND holder_pod_uid='node18'"))
        old = "nfs.east.gateway.17.42"
        wait_for(lambda: self.sql(f"SELECT count(*) FROM report_source WHERE instance='{old}' AND confirmed_offset>0"),
                 lambda n: n == "1", "sealed bytes before grace", timeout=25)
        def recovery():
            return self.sql(f"""SELECT expired_at,recovery_epoch,recovery_boot_id FROM runtime_node_slot
                WHERE {row} AND slot_id=17 AND state='recovering'""")
        anchor, generation, holder = recovery().split("|")
        first = self.sql(f"SELECT slot_id FROM runtime_node_slot WHERE {row} AND holder_boot_id='{uuid.UUID(holder)}'")
        first_process = {"16":proc_a,"18":proc_c}[first]
        first_process.kill()
        first_process.wait(timeout=8)
        takeover = wait_for(recovery,lambda s: s and s.split("|")[2] != holder,"second recovery owner",timeout=18)
        self.assertEqual(anchor,takeover.split("|")[0])
        self.assertEqual(int(generation)+1,int(takeover.split("|")[1]))
        wait_for(lambda: self.sql(f"SELECT state FROM runtime_node_slot WHERE {row} AND slot_id=17"),
                 lambda s: s == "clean", "automatic cleanup", timeout=55)
        def money():
            return self.sql(f"""SELECT (SELECT count(*) FROM billing_wallet_entry WHERE request_id='{rid}' AND kind='sale'),
                (SELECT count(*) FROM billing_evidence WHERE request_id='{rid}'),reserved,
                (SELECT sum(amount) FROM billing_wallet_entry WHERE request_id='{rid}' AND kind='sale')
                FROM billing_wallet WHERE team_id='{team}'""")
        count, evidence, reserve, amount = money().split("|")
        self.assertEqual((count,evidence,Decimal(reserve),Decimal(amount)),("1","3",Decimal(0),Decimal("-.000168")))
        digest = hashlib.sha256(active.read_bytes()).hexdigest()
        self.assertEqual(digest,self.sql(f"SELECT f->>'sha256' FROM runtime_node_slot_archive CROSS JOIN jsonb_array_elements(fragments) f WHERE {row} AND slot_id=17"))
        self.assertEqual(active.read_bytes(),(mount/".retained/gateway/slot-17/epoch-42"/digest).read_bytes())
        self.assertTrue(previous.is_symlink())
        self.assertFalse(list(mount.rglob(".llm-writers.lock")))
        self.sql(f"UPDATE runtime_node_slot_pool SET next_slot=17 WHERE {row}")
        d, dproc = self.node(self.stack,"gateway","next17",env)
        self.ready(d)
        fresh = mount/"gateway/slot-17/epoch-43/billing-0.jsonl"
        before = fresh.read_bytes()
        segment_url = f"{origin}/internal/observability/logs/gateway/{old}/billing/{self.segment(tail[0])}"
        for method, fence in (("HEAD",None),("HEAD","writer:0:"+writer),("PUT",f"recovery:{generation}:{holder}")):
            headers = {"Authorization":"Bearer "+token,"Upload-Observed-Length":"1024","Upload-Offset":"0",
                       "Content-Type":"application/octet-stream"}
            if fence:
                headers["X-Report-Slot"] = fence
            req = Request(segment_url, data=b"{}\n" if method == "PUT" else None, headers=headers, method=method)
            with self.assertRaises(HTTPError) as denied:
                urlopen(req,timeout=3)
            self.assertEqual(403,denied.exception.code)
        with active.open("ab") as file:
            file.write(tail[0][12:])
        wait_for(lambda: self.sql(f"SELECT max(confirmed_offset) FROM report_source WHERE instance='{old}' AND segment="
                                  f"'{self.segment(tail[0])}'"), lambda n: n == str(active.stat().st_size), "late audit receipt", timeout=20)
        self.assertEqual(before,fresh.read_bytes())
        self.assertEqual("|".join((count,evidence,reserve,amount)),money())
        reports = "\n".join(path.read_text(errors="replace") for path in self.root.glob("*/gateway.log"))
        self.assertIn("slot_tail_fragment instance="+old,reports)
        self.assertIn("slot_late_write instance="+old,reports)
        self.assertIn("slot_termination_probe_unavailable",reports)
        signal.rmdir()
        signal.write_text("node17")
        wait_for(lambda: active.exists(),lambda present: not present,"final old tail removal after confirmed UID",timeout=20)
        self.assertEqual(before,fresh.read_bytes())
        metrics = read(d,"/internal/metrics",token)[1].decode()
        self.assertIn(labels+" 43",metrics)
        wait_for(lambda: self.sql("SELECT count(DISTINCT boot_id),count(DISTINCT data->\'netty\'->>\'writerEpoch\')"+samples),
                 lambda v: v == "1|2","one stable sample series across two writer epochs")
        self.assertNotIn("next17",next(line for line in metrics.splitlines() if line.startswith("zooway_slot_writer_epoch{")))
        # Disable connections only to this private throwaway database, including the running Control's pool.
        self.sql("ALTER DATABASE llm_gateway ALLOW_CONNECTIONS false", "postgres")
        self.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname='llm_gateway'", "postgres")
        try:
            wait_for(lambda: read(d,"/readyz")[0],lambda s: s in (0,503),"PG outage closes readiness",timeout=15)
            self.assertIn(read(d,"/gateway/v1/models")[0],(0,503))
            wait_for(lambda: (self.root/"next17/gateway.log").read_text(errors="replace"),
                     lambda s: "slot_lease_lost" in s,"monotonic fuse",timeout=20)
            # The test launcher waits on stdin even after Spring has closed its context.
            dproc.stdin.close()
            dproc.wait(timeout=45)
        finally:
            self.sql("ALTER DATABASE llm_gateway ALLOW_CONNECTIONS true", "postgres")
        print("slots 16/17/18, epoch 42 -> 43, billed once, 3 receipts, zero frozen, late bytes isolated, PG outage drained")

    def test_single_slot_unready_protocol_recovers_on_exact_termination_signal(self):
        token = secrets.token_urlsafe(32)
        mount = self.root/"shared"
        mount.mkdir()
        signal = self.root/"confirmed-pod"
        config = dict(self.db, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
                      ZOOWAY_LOG_REPORT_TOKEN=token, ZOOWAY_SLOT_COUNT="1", ZOOWAY_SLOT_GRACE="1h",
                      JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx384m")
        admin = secrets.token_urlsafe(32)
        ctrl, _ = self.node(self.stack,"control","control",config,CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        origin = f"http://{HOST}:{ctrl}"
        body = {"pool":{"scope":"one","role":"protocol"},"boot":str(uuid.uuid4()),"podUid":"original"}
        req = Request(origin+"/internal/observability/slots/acquire",json.dumps(body).encode(),
                      {"Authorization":"Bearer "+token,"Content-Type":"application/json"})
        with urlopen(req,timeout=5) as response:
            self.assertEqual(1,json.load(response)["epoch"])
        old = mount/"protocol/slot-0/epoch-1"
        old.mkdir(parents=True)
        (old/"billing-0.jsonl").write_bytes(b'{"schemaVersion":2')
        self.sql("UPDATE runtime_node_slot SET lease_until=clock_timestamp(),writer_bound=true WHERE scope='one'")
        proc, _ = self.node(self.stack,"protocol","next",config,CONTROL_BASE_URL=origin,
                            ZOOWAY_STORAGE_MODE="nfs-slot",ZOOWAY_SLOT_SCOPE="one",PROTOCOL_GATEWAY_TOKEN=secrets.token_urlsafe(32),
                            ZOOWAY_NFS_BILLING_DIR=str(mount),ZOOWAY_SLOT_RENEW_INTERVAL="250ms",
                            SPRING_MAIN_SOURCES="org.zooway.smoke.TerminatedPodFixture",
                            TEST_TERMINATED_POD_FILE=str(signal))
        wait_for(lambda: self.sql("SELECT state FROM runtime_node_slot WHERE scope='one'"),
                 lambda state: state == "recovering","unready node claimed recovery")
        self.assertEqual(503,read(proc,"/readyz")[0])
        signal.write_text("some-other-uid")
        time.sleep(.6)
        self.assertEqual(503,read(proc,"/internal/chat/completions")[0])
        signal.write_text("original")
        self.ready(proc)
        self.assertTrue((mount/"protocol/slot-0/epoch-2/billing-0.jsonl").exists())
        self.assertEqual("1",self.sql("SELECT count(*) FROM runtime_node_slot_archive WHERE writer_epoch=1"))
        self.assertEqual("0|18",self.sql("SELECT f->>'completeOffset',f->>'visibleLength' FROM runtime_node_slot_archive CROSS JOIN jsonb_array_elements(fragments) f"))
        self.assertFalse((old/"billing-0.jsonl").exists())
        grant = "scope='one' AND role='protocol' AND slot_id=0 AND writer_epoch=1"
        self.assertEqual("t", self.sql("SELECT retired FROM runtime_node_slot_archive WHERE "+grant))
        archive = mount/".retained/protocol/slot-0/epoch-1"
        digest = self.sql("SELECT f->>'sha256' FROM runtime_node_slot_archive CROSS JOIN jsonb_array_elements(fragments) f WHERE "+grant)
        self.assertTrue((archive/digest).is_file())
        self.sql("UPDATE runtime_node_slot_archive SET audit_after=now()-interval '1 minute' WHERE "+grant)
        claim = Request(origin+"/internal/observability/slots/claim",json.dumps(body).encode(),
                        {"Authorization":"Bearer "+token,"Content-Type":"application/json"})
        with urlopen(claim,timeout=5) as response:
            self.assertIn(response.read().strip(), (b"", b"null"))
        self.sql("UPDATE runtime_node_slot_archive SET expired_at=now()-interval '15 days' WHERE "+grant)
        self.node(self.stack,"control","maintenance",config,CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
        wait_for(lambda: self.sql("SELECT count(*) FROM runtime_node_slot_archive WHERE "+grant),
                 lambda n: n == "0", "expired epoch cleaned from mount before removing PG manifest")
        self.assertFalse(archive.exists())
        self.assertEqual("0", self.sql("SELECT count(*) FROM runtime_node_slot_archive CROSS JOIN jsonb_array_elements(fragments) f WHERE "+grant))
        self.assertTrue((mount/"protocol/slot-0/epoch-2/billing-0.jsonl").exists())
        print("exact UID retired immediately, no repeat audit, 15-day-old snapshot and fragment removed; next writer intact")

    @staticmethod
    def segment(first):
        return "0" + hashlib.sha256(b"billing-0\0" + first).hexdigest()[1:]


if __name__ == "__main__":
    unittest.main()
