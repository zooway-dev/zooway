"""Join the request's Tomcat and JDBC clocks with PG's acquired-lock messages for the same backend."""
import json
import math
from collections import defaultdict
from wallet_lock_holders import summarize_holders, wallet_holders


def acquired_wallet_locks(log):
    acquired = {}
    for line in log.splitlines():
        parts = line.split("|", 2)
        if len(parts) != 3 or not parts[0].isdigit():
            continue
        pid, stamp, message = parts
        if "LOG:" in message:
            acquired.pop(pid, None)
            if " acquired " in message and " after " in message:
                duration = float(message.rsplit(" after ", 1)[1].split()[0])
                target = message.partition(" on transaction ")[2].split()
                xid = int(target[0]) if target and target[0].isdigit() else None
                acquired[pid] = (float(stamp) * 1000, duration, xid)
        elif "STATEMENT:" in message and pid in acquired:
            when, waited, xid = acquired.pop(pid)
            if "UPDATE billing_wallet SET" in message and "reserved=reserved+" in message:
                yield int(pid), when, waited, xid


def reserve_profile(root, sql, http, timings, log, first_eof, last_eof, owners):
    assert http.keys() == timings.keys()
    by_pid = defaultdict(list)
    rows = {}
    for rid, (borrow, total_sql, wallet, commit, pid, start, end, count, updates) in timings.items():
        assert updates == 1 and count > 1 and start <= end and total_sql >= wallet > 0
        by_pid[pid].append((start, end, rid))
        rows[rid] = {"http": http[rid], "pool": borrow / 1e6, "walletUpdate": wallet / 1e6, "loggedWalletLock": 0.,
                     "otherSql": (total_sql - wallet) / 1e6, "commit": commit / 1e6,
                     "remaining": http[rid] - (borrow + total_sql + commit) / 1e6, "statements": count}
    unmatched = 0
    waits = []
    for pid, stamp, duration, target in acquired_wallet_locks(log):
        candidates = [r for a, b, r in by_pid[pid] if a <= stamp <= b]
        if not candidates:
            candidates = [r for a, b, r in by_pid[pid] if a - 2 <= stamp <= b + 2]
        if len(candidates) == 1:
            rows[candidates[0]]["loggedWalletLock"] += duration
            waits.append((candidates[0], pid, stamp, duration, target))
        else:
            unmatched += 1
    ordered = sorted(rows.values(), key=lambda r: r["http"])
    tail = ordered[-math.ceil(len(rows) * .05):]
    def rounded(row):
        return {k: round(v, 3) for k, v in row.items()}
    with (root / "reserve-timings.jsonl").open("a", encoding="utf-8") as out:
        for rid, row in rows.items():
            out.write(json.dumps({"requestId": rid, **rounded(row)}) + "\n")
    samples = sql(f"""SELECT json_build_array(EXTRACT(EPOCH FROM sampled_at),
                     data#>>'{{control,hikariMain,acquireP99Ms}}',data#>>'{{control,hikariMain,pending}}')
                     FROM runtime_node_sample WHERE module='control' AND NOT deleted
                     AND sampled_at BETWEEN to_timestamp({first_eof - 1}) AND to_timestamp({last_eof + 1})
                     ORDER BY sampled_at""")
    return {"holders": summarize_holders(root, wallet_holders(sql, log), waits, rows, owners),
            "p95RequestMs": rounded(ordered[math.ceil(len(rows) * .95) - 1]),
            "slowest5PctMeanMs": rounded({k: sum(r[k] for r in tail) / len(tail) for k in tail[0]}),
            "matchedLockWaitMs": round(sum(r["loggedWalletLock"] for r in ordered), 2),
            "unmatchedLockNotices": unmatched, "poolSamples": [json.loads(line) for line in samples.splitlines()]}
