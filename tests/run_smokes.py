"""Run selected smoke scripts in separate interpreters. See docs/smoke-tests.md."""
import argparse
import json
import logging
import os
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# v19 selects 22 cases. File selection and scheduling are independent.
CORE = {
    "media_prepaid": (),
    "media_batch": (),
    "accounts": (
        "AccountsSmoke.test_short_prepaid_requests_settle_once_by_id_after_failover",
        "AccountsSmoke.test_prepaid_sse_stripped_usage_and_real_debits_across_gateways",
        "AccountsSmoke.test_short_prepaid_local_503_distinguishes_control_reply_from_timeout",
        "AccountsSmoke.test_prepaid_messages_tool_roundtrip_and_converted_backup_use_one_hold_per_turn",
    ),
    "media_concurrency": ("MediaConcurrency.test_key_limit_spans_job_lifetime_and_queued_images_use_original_key",),
    "provider_runtime": (),
    "bailian_media": ("MediaEndpoints.test_embedded", "MediaEndpoints.test_remote"),
}
FULL = ("accounts", "bailian_media", "media_prepaid", "media_batch", "media_concurrency", "provider_runtime")
# Seconds from the 031dc91 Linux release run, not deadlines. Only these scripts
# own all of their ports, service processes, mock state and databases.
POOL_SECONDS = {
    "accounts": 242,
    "ark_chat": 26,
    "ark_images": 25,
    "ark_video": 152,
    "bailian_chat": 25,
    "bailian_media": 281,
    "bailian_realtime": 34,
    "bedrock": 16,
    "billing_latency": 157,
    "billing_spool": 101,
    "channel_routing": 99,
    "chat_chain": 244,
    "chat_error_capture": 33,
    "control_modes": 240,
    "conversation_conversion": 8,
    "customer_rate_limits": 75,
    "diagnostic_spool": 47,
    "directory_sync": 54,
    "email_registration": 39,
    "endpoint_probe": 40,
    "enterprise_login": 57,
    "enterprise_risk": 139,
    "gateway_readiness": 16,
    "history_window": 16,
    "http_report": 162,
    "kimi_batch": 167,
    "kimi_batch_billing": 361,
    "kimi_realtime": 20,
    "local_mode": 46,
    "m1_admin": 34,
    "m1_provider": 33,
    "m1_trial": 83,
    "managed_provider_keys": 103,
    "media_batch": 145,
    "media_concurrency": 130,
    "media_prepaid": 114,
    "ops_finance": 40,
    "ops_identity": 35,
    "ops_pricing": 24,
    "ops_wallet": 25,
    "payment_channel": 68,
    "playground": 31,
    "provider_concurrency": 91,
    "provider_proxy": 24,
    "provider_runtime": 49,
    "realtime_settlement": 24,
    "runtime_catalog": 89,
    "runtime_nodes": 64,
    "specialized_inference": 37,
    "storage_management": 29,
    "vertex_adc": 19,
    "wallet_safety": 715,
}
# One worker runs these in sequence. No two heavy containers or collector
# projects overlap. The other workers can still drain the independent queue.
HEAVY_SECONDS = {
    "capture_pipeline": 270,
    "collector_disk": 21,
    "collector_inference_storage": 252,
    "collector_legacy_pending": 64,
    "collector_pull": 213,
    "mq_kafka": 285,
    "observability_backends": 395,
    "outbound_prompt": 15,
    "reporting_replica": 35,
    "storage_elastic": 158,
    "trace_transition": 58,
}
# Anything else runs alone (including new files). See docs/smoke-tests.md.
REQUIRED = {
    "chat_concurrency": ("CHAT_TEST_CONTROL", "CHAT_TEST_GATEWAYS", "CHAT_TEST_MOCK", "CONTROL_ACCOUNTS_ADMIN_TOKEN"),
    "monitoring": ("ZOOWAY_GRAFANA_PASSWORD",),
    "nfs_slot": ("CAPTURE_TEST_PG_BIN",),
}


def schedule(jobs):
    def estimate(name):
        if name == "wallet_safety" and os.getenv("WALLET_TEST_REAL_GRACE") != "1":
            return POOL_SECONDS[name] - 600
        return POOL_SECONDS[name]

    pool = sorted((n for n in jobs if n in POOL_SECONDS), key=estimate, reverse=True)
    heavy = sorted((n for n in jobs if n in HEAVY_SECONDS), key=HEAVY_SECONDS.get, reverse=True)
    exclusive = [n for n in jobs if n not in POOL_SECONDS and n not in HEAVY_SECONDS]
    return pool, heavy, exclusive


@contextmanager
def scratch(destination):
    # Linux sockaddr_un holds 107 pathname bytes. Azure's temp PG alone adds
    # 55 bytes below TMPDIR, including its random suffix and .s.PGSQL.5432.
    if not sys.platform.startswith("linux") or len(os.fsencode(destination)) <= 52:
        destination.mkdir()
        yield destination
        return
    short = Path(tempfile.mkdtemp(prefix="zw-", dir="/tmp"))
    try:
        yield short
    finally:
        # Keep native PG files and failure evidence, even across filesystems.
        logging.info("Temporary files %s -> %s", short, destination)
        shutil.move(str(short), destination)


def plan(parser, args, output):
    available = {p.name.removesuffix("_smoke.py") for p in (ROOT / "tests").glob("*_smoke.py")}
    if bool(args.scripts) != (args.tier == "daily"):
        parser.error("name one or more scripts for daily, or use core/release without script names")
    if args.full_files and args.tier != "core":
        parser.error("--full-files applies to core only")
    names = args.scripts
    if args.tier == "core":
        names = list(FULL if args.full_files else CORE)
    if args.tier == "release":
        names = [*FULL, *sorted(available - CORE.keys())]
    if len(names) != len(set(names)) or set(names) - available:
        parser.error("supply distinct script names without tests/ or _smoke.py")
    missing = [key for name in names for key in REQUIRED.get(name, ()) if not os.environ.get(key)]
    if "standalone" in names and not args.origin:
        missing.append("--origin")
    if missing and not args.dry_run:
        parser.error("missing prerequisites for selected scripts: " + ", ".join(missing))

    jobs = {}
    for name in names:
        cmd = [sys.executable, "-B", "-X", "utf8", f"tests/{name}_smoke.py"]
        if name in CORE:
            cmd.append("-v")
            if args.tier == "core" and not args.full_files:
                cmd.extend(CORE[name])
        elif name == "gateway_readiness":
            cmd.append(str(output / "readiness"))
        elif name == "standalone":
            cmd.append(args.origin or "<test-origin>")
        jobs[name] = cmd
    return jobs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scripts", nargs="*", help="e.g. media_concurrency provider_runtime")
    parser.add_argument("--tier", choices=("daily", "core", "release"), default="daily")
    parser.add_argument("--full-files", action="store_true", help="run every case in the six core files")
    parser.add_argument("--workers", type=int, choices=range(1, 5), default=1)
    parser.add_argument("--origin", help="isolated Nginx origin for standalone_smoke")
    parser.add_argument("--output-root", type=Path, default=ROOT / "logs" / "smoke-runs",
                        help="parent of per-run logs and retained temporary files")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    output = args.output_root.resolve() / (time.strftime("%Y%m%d-%H%M%S-") + uuid.uuid4().hex[:8])
    jobs = plan(parser, args, output)
    pool, heavy, exclusive = schedule(jobs)
    if args.dry_run:
        for label, group in (("pool", pool), ("heavy", heavy), ("serial", exclusive)):
            for name in group:
                print(label, *jobs[name])
        return 0

    output.mkdir(mode=0o700, parents=True)
    # Each handler writes a whole line, even when workers start at the same time.
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
    logging.info("Smoke logs %s", output)
    started = time.monotonic()

    def run(name):
        log = output / (name + ".log")
        logging.info("START %s", name)
        begin = time.monotonic()
        with scratch(output / name) as temp, log.open("wb") as stream:
            env = dict(os.environ, TMP=str(temp), TEMP=str(temp), TMPDIR=str(temp), PYTHONUNBUFFERED="1")
            env.pop("PYTHONOPTIMIZE", None)  # These scripts use Python assert for contract checks.
            if args.workers > 1 and name not in exclusive:
                env.setdefault("SMOKE_JVM_PROCESSORS", "4")
            if name in ("bailian_media", "control_modes", "kimi_batch", "kimi_batch_billing"):
                env.setdefault("SMOKE_PG_TEMPLATE", "1")
            if name == "chat_chain":
                env.setdefault("CHAT_CHAIN_RESULTS_DIR", str(output / "chat-chain-evidence"))
            exit_code = subprocess.run(jobs[name], cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT).returncode
        elapsed = round(time.monotonic() - begin, 3)
        logging.info("%s %s %.3f s %s", "PASS" if exit_code == 0 else "FAIL", name, elapsed, log)
        result = {"name": name, "exit": exit_code, "seconds": elapsed, "start_offset": round(begin - started, 3)}
        if temp != output / name:
            result["temporary_directory"] = str(temp)
        return result

    results = execute(run, pool, heavy, exclusive, args.workers)
    wall = round(time.monotonic() - started, 3)
    summary = {"tier": args.tier, "full_files": args.full_files, "workers": args.workers,
               "seconds": wall, "results": results}
    (output / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    failures = [row["name"] for row in results if row["exit"]]
    logging.info("Elapsed %.3f s. Failed %s", wall, failures)
    return int(bool(failures))


def execute(run, pool, heavy, exclusive, count):
    if count == 1:
        return [run(name) for name in pool + heavy + exclusive]
    with ThreadPoolExecutor(max_workers=count) as workers:
        # Submit the longest job first, especially the real wallet grace period.
        first = workers.submit(run, pool[0]) if pool else None
        sequential = workers.submit(lambda: [run(name) for name in heavy])
        rest = workers.map(run, pool[1:])
        results = [first.result()] if first else []
        results.extend(rest)
        results.extend(sequential.result())
    results.extend(run(name) for name in exclusive)
    return results


if __name__ == "__main__":
    sys.exit(main())
