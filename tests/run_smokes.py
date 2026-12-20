"""Run selected smoke scripts in separate interpreters. See docs/smoke-tests.md."""
import argparse
import json
import logging
import os
import subprocess
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# v19 selects 22 cases. Only these six files have been verified with parallel workers.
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
# Start the longer full files first. Keep external deployments and unverified scripts serial.
FULL = ("accounts", "bailian_media", "media_prepaid", "media_batch", "media_concurrency", "provider_runtime")
REQUIRED = {
    "chat_concurrency": ("CHAT_TEST_CONTROL", "CHAT_TEST_GATEWAYS", "CHAT_TEST_MOCK", "CONTROL_ACCOUNTS_ADMIN_TOKEN"),
    "monitoring": ("ZOOWAY_GRAFANA_PASSWORD",),
    "nfs_slot": ("CAPTURE_TEST_PG_BIN",),
}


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
    parser.add_argument("--workers", type=int, choices=(1, 2, 3), default=1)
    parser.add_argument("--origin", help="isolated Nginx origin for standalone_smoke")
    parser.add_argument("--output-root", type=Path, default=ROOT / "logs" / "smoke-runs",
                        help="parent of per-run logs and temporary files; use a short path for PostgreSQL sockets")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    output = args.output_root.resolve() / (time.strftime("%Y%m%d-%H%M%S-") + uuid.uuid4().hex[:8])
    jobs = plan(parser, args, output)
    parallel = [name for name in jobs if name in CORE]
    serial = [name for name in jobs if name not in CORE]
    if args.dry_run:
        for name in parallel + serial:
            print("pool" if name in CORE else "serial", *jobs[name])
        return 0

    output.mkdir(mode=0o700, parents=True)
    # Each handler writes a whole line, even when workers start at the same time.
    logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)
    logging.info("Smoke logs %s", output)
    started = time.monotonic()

    def run(name):
        temp = output / name
        temp.mkdir()
        env = dict(os.environ, TMP=str(temp), TEMP=str(temp), TMPDIR=str(temp), PYTHONUNBUFFERED="1")
        env.pop("PYTHONOPTIMIZE", None)  # These scripts use Python assert for contract checks.
        if args.workers > 1 and name in CORE:
            env.setdefault("SMOKE_JVM_PROCESSORS", "4")
        log = output / (name + ".log")
        logging.info("START %s", name)
        begin = time.monotonic()
        with log.open("wb") as stream:
            exit_code = subprocess.run(jobs[name], cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT).returncode
        elapsed = round(time.monotonic() - begin, 3)
        logging.info("%s %s %.3f s %s", "PASS" if exit_code == 0 else "FAIL", name, elapsed, log)
        return {"name": name, "exit": exit_code, "seconds": elapsed}

    with ThreadPoolExecutor(max_workers=args.workers) as workers:
        results = list(workers.map(run, parallel))
    results.extend(run(name) for name in serial)
    wall = round(time.monotonic() - started, 3)
    summary = {"tier": args.tier, "full_files": args.full_files, "workers": args.workers,
               "seconds": wall, "results": results}
    (output / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    failures = [row["name"] for row in results if row["exit"]]
    logging.info("Elapsed %.3f s. Failed %s", wall, failures)
    return int(bool(failures))


if __name__ == "__main__":
    sys.exit(main())
