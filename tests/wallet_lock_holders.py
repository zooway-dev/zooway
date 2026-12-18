"""Measure the lifetime of a wallet row lock in the disposable benchmark database."""
import json
import math
from collections import defaultdict


def install_wallet_probe(sql):
    # AFTER UPDATE runs with the row already locked. Logging avoids adding a table write to the measured transaction.
    sql("""CREATE FUNCTION bench_wallet_write() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE LOG 'bench_wallet % % %', pg_current_xact_id(), NEW.team_id, extract(epoch FROM clock_timestamp());
            RETURN NULL;
        END $$;
        CREATE TRIGGER bench_wallet_write AFTER UPDATE ON billing_wallet
        FOR EACH ROW EXECUTE FUNCTION bench_wallet_write()""")


def wallet_holders(sql, log):
    holds = {}
    for line in log.splitlines():
        prefix, sep, message = line.partition('bench_wallet ')
        if not sep or not prefix.split('|', 1)[0].isdigit() or 'LOG:' not in prefix:
            continue
        xid, team, at = message.split()
        key = (int(xid), team)
        if key not in holds:
            holds[key] = dict(xid=int(xid), team=team, pid=int(prefix.split('|')[0]), first=float(at)*1000, updates=0)
        holds[key]['updates'] += 1
    if not holds:
        return []
    xids = ','.join(str(xid) for xid in sorted({x for x, _ in holds}))
    # A billing receipt and its wallet changes must share an XID. Source role and batch size come from that receipt.
    receipts = sql(f"""WITH tx AS (SELECT x::text::xid AS xid FROM unnest(ARRAY[{xids}]) x)
        SELECT json_build_array(tx.xid::text,extract(epoch FROM pg_xact_commit_timestamp(tx.xid)),
               s.stream,s.role,b.complete_events,b.start_offset)
        FROM tx LEFT JOIN report_batch b ON b.xmin=tx.xid LEFT JOIN report_source s ON s.id=b.source_id""")
    commits = {int(x): (at, stream, role, count, offset) for x, at, stream, role, count, offset
               in (json.loads(row) for row in receipts.splitlines())}
    for (xid, _), row in holds.items():
        at, stream, role, count, offset = commits[xid]
        assert at is not None, ('missing wallet commit', xid)
        row.update(end=at*1000, stream=stream, role=role, events=count, offset=offset)
        row['heldMs'] = round(row['end'] - row['first'], 3)
    return list(holds.values())


def summarize_holders(root, holds, waits, rows, owners):
    by_team = defaultdict(list)
    for h in holds:
        by_team[h['team']].append(h)
    slow = set(sorted(rows, key=lambda r: rows[r]['http'])[-math.ceil(len(rows)*.05):])
    edges = []
    for rid, pid, end, waited, xid in waits:
        for h in by_team[owners[rid]]:
            if h['pid'] == pid:
                continue
            overlap = min(end, h['end']) - max(end-waited, h['first'])
            if overlap > 0:
                edges.append(dict(requestId=rid, slow=rid in slow, xid=h['xid'], stream=h['stream'], role=h['role'],
                                  directXid=xid==h['xid'], overlapMs=round(overlap, 3), heldMs=h['heldMs']))
    for name, records in [('wallet-holders', holds), ('wallet-wait-edges', edges)]:
        with (root / (name+'.jsonl')).open('a', encoding='utf-8') as out:
            for row in records:
                out.write(json.dumps(row)+'\n')
    bills = sorted(h['heldMs'] for h in holds if h['stream']=='billing')
    slow_edges = [e for e in edges if e['slow'] and e['stream']=='billing']
    return dict(billingWalletTransactions=len(bills), billingHoldMedianMs=bills[(len(bills)-1)//2] if bills else 0,
                billingHoldP95Ms=bills[math.ceil(len(bills)*.95)-1] if bills else 0, billingHoldMaxMs=max(bills,default=0),
                slowRequests=len(slow), slowWithBillingHolder=len({e['requestId'] for e in slow_edges}),
                slowWithDirectBillingXid=len({e['requestId'] for e in slow_edges if e['directXid']}),
                slowWalletWaitMs=round(sum(rows[r]['loggedWalletLock'] for r in slow),2),
                slowBillingOverlapMs=round(sum(e['overlapMs'] for e in slow_edges),2))
