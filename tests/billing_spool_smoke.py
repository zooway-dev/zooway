"""Block the actual billing file appender and reconcile admitted SSE against a disposable PG 15."""
import json
import os
import secrets
import signal
import shutil
import subprocess
import time
import unittest
import uuid
from collections import Counter
from contextlib import ExitStack, contextmanager
from decimal import Decimal
from pathlib import Path
from xml.etree import ElementTree

from accounts_smoke import fixture_operator, postgres, wait_for_model_key, wait_for_wallet_records
from billing_latency_smoke import MODEL, SALE, chat, chat_body, configure, settled_record
from chat_chain_smoke import HOST, ROOT, fake_deepseek, jsonl_rows, post, read_sse_frame, service, service_directory
from control_modes_smoke import unused_port
from gateway_readiness_smoke import probe
from local_mode_smoke import wait_for
from postgres_bench_storage import native_database


CHAT = "/gateway/v1/chat/completions"
EVENTS = ("attempt_started", "attempt_finished", "request_outcome")


def log_config(work):
    source = ROOT / "common/src/main/resources/org/zooway/common/observability/runtime-logback.xml"
    config = ElementTree.parse(source)
    disk = config.find(".//appender[@name='BILLING_FILE']")
    assert disk is not None, "production billing file appender missing"
    gate = work / "disk-gate"
    fixture = ElementTree.SubElement(disk, "filter", {"class": "org.zooway.smoke.SlowBillingDiskFilter"})
    ElementTree.SubElement(fixture, "gate").text = str(gate)
    path = work / "slow-logback.xml"
    config.write(path, encoding="utf-8", xml_declaration=True)
    return path, gate


@contextmanager
def blocked_disk(gate):
    witness = gate.with_name("writer-waiting")
    witness.unlink(missing_ok=True)
    with gate.open("a+b") as file:
        if not file.tell():
            file.write(b"1")
            file.flush()
        file.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(file.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.lockf(file, fcntl.LOCK_EX, 1)
        # Closing the descriptor releases the kernel lock, including on an assertion or HTTP timeout.
        yield witness


def database(stack, work):
    if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
        db, query, _ = stack.enter_context(native_database(work, Path(pg_bin)))
        return db, query
    db, container, docker = stack.enter_context(postgres())
    def query(statement):
        return docker("exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                      "-d", "llm_gateway", "-c", statement)
    return db, query


def body(stream, marker):
    return {"model": MODEL, "stream": stream, "max_tokens": 16, "messages": [{"role": "user", "content": marker}]}


class BillingSpoolSmoke(unittest.TestCase):
    def test_local_slow_writer(self):
        self.run_mode("local")

    def test_slot_slow_writer(self):
        self.run_mode("nfs-slot")

    def test_separate_protocol_slow_writer(self):
        self.run_mode("local", separate=True)

    @unittest.skipUnless(os.name == "posix", "exercises the JVM SIGTERM shutdown hooks")
    def test_slot_sigterm_with_persistently_blocked_disk(self):
        self.run_mode("nfs-slot", persistent_fault=True)

    def run_mode(self, mode, separate=False, persistent_fault=False):
        with ExitStack() as stack:
            work = Path(stack.enter_context(service_directory()))
            db, query = database(stack, work)
            upstream = stack.enter_context(fake_deepseek())
            xml, gate = log_config(work)
            spool = work / "spool"
            slot_mount = work / "slot-mount"
            slot_mount.mkdir()
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            config = dict(db, CONTROL_ACCOUNTS_SERVICE_TOKEN=token, CONTROL_CATALOG_SERVICE_TOKEN=token,
                          PROTOCOL_GATEWAY_TOKEN=token, ZOOWAY_LOG_REPORT_TOKEN=token,
                          DEEPSEEK_API_KEY=secrets.token_urlsafe(24), DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}",
                          CONTROL_CATALOG_REFRESH_INTERVAL="500ms", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="500ms",
                          ZOOWAY_STORAGE_MODE=mode, ZOOWAY_NFS_BILLING_DIR=str(slot_mount),
                          ZOOWAY_SLOT_SCOPE="spool-smoke", POD_UID="spool-smoke",
                          ZOOWAY_LOG_DIR=str(spool), ZOOWAY_LOG_REPORT_INTERVAL="100ms",
                          ZOOWAY_LOG_REPORT_BILLING_SHARDS="1",
                          JAVA_TOOL_OPTIONS="-Dreactor.netty.ioWorkerCount=1 -XX:ActiveProcessorCount=2 -Xmx512m")
            slow = dict(ZOOWAY_BILLING_SPOOL_CAPACITY="6", ZOOWAY_BILLING_SPOOL_STALL_MS="60000",
                        LOGGING_CONFIG=xml.as_uri())
            if persistent_fault:
                slow["ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT"] = "2s"
            def launch(role, **options):
                folder = work / role
                folder.mkdir()
                settings = dict(config, **options, ZOOWAY_INSTANCE_ID=role + "-writer")
                return stack.enter_context(service(role, settings, folder, real_catalog=True, controlled_shutdown=True))
            if separate:
                control, _ = launch("control", CONTROL_ACCOUNTS_ADMIN_TOKEN=admin)
                origin = f"http://{HOST}:{control}"
                writer_port, process = launch("protocol", CONTROL_BASE_URL=origin, **slow)
                gateway, _ = launch("gateway", CONTROL_BASE_URL=origin, GATEWAY_CONTROL_MODE="remote",
                                    GATEWAY_CONTROL_BASE_URL=origin, GATEWAY_PROTOCOL_MODE="remote",
                                    GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{writer_port}")
            else:
                control = unused_port()
                gateway, process = launch("gateway", SPRING_APPLICATION_JSON=json.dumps({"control.accounts.admin-token": admin}),
                                          GATEWAY_CONTROL_EMBEDDED_PORT=str(control), **slow)
                writer_port = gateway
            wait_for(lambda: probe(gateway)[0], lambda status: status == 200, "Gateway/slot ready", timeout=45)
            if not separate:
                fixture_operator(control, admin)
            team, key = configure(control, upstream, admin)
            wait_for_model_key(gateway, key, [MODEL])
            if persistent_fault:
                self.assert_sigterm(gateway, key, process, gate, work / "gateway" / "gateway.log", query)
                return
            volume = spool if mode == "local" else slot_mount
            slow_volume = volume / ("protocol" if separate else "gateway")
            with blocked_disk(gate) as witness:
                expected, refused, latency, writer = self.saturate(gateway, writer_port, key, upstream, witness)
                self.assertEqual([], jsonl_rows(slow_volume, "billing"), "receipts reached the blocked disk")
                event_loop = self.single_event_loop(process)
            self.reconciled(query, team, expected)
            self.assert_files(volume, list(expected))
            if separate:
                self.assert_refunds(query, team, refused)
            # A fresh request proves admission reopens. Stop while its receipts still wait behind the disk lock.
            with blocked_disk(gate) as witness:
                rid = chat(gateway, key, False)[0]
                self.assertNotIn(rid, expected)
                expected[rid] = settled_record(chat_body(False))
                wait_for(witness.is_file, bool, "final accounting write at the blocked disk")
                process.stdin.close()
                wait_for(lambda: self.shutting_down(writer_port), bool, "producer begins graceful shutdown")
                self.assertIsNone(process.poll(), "writer still held a known unflushed accounting record")
            self.assertEqual(0, process.wait(timeout=50))
            self.reconciled(query, team, expected)
            if mode == "local":
                self.assert_files(volume, list(expected))
            else:
                self.assertEqual("clean", query("SELECT state FROM runtime_node_slot WHERE scope='spool-smoke' "
                                                "AND role='gateway' AND slot_id=0"))
            self.assertEqual(len(expected), upstream.calls.qsize(), "a rejected call or a retry reached the supplier")
            print(json.dumps(dict(mode=mode, topology="C" if separate else "A", writer=writer, eventLoop=event_loop, capacity=6,
                                  rejected=len(refused), releasedHolds=len(refused) if separate else None,
                                  rejectedMs=round(1000 * latency),
                                  completeRequests=len(expected), receipts=3 * len(expected), totalCharged=str(SALE * len(expected)),
                                  reserved=0, gracefulExit=process.returncode)), flush=True)

    def assert_sigterm(self, gateway, key, process, gate, log, query):
        with blocked_disk(gate) as witness:
            chat(gateway, key, False)
            wait_for(witness.is_file, bool, "billing writer blocked before SIGTERM")
            started = time.monotonic()
            process.send_signal(signal.SIGTERM)
            code = process.wait(timeout=15)
            elapsed = time.monotonic() - started
        self.assertIn(code, (-signal.SIGTERM, 128 + signal.SIGTERM))
        lines = [line for line in log.read_text(encoding="utf-8", errors="replace").splitlines()
                 if "billing_spool_stop_timeout" in line]
        self.assertEqual(1, len(lines), "both the reporter and Logback stop the same appender")
        occupied = int(lines[0].partition("occupied=")[2].split()[0])
        self.assertGreater(occupied, 0)
        state = query("SELECT state FROM runtime_node_slot WHERE scope='spool-smoke' AND role='gateway' AND slot_id=0")
        self.assertEqual("active", state, "the next owner must recover the unsealed epoch")
        print(json.dumps(dict(signal="SIGTERM", reportBudgetSeconds=2, elapsedSeconds=round(elapsed, 3),
                              occupied=occupied, slotState=state, exitCode=code)), flush=True)

    def saturate(self, gateway, writer_port, key, upstream, witness):
        headers = {"Authorization": "Bearer " + key}
        first_body = body(True, "already-dispatched")
        with post(gateway, CHAT, first_body, headers) as stream:
            self.assertEqual(200, stream.status)
            self.assertIn(b"first token", read_sse_frame(stream))
            expected = {stream.getheader("X-Request-Id"): settled_record(first_body)}
            writer = wait_for(lambda: witness.read_text() if witness.exists() else "", bool, "disk writer at OS lock")
            self.assertNotIn("reactor-http", writer)
            for index in range(8):
                fill_body = body(False, f"fill-{index}")
                with post(gateway, CHAT, fill_body, headers) as response:
                    payload = response.read()
                    if response.status == 503:
                        refused = [response.getheader("X-Request-Id")]
                        break
                    self.assertEqual(200, response.status, payload)
                    rid = response.getheader("X-Request-Id")
                    self.assertNotIn(rid, expected)
                    expected[rid] = settled_record(fill_body)
            else:
                self.fail("six accounting slots admitted an unbounded sequence behind a blocked disk")
            self.assertEqual(len(expected), upstream.calls.qsize())
            started = time.monotonic()
            with post(gateway, CHAT, body(False, "must-not-dispatch"), headers) as denied:
                self.assertEqual(503, denied.status, denied.read())
                refused.append(denied.getheader("X-Request-Id"))
            latency = time.monotonic() - started
            self.assertLess(latency, 2, "saturation blocked model admission on the sole EventLoop")
            self.assertEqual(len(expected), upstream.calls.qsize())
            # Readiness may advertise pressure; it must answer promptly on the same single Netty worker.
            self.assertIn(probe(writer_port)[0], (200, 503))
            upstream.stream.allow_usage.set()
            tail = stream.read()
            self.assertIn(b'"usage"', tail)
            self.assertIn(b"data: [DONE]", tail)
        return expected, refused, latency, writer

    def single_event_loop(self, process):
        jdk = os.getenv("JAVA_HOME")
        jcmd = str(Path(jdk) / "bin/jcmd") if jdk else shutil.which("jcmd")
        dump = subprocess.check_output([jcmd, str(process.pid), "Thread.print"], encoding="utf-8", errors="replace", timeout=15)
        workers = [line.split('"', 2)[1] for line in dump.splitlines() if line.startswith('"reactor-http-')]
        self.assertEqual(1, len(workers), workers)
        return workers[0]

    @staticmethod
    def shutting_down(gateway):
        try:
            return probe(gateway)[0] == 503
        except OSError:
            return True  # Netty closed its listener while the JVM still drains the appender.

    def assert_files(self, volume, ids):
        disk = Counter((row["requestId"], row["event"]) for row in jsonl_rows(volume, "billing") if row["requestId"] in ids)
        self.assertEqual(Counter((rid, event) for rid in ids for event in EVENTS), disk)

    def assert_refunds(self, query, team, refused):
        terms = ",".join("'" + str(uuid.UUID(rid)) + "'" for rid in refused)
        sql = f"""SELECT count(*) FROM billing_request WHERE request_id IN ({terms}) AND hold_team_id='{uuid.UUID(team)}'
            AND hold_state='released' AND hold_amount>0 AND NOT deleted"""
        wait_for(lambda: int(query(sql)), lambda n: n == len(refused), "cross-process pre-dispatch wallet refunds")
        self.assertEqual("0", query(f"""SELECT count(*) FROM billing_evidence WHERE request_id IN ({terms})
            AND event='attempt_started' AND NOT deleted"""))
        self.assertEqual("0", query(f"SELECT count(*) FROM billing_wallet_entry WHERE request_id IN ({terms}) AND kind='sale'"))

    def reconciled(self, query, team, expected_records):
        wait_for_wallet_records(query, team, expected_records)
        ids = list(expected_records)
        expected = Counter((rid, event) for rid in ids for event in EVENTS)
        terms = ",".join("'" + str(uuid.UUID(rid)) + "'" for rid in ids)
        rows = query(f"SELECT request_id,event FROM billing_evidence WHERE request_id IN ({terms}) AND NOT deleted")
        self.assertEqual(expected, Counter(tuple(line.split("|")) for line in rows.splitlines()))
        balance, reserved = query(f"SELECT balance,reserved FROM billing_wallet WHERE team_id='{uuid.UUID(team)}'").split("|")
        self.assertEqual((Decimal("1000") - SALE * len(ids), Decimal(0)), (Decimal(balance), Decimal(reserved)))


if __name__ == "__main__":
    unittest.main()
