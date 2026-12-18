"""A reporting outage and a saturated diagnostic spool must preserve each request's funded debit."""
import json
import os
import secrets
import time
import unittest
import uuid
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

import chat_chain_smoke
from accounts_smoke import postgres, wait_for_model_key, wait_for_wallet_records
from billing_latency_smoke import MODEL, chat, chat_body, configure, settled_record
from chat_chain_smoke import HOST, ROOT, fake_deepseek, service
from control_modes_smoke import unused_port
from http_report_smoke import report_proxy
from local_mode_smoke import wait_for
from postgres_bench_storage import native_database


def files_on_disk(volume, streams):
    for stream in streams:
        for path in volume.rglob(f"{stream}*.jsonl"):
            try:
                yield path, path.stat().st_size
            except FileNotFoundError:
                continue


def local_billing(volume):
    events = defaultdict(set)
    for path, _ in files_on_disk(volume, ["billing"]):
        try:
            for row in path.read_bytes().splitlines(keepends=True):
                if row.endswith(b"\n"):
                    event = json.loads(row)
                    events[event.get("requestId")].add(event["event"])
        except FileNotFoundError:
            continue
    return events


class DiagnosticSpool(unittest.TestCase):
    def test_offline_eviction_preserves_funding_and_resumes_reporting(self):
        work = Path(os.getenv("DIAGNOSTIC_RESULTS_DIR", ROOT / "logs/diagnostic-spool")) / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Diagnostic spool evidence:", work, flush=True)
        volume = work / "jsonl"
        if artifacts := os.getenv("SMOKE_ARTIFACTS"):
            chat_chain_smoke.ROOT = Path(artifacts).resolve()
        with ExitStack() as stack:
            if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
                db, query, _ = stack.enter_context(native_database(work, Path(pg_bin)))
            else:
                db, pg, docker = stack.enter_context(postgres(retain_on_failure=work))
                def query(statement):
                    return docker("exec", pg, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                                  "-d", "llm_gateway", "-c", statement)
            upstream = stack.enter_context(fake_deepseek())
            upstream.stream.allow_usage.set()
            control = unused_port()
            proxy = stack.enter_context(report_proxy(control))
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            config = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                          CONTROL_CATALOG_SERVICE_TOKEN=token, GATEWAY_CONTROL_EMBEDDED_PORT=str(control),
                          CONTROL_CATALOG_REFRESH_INTERVAL="1s", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="1s",
                          DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}", DEEPSEEK_API_KEY="mock-only",
                          ZOOWAY_LOG_DIR=str(volume), ZOOWAY_INSTANCE_ID="pressure-gateway",
                          ZOOWAY_LOG_REPORT_URL=f"http://{HOST}:{proxy.server_port}",
                          ZOOWAY_LOG_REPORT_TOKEN=token, ZOOWAY_LOG_REPORT_INTERVAL="200ms",
                          ZOOWAY_DIAGNOSTIC_MAX_BYTES="1MB", ZOOWAY_LOG_MIN_FREE_BYTES="0B",
                          JAVA_TOOL_OPTIONS="-Xms64m -Xmx384m -XX:MaxDirectMemorySize=128m")
            gateway = stack.enter_context(service("gateway", config, work, real_catalog=True))
            team, key = configure(control, upstream, admin)
            wait_for_model_key(gateway, key, [MODEL])
            # A previous pull run on this node left sealed, uncollected files. Exercise both stream families;
            # create fixtures atomically so the scanner only sees complete immutable segments.
            old = volume / "pull" / "gateway" / config["ZOOWAY_INSTANCE_ID"]
            old.mkdir(parents=True, exist_ok=True)
            segments = []
            for n in range(8):
                path = old / f"{('trace','inference')[n % 2]}.{uuid.uuid4()}.jsonl"
                temp = path.with_suffix(".writing")
                temp.write_bytes(json.dumps({"event":"fixture","value":"x" * (320 * 1024)}).encode() + b"\n")
                os.utime(temp, times=(time.time() - 120 + n, time.time() - 120 + n))
                temp.replace(path)
                segments.append(path)
            started = time.monotonic()
            with ThreadPoolExecutor(max_workers=4) as clients:
                calls = list(clients.map(lambda n: (chat(gateway, key, bool(n % 2))[0], bool(n % 2)), range(12)))
            ids = [rid for rid, _ in calls]
            elapsed = time.monotonic() - started
            self.assertEqual(12, len(set(ids)))
            self.assertTrue(proxy.unavailable.wait(10), "reporter did not encounter the offline destination")
            diagnostics = lambda: sum(n for _, n in files_on_disk(volume, ("trace", "inference")))
            remaining = wait_for(diagnostics, lambda n: n <= 1024 * 1024, "diagnostic cap", timeout=25)
            self.assertFalse(segments[0].exists())
            self.assertTrue(segments[-1].exists(), "cleanup should evict oldest segments first")
            console = (work / "gateway.log").read_text(encoding="utf-8", errors="replace")
            self.assertIn("diagnostic_spool_pressure", console)
            expected = {"request_outcome", "attempt_started", "attempt_finished"}
            wait_for(lambda: local_billing(volume), lambda rows: all(expected <= rows[rid] for rid in ids),
                     "all Gateway and Protocol billing evidence still on disk")
            terms = ",".join("'" + str(uuid.UUID(rid)) + "'" for rid in ids)
            self.assertEqual("0", query(f"SELECT count(*) FROM billing_wallet_entry WHERE kind='sale' AND request_id IN ({terms})"))
            proxy.online.set()
            wait_for_wallet_records(query, team, {rid: settled_record(chat_body(stream)) for rid, stream in calls})
            self.assertEqual("12", query(f"SELECT count(*) FROM billing_attempt WHERE request_id IN ({terms}) AND purchase_status='priced'"))
            result = dict(requestIds=ids, clientSeconds=round(elapsed, 3), remainingDiagnosticBytes=remaining,
                          evictedSealedSegments=sum(not f.exists() for f in segments), settled=len(ids))
            result["lowSpace"] = self.low_space(work, config, team, key, query)
            (work / "result.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
            print(result, flush=True)

    def low_space(self, work, config, team, key, query):
        # An unreachable reserve exercises the same usableSpace check without filling the host disk.
        folder = work / "low-space"
        folder.mkdir()
        volume = folder / "jsonl"
        env = dict(config, ZOOWAY_LOG_DIR=str(volume), ZOOWAY_INSTANCE_ID="low-space",
                   GATEWAY_CONTROL_EMBEDDED_PORT=str(unused_port()), ZOOWAY_LOG_MIN_FREE_BYTES="1000000GB")
        with service("gateway", env, folder, real_catalog=True) as gateway:
            wait_for_model_key(gateway, key, [MODEL])
            wait_for(lambda: (folder / "gateway.log").read_text(errors="replace"),
                     lambda log: "lowDisk=true" in log, "low free-space admission gate")
            active = [volume / "gateway/low-space" / f"{stream}.jsonl" for stream in ("trace", "inference")]
            # Model bytes that had already reached the writers when the volume crossed the reserve.
            # They are smaller than a normal rollover. The maintenance thread must seal the owned
            # descriptors while the diagnostic queues are paused, and evict the newly sealed segments.
            for path in active:
                with path.open("ab") as out:
                    out.write(b'{"event":"already_on_disk"}\n' * 256)
            rid = chat(gateway, key, True)[0]
            wait_for_wallet_records(query, team, {rid: settled_record(chat_body(True))})
            wait_for(lambda: sum(n for _, n in files_on_disk(volume, ("trace", "inference"))), lambda n: n == 0,
                     "active diagnosis sealed and reclaimed while the queue is paused", timeout=15)
            self.assertTrue(any(n > 0 for _, n in files_on_disk(volume, ("billing",))))
            return {"requestId":rid, "settled":1, "diagnosticBytes":0, "reserved": "1000000GB"}


if __name__ == "__main__":
    unittest.main()
