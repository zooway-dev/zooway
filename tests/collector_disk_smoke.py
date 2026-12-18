"""Linux/WSL regression for diagnostic file eviction with a real, blocked Filebeat reader."""
import hashlib
import json
import os
import sys
import time
import unittest
import uuid
from contextlib import ExitStack
from pathlib import Path

from chat_chain_smoke import HOST, USAGE, fake_deepseek, jsonl_rows, post_endpoint, service, service_directory
from http_report_smoke import report_proxy
from local_mode_smoke import wait_for
from observability_backends_smoke import docker


def collector_handles(container):
    # All paths and stat arguments are fixed; only report files in the collector's read-only volume.
    command = """
        for proc in /proc/[0-9]*; do
            read comm < "$proc/comm" 2>/dev/null || continue
            [ "$comm" = filebeat ] || continue
            for fd in "$proc"/fd/*; do
                case "$(readlink "$fd" 2>/dev/null)" in
                    /var/log/zooway/pull/*) stat -L -c '%i %s %b' "$fd" 2>/dev/null || : ;;
                esac
            done
        done
    """
    result = {}
    for line in docker("exec", container, "sh", "-c", command).splitlines():
        inode, size, blocks = map(int, line.split())
        result[inode] = {"bytes": size, "blockBytes": 512 * blocks}
    return result


def storage(readers):
    result = {}
    for name, reader in readers.items():
        info = os.fstat(reader.fileno())
        result[name] = {"inode": info.st_ino, "links": info.st_nlink, "bytes": info.st_size, "blockBytes": 512 * info.st_blocks}
    return result


@unittest.skipUnless(sys.platform.startswith("linux"), "run under Linux/WSL to inspect open, unlinked inodes")
class CollectorDisk(unittest.TestCase):
    def test_pressure_reclaims_open_diagnostic_blocks_and_preserves_unconfirmed_billing(self):
        self.check_eviction(by_age=False)

    def test_expiry_reclaims_open_diagnostic_blocks_and_preserves_unconfirmed_billing(self):
        self.check_eviction(by_age=True)

    def check_eviction(self, *, by_age):
        with ExitStack() as stack:
            work = Path(stack.enter_context(service_directory()))
            volume = work / "volume"
            diagnostics = volume / "pull" / "protocol" / "current"
            diagnostics.mkdir(parents=True)
            billing_dir = volume / "protocol" / "current"
            billing_dir.mkdir(parents=True)
            billing = billing_dir / f"billing.{uuid.uuid4()}.jsonl"
            billing.write_bytes(b'{"schemaVersion":2,"event":"attempt_started","service":"protocol","requestId":"funds","attemptId":"only","timestamp":"2026-01-01T00:00:00Z"}\n')
            saved = hashlib.sha256(billing.read_bytes()).hexdigest()
            row = (json.dumps({"event": "synthetic", "body": "x" * 256}) + "\n").encode()
            readers, paths = {}, {}
            for name in ("trace", "inference"):
                path = diagnostics / f"{name}.{uuid.uuid4()}.jsonl"
                path.write_bytes(row * 8192)
                readers[name] = stack.enter_context(path.open("rb"))
                paths[name] = path
            if by_age:
                old = time.time() - 2 * 86400
                for path in [*paths.values(), billing]:
                    os.utime(path, (old, old))
            before = storage(readers)
            inodes = {state["inode"] for state in before.values()}
            self.assertTrue(all(state["blockBytes"] > 1024 * 1024 for state in before.values()))
            config = Path(__file__).resolve().parents[1] / "deploy/collector/filebeat.yml"
            container = docker("run", "-d", "--rm", "--network", "none", "--read-only", "--cpus=0.5", "--memory=256m",
                               "--mount", f"type=bind,src={volume / 'pull'},target=/var/log/zooway/pull,readonly",
                               "--mount", f"type=bind,src={config},target=/usr/share/filebeat/filebeat.yml,readonly",
                               "--tmpfs", "/usr/share/filebeat/data", "--tmpfs", "/usr/share/filebeat/logs",
                               "-e", "COLLECTOR_LOGSTASH_HOST=127.0.0.1:5050", "docker.elastic.co/beats/filebeat:9.5.5",
                               "filebeat", "-e", "--strict.perms=false", "-E", "queue.mem.events=64", "-E", "queue.mem.flush.min_events=16")
            stack.callback(docker, "stop", "-t", "2", container)
            opened = wait_for(lambda: collector_handles(container), lambda handles: inodes <= handles.keys(),
                              "blocked Filebeat opening both sealed segments", timeout=60)
            upstream = stack.enter_context(fake_deepseek())
            offline = stack.enter_context(report_proxy(0))
            settings = {"ZOOWAY_LOG_REPORT_MODE": "pull", "ZOOWAY_LOG_DIR": str(volume),
                        "ZOOWAY_DIAGNOSTIC_MAX_BYTES": "64MB" if by_age else "1MB", "ZOOWAY_LOG_MIN_FREE_BYTES": "0B",
                        "ZOOWAY_LOG_LOCAL_RETENTION": "1d",
                        "ZOOWAY_LOG_REPORT_URL": f"http://{HOST}:{offline.server_port}",
                        "ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT": "1s", "ZOOWAY_INSTANCE_ID": "current",
                        "DEEPSEEK_BASE_URL": f"http://{HOST}:{upstream.server_port}", "DEEPSEEK_API_KEY": "offline-only"}
            free_before = os.statvfs(volume)
            protocol = stack.enter_context(service("protocol", settings, work))
            wait_for(lambda: [path for path in paths.values() if path.exists()], lambda left: not left,
                     "Protocol expiring both sealed diagnostic names" if by_age else "Protocol evicting both sealed diagnostic names", timeout=15)
            after = storage(readers)
            deadline = time.monotonic() + 5
            while any(state["links"] or state["blockBytes"] for state in after.values()) and time.monotonic() < deadline:
                time.sleep(.05)
                after = storage(readers)
            held = collector_handles(container)
            free_after = os.statvfs(volume)
            snapshot = dict(policy="age" if by_age else "capacity", before=before, after=after, filebeatBefore=opened, filebeatAfter=held,
                            freeBytesBefore=free_before.f_bavail * free_before.f_frsize,
                            freeBytesAfter=free_after.f_bavail * free_after.f_frsize)
            (work / "diagnostic-disk.json").write_text(json.dumps(snapshot, indent=2) + "\n", encoding="utf-8")
            for stream, state in after.items():
                self.assertEqual(state, {"inode": before[stream]["inode"], "links": 0, "bytes": 0, "blockBytes": 0})
                if state["inode"] in held:
                    self.assertEqual(held[state["inode"]], {"bytes": 0, "blockBytes": 0})
            self.assertEqual(hashlib.sha256(billing.read_bytes()).hexdigest(), saved)
            self.assertTrue(offline.unavailable.wait(5))
            request = "pressure-" + uuid.uuid4().hex
            body = {"model": "ds-flash", "messages": [{"role": "user", "content": "disk pressure"}]}
            with post_endpoint(protocol, "ds-flash", body, request) as response:
                self.assertEqual(200, response.status)
                self.assertEqual(json.load(response)["usage"], USAGE)
            events = wait_for(lambda: jsonl_rows(volume / "protocol" / "current", "billing"),
                              lambda rows: any(e.get("requestId") == request and e["event"] == "attempt_finished" for e in rows),
                              "new billing terminal while the collector and Control are offline")
            terminal, = [e for e in events if e.get("requestId") == request and e["event"] == "attempt_finished"]
            self.assertEqual(USAGE["total_tokens"], terminal["reconciliation"]["totalTokens"])
            snapshot["billing"] = {"unconfirmedSha256": saved, "newRequestTerminals": 1, "tokens": USAGE["total_tokens"]}
            (work / "diagnostic-disk.json").write_text(json.dumps(snapshot, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
