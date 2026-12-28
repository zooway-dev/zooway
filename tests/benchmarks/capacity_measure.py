"""Timed client arrivals, PG commit timestamps, spool growth and post-shutdown acceptance."""
import asyncio
import bisect
import math
import multiprocessing
import time
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from contextlib import nullcontext
from decimal import Decimal

from benchmarks import capacity_metrics
from benchmarks.capacity_ledger import check_wallet, diagnostic_events, incomplete_response_ids, incomplete_sales, ledger_snapshot
from benchmarks.capacity_load import arrivals
from benchmarks.capacity_runtime import disk_guard
from benchmarks.remote_sse_check import capture_loopback
from benchmarks.sustained_pg_stats import exact, qvalue, sample, save


def prepare(sql, mode):
    if mode == "off":
        return ledger_snapshot(sql)
    sql("CREATE EXTENSION pg_stat_statements; CREATE SCHEMA bench; "
        "CREATE TABLE bench.accepted(stage text NOT NULL, request_id text PRIMARY KEY)")
    return None


def warmup(profile, rate):
    if profile == "none":
        return ()
    if profile == "short":
        return (("warmLow", min(200, rate), 5),)
    if profile == "fixed65":
        return (("warmLow", 100, 20), ("warmHigh", 500, 45))
    return (("warm1", max(1, min(200, rate // 4)), 20), ("warm2", max(1, rate // 2), 30),
            ("warm3", max(1, rate * 3 // 4), 30))


def rates(stamps, start, seconds, tail):
    ordered = sorted(stamps)
    end = bisect.bisect_right(ordered, start + seconds)
    left = bisect.bisect_right(ordered, start + tail)
    return end / seconds, (end - left) / (seconds - tail)


def resource_summary(samples):
    first, last = samples[0], samples[-1]
    duration = last["time"] - first["time"]
    result = {}
    for name in ("pg", "driver", *first["roles"]):
        series = [s["roles"][name] if name in first["roles"] else s[name] for s in samples]
        result[name] = dict(cores=(series[-1]["cpuUsec"] - series[0]["cpuUsec"]) / (duration * 1e6),
                            peakMiB=max(s["memoryBytes"] for s in series) / 2**20,
                            swapBytes=max(s["swapBytes"] for s in series))
    return result


def backlog_growth(samples, start, seconds):
    late = [s for s in samples if start + seconds * .35 <= s["time"] <= start + seconds]
    if len(late) < 2:
        return None
    def increase(field):
        return sum(late[-1][field].values()) - sum(late[0][field].values())
    return increase("backlogBytes") / max(1, increase("spoolBytes"))


def acceptance(score, mode, audit):
    count = score["tps"] * score["seconds"]
    cutoff = .95 * score["tps"]
    growth = score["backlogGrowthFraction"]
    checks = dict(completeSse=score["successful"] == count, httpDeadline=score["httpByDeadlineTPS"] >= cutoff,
                  httpTail=score["httpTailTPS"] >= cutoff, backlog=growth is not None and growth < .05,
                  walletsReleased=audit["frozenWallets"] == 0, noDeadlocks=audit["deadlocks"] == 0)
    if "upstream" in score:
        checks["completeResponses"] = checks.pop("completeSse")
        checks["oneUpstreamPerRequest"] = score["oneUpstreamPerRequest"]
        checks["uniqueRequestIds"] = score["uniqueRequestIds"]
    if mode == "off":
        checks["noLedgerWrites"] = audit["financialRowsUnchanged"]
    else:
        account = score["accounts"]
        checks.update(ledgerTail=score["ledgerTailTPS"] is not None and score["ledgerTailTPS"] >= cutoff,
                      exactSales=account.get("sales") == count and audit["walletReconciled"],
                      threeReceipts=audit["wrongEvidenceCount"] == 0 and account.get("evidence") == 3 * count,
                      diagnostics=account.get("diagnosticsComplete", False))
        if mode == "all":
            checks["allNineEvents"] = audit["requestsWithAllNineEvents"] == count
    return checks


async def timed_load(args, groups, pids, sql, pool, port, key, rate, seconds, direct):
    workers = args.workers or (4 if args.diagnostics == "off" else 1)
    interval = min(5, seconds / 12)
    def observe():
        disk_guard(args)
        return sample(groups, pids, sql, args.output / "data")
    marks = [observe()]
    load = asyncio.create_task(arrivals(pool, workers, port, key, rate, seconds, args.inflight, direct,
                                        getattr(args, "workload", None)))
    while not load.done():
        await asyncio.wait((load,), timeout=interval)
        marks.append(await asyncio.to_thread(observe))
    start, rows = await load
    return start, rows, marks


def settle(sql, team, rows, initial, read, timeout):
    expected = initial - Decimal(".000168") * sum(r["ok"] for r in rows)
    due = time.monotonic() + timeout
    while True:
        balance = Decimal(sql(f"SELECT balance FROM billing_wallet WHERE team_id='{team}'"))
        mark = read()
        if not sum(mark["backlogBytes"].values()) and balance <= expected:
            return
        if time.monotonic() >= due:
            raise TimeoutError(f"Timed out reconciling balance {balance}, expected {expected}, backlog {mark['backlogBytes']}")
        time.sleep(.5)


def paid_score(score, sql, team, rows, label, mode, folder, tail):
    ids = incomplete_response_ids(rows)
    try:
        if score["successful"]:
            commits, account = exact(sql, team, rows, label, mode == "all", folder, require_diagnostics=False)
        else:
            commits, account = {}, dict(sales=0, evidence=0, diagnosticsComplete=False)
        account.update(incompleteHttp200Ids=ids, chargedIncomplete=incomplete_sales(sql, team, ids))
    except (AssertionError, ValueError) as error:
        commits, account = {}, dict(incompleteHttp200Ids=ids, auditError=str(error), diagnosticsComplete=False)
    _, ledger_tail = rates(commits.values(), score["startUnix"], score["seconds"], tail)
    score.update(accounts=account, ledgerTailTPS=ledger_tail)


def comparison_score(score, workload, good, mock):
    from benchmarks.capacity_conversation import one_per_call
    evidence = mock.command("chat_evidence", None)
    fields = ["queueMs", "sentMs", "headersMs", "bodyMs", "bodyBytes"]
    if workload.endswith("-sse"):
        fields.append("ttftMs")
    observed = {}
    for name in fields:
        values = [row[name] for row in good]
        observed[name] = {f"p{p}": qvalue(values, p) if values else None for p in (50, 95, 99)}
    score.update(upstream=evidence, oneUpstreamPerRequest=one_per_call(evidence, score["submitted"]),
                 uniqueRequestIds=len({r["id"] for r in good if r["id"]}) == len(good),
                 p95Ms=observed["bodyMs"]["p95"], p99Ms=observed["bodyMs"]["p99"],
                 percentiles=observed)


def gc_pauses(path, score):
    # JDK 25 logs both start and end. Only completed pauses carry the duration in ms.
    start = score["startUnix"] * 1000
    end = start + score["seconds"] * 1000
    pauses, full = [], 0
    with path.open() as lines:
        for line in lines:
            if " Pause " not in line or not line.rstrip().endswith("ms"):
                continue
            stamp = int(line.split("ms]", 1)[0].rsplit("[", 1)[1])
            if start <= stamp < end:
                pauses.append(float(line.split()[-1][:-2]))
                full += int(" Pause Full " in line)
    return dict(count=len(pauses), full=full, totalMs=round(sum(pauses), 3), maxMs=max(pauses, default=0))


def stage(args, groups, sql, team, procs, pool, port, key, label, rate, seconds, direct=False, mock=None):
    folder = args.output / label
    folder.mkdir()
    pids = {role: proc.pid for role, proc in procs.items()}
    paid = args.diagnostics != "off" and not direct
    initial = Decimal(sql(f"SELECT balance FROM billing_wallet WHERE team_id='{team}'")) if paid else None
    workload = getattr(args, "workload", None)
    if workload:
        mock.command("expect_chat", rate * seconds)
    start, rows, marks = asyncio.run(timed_load(args, groups, pids, sql, pool, port, key, rate, seconds, direct))
    save(folder / "responses.json", rows)
    save(folder / "samples.json", marks)
    good = [r for r in rows if r["ok"]]
    window = min(5, max(1, seconds // 12))
    tail = max(0, (math.ceil(seconds * .35 / window) - 1) * window) if paid else seconds / 2
    deadline, late = rates([r["finished"] for r in good], start, seconds, tail)
    latencies = [] if workload else [(r["finished"] - r["sent"]) * 1000 for r in good]
    during = [s for s in marks if start <= s["time"] <= start + seconds]
    score = dict(tps=rate, seconds=seconds, startUnix=start, submitted=len(rows), successful=len(good),
                 errors=dict(Counter(r["error"] for r in rows if not r["ok"])), httpByDeadlineTPS=deadline,
                 httpTailTPS=late, ledgerTailTPS=None, p95Ms=qvalue(latencies, 95) if latencies else None,
                 p99Ms=qvalue(latencies, 99) if latencies else None, backlogGrowthFraction=backlog_growth(marks, start, seconds),
                 resources=resource_summary(during if len(during) >= 2 else marks))
    if workload:
        comparison_score(score, workload, good, mock)
    if paid:
        settle(sql, team, rows, initial, lambda: sample(groups, pids, sql, args.output / "data"), args.settle_seconds)
        paid_score(score, sql, team, rows, label, args.diagnostics, folder, tail)
    print(f"{label}: {len(good)}/{len(rows)} {workload or 'SSE'}, cutoff={deadline:.2f}, tail={late:.2f}, ledger={score['ledgerTailTPS']}", flush=True)
    return score


def measure(args, groups, sql, team, key, port, procs, ports, token, mock):
    stages = {}
    with ProcessPoolExecutor(args.workers or (4 if args.diagnostics == "off" else 1),
                             mp_context=multiprocessing.get_context("spawn")) as pool:
        def run(label, rate, seconds, direct=False):
            return stage(args, groups, sql, team, procs, pool, mock.server_port if direct else port,
                         key, label, rate, seconds, direct, mock)
        plan = warmup(args.warmup, args.tps)
        for label, rate, seconds in plan:
            warm = stages[label] = run(label, rate, seconds)
            if getattr(args, "workload", None) and (not warm["oneUpstreamPerRequest"] or not warm["uniqueRequestIds"]
                                                   or warm["successful"] != rate * seconds):
                raise RuntimeError(f"Invalid comparison warmup {label}: {warm}")
            if (warm["successful"] < .99 * rate * seconds or warm["httpTailTPS"] < .9 * rate or
                    warm.get("accounts", {}).get("incompleteHttp200Ids") or
                    (label == plan[-1][0] and args.diagnostics != "off" and warm["ledgerTailTPS"] < .9 * rate)):
                raise RuntimeError(f"Invalid warmup {label}: {warm}")
        capture = capture_loopback(args.output, port, ports["protocol"], args.seconds, args.jdk25, procs) if args.capture_hops else nullcontext()
        with capacity_metrics.record(args.output, ports, token, args.metrics_interval) as metrics, capture:
            stages["score"] = run("score", args.tps, args.seconds)
        if args.direct_control:
            stages["direct"] = run("direct", args.tps, 30, True)
    return dict(stages=stages, metrics=metrics, warmup=args.warmup, inflight=args.inflight,
                workers=args.workers or (4 if args.diagnostics == "off" else 1))


def reconcile(result, sql, team, before):
    mode = result["configuration"]["diagnostics"]
    score = result["stages"]["score"]
    audit = dict(frozenWallets=int(sql("SELECT count(*) FROM billing_wallet WHERE reserved <> 0")),
                 deadlocks=int(sql("SELECT deadlocks FROM pg_stat_database WHERE datname=current_database()")))
    if mode == "off":
        audit["financialRowsUnchanged"] = before == ledger_snapshot(sql)
    else:
        try:
            audit["wallet"] = check_wallet(sql, team, 0, result["stages"])
            audit["walletReconciled"] = True
        except (ValueError, AssertionError) as error:
            audit.update(walletReconciled=False, walletError=str(error))
        audit["wrongEvidenceCount"] = int(sql("""SELECT count(*) FROM (SELECT b.request_id
            FROM bench.accepted b LEFT JOIN billing_evidence e ON e.request_id=b.request_id AND NOT e.deleted
            WHERE b.stage='score' GROUP BY b.request_id HAVING count(e.request_id) <> 3) wrong"""))
        if mode == "all":
            audit.update(diagnostic_events(sql, "score", score["successful"]))
    gates = acceptance(score, mode, audit)
    result.update(audit=audit, checks=gates, passed=all(gates.values()))
