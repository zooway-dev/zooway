"""Train AOT, measure one isolated plateau, sweep its boundary, or summarize completed trials."""
import argparse
import os
import sys
from pathlib import Path


ROLES = ("gateway", "protocol", "control")
TRANSPORTS = ("epoll", "uring")
MODES = ("all", "errors", "off")
WORKLOADS = ("chat-json", "messages-chat-json", "chat-sse", "messages-chat-sse")


def positive(value):
    number = int(value)
    if number <= 0:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def environment(value):
    field, equals, raw = value.partition("=")
    role, colon, key = field.partition(":")
    if not colon:
        key, role = role, ""
    if role and role not in ROLES or colon and not role:
        raise argparse.ArgumentTypeError("unknown JVM role")
    if not equals or not key.isascii() or not key.isidentifier() or "\x00" in raw:
        raise argparse.ArgumentTypeError("expected [role:]KEY=VALUE")
    return role, key, raw


def role_env(items, role):
    values = {key: value for scope, key, value in items if not scope}
    values.update({key: value for scope, key, value in items if scope == role})
    return values


def spec(value):
    parts = value.split(":")
    if len(parts) != 4 or parts[0] not in ("A", "B", "C") or parts[1] not in MODES or parts[2] not in TRANSPORTS:
        raise argparse.ArgumentTypeError("expected topology:diagnostics:transport:tps")
    return *parts[:3], positive(parts[3])


def parse(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="command", required=True)
    for name in ("train", "run", "sweep"):
        cmd = actions.add_parser(name)
        for opt in ("jdk25", "pg-bin", "work", "output"):
            cmd.add_argument("--" + opt, type=Path, required=True)
        cmd.add_argument("--artifacts", type=Path, default=Path(__file__).resolve().parents[1])
        cmd.add_argument("--pg-work-dir", type=Path, help="Linux filesystem for disposable PostgreSQL clusters")
        cmd.add_argument("--backing-volume", type=Path)
        cmd.add_argument("--min-free-gib", type=positive, default=18)
        cmd.add_argument("--uring-libs", type=Path)
        cmd.add_argument("--env", type=environment, action="append", default=[])
        cmd.add_argument("--billing-shards", type=int, choices=range(1, 17), default=4)
        if name != "sweep":
            cmd.add_argument("--topology", required=True, choices=("A", "B", "C"))
            cmd.add_argument("--diagnostics", required=True, choices=MODES)
            cmd.add_argument("--transport", choices=TRANSPORTS, default="epoll")
            cmd.add_argument("--workload", choices=WORKLOADS, default=argparse.SUPPRESS,
                             help="compare native Chat and Messages converted to Chat, with --diagnostics off")
        if name != "train":
            cmd.add_argument("--settle-seconds", type=positive, default=900, help="maximum post-load ledger drain")
            cmd.add_argument("--warmup", choices=("ramp80", "fixed65", "short", "none"), default="ramp80")
            cmd.add_argument("--inflight", type=positive, default=16384)
            cmd.add_argument("--workers", type=positive, help="default: 1 paid, 4 off")
            cmd.add_argument("--capture-hops", action="store_true")
            cmd.add_argument("--direct-control", action="store_true")
            cmd.add_argument("--keep-pg-on-pass", action="store_true", help="keep raw PG and JSONL for a passing trial")
            cmd.add_argument("--prune-failed-raw", action="store_true",
                             help="remove raw PG and JSONL after publishing a failed trial's accounting result")
            cmd.add_argument("--metrics-interval", type=positive, help="seconds between optional raw scrapes")
        if name == "run":
            cmd.add_argument("--tps", type=positive, required=True)
            cmd.add_argument("--seconds", type=positive, default=120)
        if name == "sweep":
            cmd.add_argument("--spec", type=spec, action="append", required=True)
            cmd.add_argument("--step", type=positive, help="default: 100 paid, 250 off")
            cmd.add_argument("--confirm-seconds", type=positive)
    show = actions.add_parser("summarize")
    show.add_argument("directories", nargs="+", type=Path)
    show.add_argument("--format", choices=("json", "markdown", "both"), default="both")
    args = parser.parse_args(argv)
    if args.command == "summarize":
        return args
    for key, val in vars(args).items():
        if isinstance(val, Path):
            setattr(args, key, val.resolve())
    cases = args.spec if args.command == "sweep" else [(args.topology, args.diagnostics, args.transport, 0)]
    if hasattr(args, "workload"):
        if args.diagnostics != "off":
            parser.error("--workload requires --diagnostics off")
        if getattr(args, "direct_control", False) or getattr(args, "capture_hops", False):
            parser.error("--direct-control and --capture-hops require the original Chat SSE workload")
    if any(t == "uring" for _, _, t, _ in cases) != bool(args.uring_libs):
        parser.error("provide --uring-libs when using uring")
    if getattr(args, "capture_hops", False) and any(shape != "C" for shape, _, _, _ in cases):
        parser.error("--capture-hops requires topology C")
    if args.command == "sweep" and args.confirm_seconds is not None and args.confirm_seconds <= 120:
        parser.error("--confirm-seconds must extend the standard 120-second window")
    return args


def main(argv=None):
    args = parse(argv)
    if args.command == "summarize":
        from benchmarks.capacity_report import display
        display(args)
        return 0
    if not os.environ.get("LLMGW_BENCH_CGROUP"):
        raise SystemExit("Use sudo bash tests/run_sustained_billing.sh <ordinary-user> " + args.command + " [options]")
    if not __debug__:
        raise SystemExit("Capacity accounting requires Python assertions enabled")
    from benchmarks.capacity_runtime import execute
    if args.command == "sweep":
        from benchmarks.capacity_sweep import sweep
        return sweep(args)
    result = execute(args)
    return 0 if result.get("passed", True) else 1


if __name__ == "__main__":
    sys.dont_write_bytecode = True
    sys.exit(main())
