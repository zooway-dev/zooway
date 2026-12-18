"""Bracket a passing plateau on a TPS grid, using only completed isolated trials."""
import json
import tempfile
from argparse import Namespace
from pathlib import Path

from benchmarks.capacity_runtime import cache_dir, cache_identity, disk_guard, execute, fingerprint
from benchmarks.sustained_pg_stats import save


def boundary(start, step, test):
    passed = failed = None
    rate, stride = start, step
    lowest = 1 + (start - 1) % step
    while True:
        if test(rate, 120):
            passed = rate
        else:
            failed = rate
        if passed is not None and failed is not None:
            if failed - passed <= step:
                return passed, failed
            rate = passed + max(1, (failed - passed) // (2 * step)) * step
        elif failed is None:
            rate += stride
            stride *= 2
        elif rate == lowest:
            return None, failed
        else:
            rate = max(lowest, rate - stride)
            stride *= 2


def one_sweep(options, shape, mode, transport, start):
    args = Namespace(**vars(options))
    args.topology, args.diagnostics, args.transport = shape, mode, transport
    args.output = options.output / f"{shape}-{mode}-{transport}"
    disk_guard(args)
    identity = cache_identity(args)
    manifest = cache_dir(args, identity) / "aot-check.json"
    args.output.mkdir(parents=True, exist_ok=True)
    if not manifest.is_file():
        training = Namespace(**vars(args))
        training.command = "train"
        training.output = Path(tempfile.mkdtemp(prefix="training-", dir=args.output)) / "train"
        execute(training)
    aot = json.loads(manifest.read_bytes())["aot"]
    profile = dict(configuration=identity, aot=aot, warmup=args.warmup, inflight=args.inflight,
                   workers=args.workers, captureHops=args.capture_hops, directControl=args.direct_control,
                   metricsInterval=args.metrics_interval, keepPg=args.keep_pg_on_pass, settleSeconds=args.settle_seconds)
    directory = args.output / fingerprint(profile)
    directory.mkdir(exist_ok=True)
    save(directory / "profile.json", profile)

    def test(rate, seconds):
        disk_guard(args)
        prefix = f"{rate}x{seconds}-"
        for finished in sorted(directory.glob(prefix + "*/run/result.json")):
            previous = json.loads(finished.read_bytes())
            if (previous["configuration"] == identity and previous["aot"] == aot
                    and previous["stages"]["score"]["tps"] == rate and previous["stages"]["score"]["seconds"] == seconds):
                return previous["passed"]
        trial = Namespace(**vars(args))
        trial.command, trial.tps, trial.seconds = "run", rate, seconds
        trial.output = Path(tempfile.mkdtemp(prefix=prefix, dir=directory)) / "run"
        return execute(trial)["passed"]

    highest, failed = boundary(start, args.step or (250 if mode == "off" else 100), test)
    report = dict(highest120s=highest, adjacentFailure120s=failed)
    if highest is not None and args.confirm_seconds:
        report.update(confirmationSeconds=args.confirm_seconds, confirmationPassed=test(highest, args.confirm_seconds))
    save(directory / "boundary.json", report)
    print(shape, mode, transport, json.dumps(report))
    return highest is not None and report.get("confirmationPassed", True)


def sweep(args):
    results = [one_sweep(args, *spec) for spec in args.spec]
    return 0 if all(results) else 1
