"""Partition compiled tests by class and reconcile CI receipts without uploading raw Surefire XML."""
import argparse
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree


SHARDS = ("control-1", "control-2", "other")
SMOKES = ("billing", "providers", "operations", "media")
# Current unittest counts. A successful but narrower method selection must not silently pass.
SMOKE_MINIMUMS = {
    "billing_spool": 4, "managed_provider_keys": 2, "provider_runtime": 1, "realtime_concurrency": 1,
    "kimi_batch": 2, "kimi_batch_billing": 1, "payment_channel": 2, "ops_identity": 1,
    "ops_wallet": 1, "ops_pricing": 1, "ops_finance": 1, "bailian_realtime": 2,
    "media_prepaid": 1, "specialized_inference": 1, "enterprise_login": 2, "social_oauth": 1,
    "wallet_safety": 2,
}
# Previous CI seconds scaled by each class's measured change with schema reuse.
# These five weights affect placement only. A missing hint never skips a class.
SLOW = {"OperatorAccountsTest": 140, "PostgresReportingTest": 130, "BillingLedgerTest": 55,
        "UserLifecycleTest": 115, "PrepaidWalletTest": 25}
ENVIRONMENT_SKIPS = {
    "org.zooway.common.metrics.HostTcpMetricTest": {
        "forcibly stopping the JVM releases its working directory and the native sampler exits within six seconds(Path)"
    },
    "org.zooway.control.storage.LedgerStorageTest": {
        "installed utility rewrites the free leaves and reports the leaf held by a reader as skipped"
    },
    "org.zooway.control.observability.ElasticHistorySearchTest": {
        "team or key scopes restrict popular terms and old body budgets before matching",
        "new outbound deltas use phrase postings while old whole-envelope entries are verified against their source",
        "admin archive team filter applies before Elasticsearch limit and search after",
        "date targets include late writes and phrase hits belong to the matching frame",
    },
}


def split(lines):
    cases = [tuple(line.split("\t")) for line in lines]
    if len(set(cases)) != len(cases):
        raise ValueError("Duplicate compiled JUnit invocation")
    if {module for module, _, _ in cases} != {"control", "common", "protocol", "gateway"}:
        raise ValueError("Expected compiled tests in all four modules")
    counts = Counter(name for module, name, _ in cases if module == "control")
    # Other classes mix short data resets with independent migrations.
    weights = {name: SLOW.get(name.rpartition(".")[2], count * 3) for name, count in counts.items()}
    load = dict.fromkeys(SHARDS[:2], 0)
    owner = {}
    for name in sorted(counts, key=lambda n: (-weights[n], n)):
        shard = min(load, key=load.get)
        owner[name] = shard
        load[shard] += weights[name]
    if not all(load.values()):
        raise ValueError("Empty Control shard")
    plan = {shard: set() for shard in SHARDS}
    for module, name, method in cases:
        shard = owner[name] if module == "control" else "other"
        plan[shard].add((module, name, method))
    return plan


def prepare(plan_file):
    plan = split(plan_file.read_text(encoding="utf-8").splitlines())
    for shard in SHARDS[:2]:
        names = sorted({name for _, name, _ in plan[shard]})
        print(f"{shard}: {len(names)} classes, {len(plan[shard])} tests")
        if shard == "control-1":
            path = plan_file.with_name("control-1.txt")
            path.write_text("".join(name.replace(".", "/") + ".java\n" for name in names), encoding="utf-8")


def report(root, shard):
    modules = ("common", "protocol", "gateway") if shard == "other" else ("control",)
    for module in modules:
        for path in sorted((root / module / "target/surefire-reports").glob("TEST-*.xml")):
            for case in ElementTree.parse(path).findall("testcase"):
                if case.find("error") is not None or case.find("failure") is not None:
                    raise ValueError(f"Failed test in {path}: {case.attrib['name']}")
                status = "skip" if case.find("skipped") is not None else "pass"
                yield "\t".join((module, case.attrib["classname"], case.attrib["name"], status))


def verify_shard(expected, shard, lines):
    seen, skipped = set(), 0
    for line in lines:
        module, name, method, status = line.split("\t")
        case = (module, name, method)
        if case in seen or case not in expected:
            raise ValueError(f"{shard}: duplicate or unexpected test: {case}")
        seen.add(case)
        if status == "skip" and module == "control" and method in ENVIRONMENT_SKIPS.get(name, ()):
            skipped += 1
        elif status != "pass":
            raise ValueError(f"{shard}: unexpected {status}: {case}")
    if not seen or expected - seen:
        raise ValueError(f"{shard}: missing tests: {sorted(expected - seen)[:5]}")
    return len(seen) - skipped, skipped


def smoke_receipt(commands, output):
    # Match each unchanged CLI invocation to a nonempty Python unittest result, including the sudo lane.
    scripts = [line.partition("python3 -B tests/")[2].split()[0] for line in commands
               if "python3 -B tests/" in line and not line.lstrip().startswith("#")]
    counts = []
    successes = 0
    for line in output:
        if line.startswith("Ran ") and " in " in line:
            counts.append(int(line.split()[1]))
        if line.strip() == "OK":
            successes += 1
    if not scripts or successes != len(scripts) or len(counts) != len(scripts) or min(counts) < 1:
        raise ValueError(f"Expected {len(scripts)} nonempty smoke runs, got {counts}, {successes} OK")
    return [f"{script}\t{count}" for script, count in zip(scripts, counts)]


def verify_smokes(root):
    seen = set()
    total = 0
    for lane in SMOKES:
        lines = (root / f"smoke-{lane}.txt").read_text(encoding="utf-8").splitlines()
        if not lines:
            raise ValueError(f"Empty smoke lane: {lane}")
        for line in lines:
            script, count = line.split("\t")
            name = script.removesuffix("_smoke.py")
            if not script.endswith("_smoke.py") or name in seen or name not in SMOKE_MINIMUMS:
                raise ValueError(f"Invalid smoke result: {line}")
            if int(count) < SMOKE_MINIMUMS[name]:
                raise ValueError(f"{script}: expected at least {SMOKE_MINIMUMS[name]} tests, got {count}")
            seen.add(name)
            total += int(count)
    if seen != SMOKE_MINIMUMS.keys():
        raise ValueError(f"Missing smoke commands: {sorted(SMOKE_MINIMUMS.keys() - seen)}")
    print(f"- Smoke: {total} tests across {len(seen)} commands in four lanes")


def verify(root):
    plan = split((root / "tests.tsv").read_text(encoding="utf-8").splitlines())
    total = skips = 0
    for shard, expected in plan.items():
        lines = (root / f"{shard}.tsv").read_text(encoding="utf-8").splitlines()
        passed, skipped = verify_shard(expected, shard, lines)
        print(f"- {shard}: {len({name for _, name, _ in expected})} classes, {passed} passed, {skipped} skipped")
        total += passed
        skips += skipped
    if total < 883 or skips > 6:
        raise ValueError(f"JUnit regression: {total} passed, {skips} skipped")
    verify_smokes(root)
    print(f"- JUnit: {total} passed, {skips} environment skips, no missing or duplicate tests")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True, dest="command")
    commands.add_parser("split").add_argument("plan", type=Path)
    commands.add_parser("report").add_argument("shard", choices=SHARDS)
    smoke = commands.add_parser("smoke")
    smoke.add_argument("commands", type=Path)
    smoke.add_argument("log", type=Path)
    commands.add_parser("verify").add_argument("receipts", type=Path)
    args = parser.parse_args()
    if args.command == "split":
        prepare(args.plan)
    elif args.command == "report":
        for result in report(Path.cwd(), args.shard):
            print(result)
    elif args.command == "smoke":
        with args.log.open(encoding="utf-8", errors="replace") as log:
            for result in smoke_receipt(args.commands.read_text(encoding="utf-8").splitlines(), log):
                print(result)
    else:
        verify(args.receipts)
