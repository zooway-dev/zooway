"""Observe the private native PG and independently capped JVMs. Financial completion uses commit time."""
import bisect
import json
import math
import os
import statistics
import time
import uuid
from collections import Counter
from contextlib import contextmanager
from decimal import Decimal
from pathlib import Path


def save(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def qvalue(values, p):
    if not values:
        return 0
    return round(sorted(values)[math.ceil(len(values) * p / 100) - 1], 3)


def configure_groups(root, count, *, distributed=False, shared=False):
    # Pick one CPU per kernel-reported core, keeping its SMT siblings out of other groups.
    cores = {}
    allowed = set()
    for span in (root/"cpuset.cpus.effective").read_text().strip().split(","):
        first, _, last = span.partition("-")
        allowed.update(range(int(first), int(last or first)+1))
    for cpu in sorted(allowed):
        topology = Path(f"/sys/devices/system/cpu/cpu{cpu}/topology")
        core = tuple((topology / k).read_text().strip() for k in ("physical_package_id", "core_id"))
        cores.setdefault(core, cpu)
    cpus = list(cores.values())
    budgets = 1 if shared else (4 if distributed else 2)
    if len(cpus) < budgets * count + 1:
        raise ValueError(f"Need distinct core groups for PG, apps and load generator, available {cpus}")
    sets = {"pg": cpus[:count], "app": cpus[count:2*count], "driver": cpus[2*count:]}
    if shared:
        sets = {"shared": cpus[:count], "driver": cpus[count:]}
    if distributed:
        # Linux hybrid PMUs identify the capable CPUs on bare metal. A hypervisor may hide
        # the PMU and expose only a virtual core topology; preserve that distinction in limits.json.
        p_core_list = Path("/sys/devices/cpu_core/cpus")
        if p_core_list.exists():
            primary = set()
            for span in p_core_list.read_text().strip().split(","):
                first, _, last = span.partition("-")
                primary.update(range(int(first), int(last or first) + 1))
            if sum(cpu in primary for cpu in cpus) < 4*count:
                raise ValueError("Insufficient distinct performance cores for four service budgets")
            cpus.sort(key=lambda cpu: cpu not in primary)
        sets = {"pg": cpus[:count], "app": cpus[count:4*count], "driver": cpus[4*count:]}
        for index, role in enumerate(("gateway", "protocol", "control"), 1):
            sets["app/"+role] = cpus[index*count:(index+1)*count]
    for role, values in sets.items():
        group = root / role
        (group / "cpuset.cpus").write_text(",".join(map(str, values)))
        if role != "driver":
            (group / "cpu.max").write_text(f"{len(values)*100000} 100000")
            (group / "memory.max").write_text(str(len(values) * 2 * 1024**3))
    return {role: {k: (root / role / k).read_text().strip()
                   for k in ("cpuset.cpus.effective", "cpu.max", "memory.max")} for role in sets}


@contextmanager
def start_in(root, role):
    # Only launchers move. Their PG/JVM children stay in the target group, probes return to the driver.
    pid = str(os.getpid())
    (root / role / "cgroup.procs").write_text(pid)
    try:
        yield
    finally:
        (root / "driver/cgroup.procs").write_text(pid)


def group_stat(directory):
    cpu = dict(line.split() for line in (directory / "cpu.stat").read_text().splitlines())
    io = Counter()
    for device in (directory / "io.stat").read_text().splitlines():
        for pair in device.split()[1:]:
            key, n = pair.split("=")
            io[key] += int(n)
    result = dict(cpuUsec=int(cpu["usage_usec"]), readBytes=io["rbytes"], writeBytes=io["wbytes"],
                  throttledUsec=int(cpu.get("throttled_usec",0)),memoryBytes=int((directory / "memory.current").read_text()))
    if directory.name == "pg":
        # One shared PostgreSQL buffer can be mapped into every backend. Summing their RSS
        # double counts it. smaps_rollup/Pss counts each shared page proportionally.
        pss, rss = 0, 0
        for pid in (directory/"cgroup.procs").read_text().split():
            try:
                with Path(f"/proc/{pid}/smaps_rollup").open() as mem:
                    for line in mem:
                        if line.startswith("Pss:"):
                            pss += int(line.split()[1])*1024
                        if line.startswith("Rss:"):
                            rss += int(line.split()[1])*1024
            except (FileNotFoundError, ProcessLookupError, StopIteration):
                pass  # A completed backend may disappear between the two proc reads.
        result["processPssBytes"] = pss
        result["processRssBytes"] = rss
    result["swapBytes"] = int((directory/"memory.swap.current").read_text())
    return result


def resident(pids):
    result = {}
    for role, pid in pids.items():
        stat = Path(f"/proc/{pid}/status").read_text().splitlines()
        rss = next(line.split()[1] for line in stat if line.startswith("VmRSS:"))
        result[role] = int(rss) * 1024
    return result


def local_offsets(root):
    sizes = Counter()
    for file in root.rglob("*.jsonl"):
        stream = file.name.partition(".")[0]
        if stream.startswith("billing-") and stream[8:].isdigit():
            stream = "billing"
        if stream in ("billing", "inference", "trace", "usage"):
            try:
                source = file.relative_to(root).parts[0]
                sizes[source+"/"+stream] += file.stat().st_size
            except FileNotFoundError:
                pass  # A concurrently sealed file is visible on the next pass.
    return sizes


def sample(groups, pids, sql, root):
    pg = json.loads(sql("""/*bench_resource_sample*/ WITH clients AS MATERIALIZED (
        SELECT state,wait_event_type,wait_event,query FROM pg_stat_activity WHERE datname=current_database()
           AND backend_type='client backend' AND pid<>pg_backend_pid())
        SELECT json_build_object(
        'wal',pg_wal_lsn_diff(pg_current_wal_insert_lsn(),'0/0'),
        'bgwriter',(SELECT json_build_object('timed',checkpoints_timed,'requested',checkpoints_req,
                   'checkpointBuffers',buffers_checkpoint,'checkpointWriteMs',checkpoint_write_time,
                   'checkpointSyncMs',checkpoint_sync_time) FROM pg_stat_bgwriter),
        'backends',count(*),'active',count(*) FILTER (WHERE state='active'),
        'lockWait',count(*) FILTER(WHERE wait_event_type='Lock'),
        'waits',(SELECT coalesce(json_object_agg(kind,n),'{}') FROM (
           SELECT coalesce(wait_event_type,'running')||'/'||coalesce(wait_event,'CPU or runnable') kind,count(*) n
           FROM clients WHERE state='active' GROUP BY 1) grouped),
        'lockSql',(SELECT coalesce(json_object_agg(kind,n),'{}') FROM (
           SELECT CASE WHEN query ILIKE '%billing_prepaid_lease%' THEN 'prepaid_lease'
                 WHEN query ILIKE '%billing_wallet%' THEN 'wallet'
                 WHEN query ILIKE '%report_source%' THEN 'report_source'
                 WHEN query ILIKE '%billing_request%' THEN 'billing_request' ELSE 'other' END kind,count(*) n
           FROM clients WHERE wait_event_type='Lock' GROUP BY 1) grouped),
        'confirmedBytes',(SELECT coalesce(json_object_agg(stream,n),'{}') FROM
           (SELECT role||'/'||stream stream,sum(confirmed_offset) n FROM report_source
            WHERE NOT deleted GROUP BY role,report_source.stream) x))
        FROM clients"""))
    produced = local_offsets(root)
    swap = {}
    for line in Path("/proc/vmstat").read_text().splitlines():
        key, value = line.split()
        if key in ("pswpin", "pswpout"):
            swap[key] = int(value)
    roles = {}
    for role, pid in pids.items():
        group = groups/"app"/role
        if not group.exists():
            group = groups/"app"
        info = group_stat(group)
        with Path(f"/proc/{pid}/smaps_rollup").open() as mem:
            info["processPssBytes"] = next(int(line.split()[1])*1024 for line in mem if line.startswith("Pss:"))
        roles[role] = info
    driver = (groups.parent if groups.name == "shared" else groups)/"driver"
    return dict(time=time.time(), db=pg, spoolBytes=produced, roles=roles, driver=group_stat(driver),
                backlogBytes={k: max(0,v-pg["confirmedBytes"].get(k,0)) for k,v in produced.items()},
                pg=group_stat(groups / "pg"), app=group_stat(groups / "app"), jvmRss=resident(pids),hostSwapPages=swap)


def top_sql(sql, leaf):
    statements = json.loads(sql("""SELECT coalesce(json_agg(row_to_json(x)),'[]'::json) FROM (
        SELECT queryid::text,calls,rows,round(total_exec_time::numeric,2) AS total_ms,
          round((total_exec_time*100/nullif(sum(total_exec_time) OVER (),0))::numeric,2) AS share_pct,
          sum(calls) OVER () AS all_calls,round(sum(total_exec_time::numeric) OVER (),2) AS all_elapsed_ms,
          round(mean_exec_time::numeric,4) AS mean_ms,shared_blks_read,shared_blks_written,
          round(blk_read_time::numeric,2) AS data_read_ms,round(blk_write_time::numeric,2) AS data_write_ms,
          wal_bytes::text, left(translate(query,chr(10)||chr(13),'  '),1200) AS query
        FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
          AND query NOT LIKE '/*bench%' AND query NOT LIKE '%pg_stat_statements%'
        ORDER BY total_exec_time DESC LIMIT 30) x"""))
    save(leaf / "top-sql.json", statements)
    return statements


def jvm_samples(sql, started, ended):
    # BufferPoolMXBean covers JDK direct buffers; Netty reports its own allocator separately.
    # They can overlap and must not be added. The node reporter timestamps the original sample.
    return json.loads(sql(f"""/*bench_jvm*/ SELECT coalesce(json_agg(row_to_json(x)),'[]') FROM (
      SELECT module,count(*) AS samples,max((data#>>'{{jvm,heapUsedMb}}')::numeric) AS heap_used_mib,
      max((data#>>'{{jvm,nonHeapUsedMb}}')::numeric) AS non_heap_used_mib,
      max((data#>>'{{jvm,offHeap,direct,usedMb}}')::numeric) AS direct_mib,
      max((data#>>'{{netty,allocator,usedDirectMb}}')::numeric) AS netty_direct_mib,
      max((data#>>'{{control,hikariMain,active}}')::int) AS hikari_main_active_peak,
      round(avg((data#>>'{{control,hikariMain,active}}')::numeric),2) AS hikari_main_active_mean
      FROM runtime_node_sample WHERE sampled_at>=to_timestamp({float(started)})
       AND sampled_at<to_timestamp({float(ended)}) AND NOT deleted GROUP BY module ORDER BY module) x"""))


def upload_transactions(sql, start, duration, *, billing_shards=False):
    # report_batch.accepted_at defaults to now() (transaction start in PostgreSQL). xmin
    # gives its actual commit. The intersection is the portion of the measured plateau
    # during which Control was in the database transaction serving this source.
    left, right = start + duration*.35, start + duration
    return json.loads(sql(f"""/*bench_postload_batchtime*/ WITH bounds AS (
       SELECT to_timestamp({float(left)}) lo,to_timestamp({float(right)}) hi
    ), tx AS MATERIALIZED (
       SELECT s.role,s.stream,substr(s.segment,1,1) shard,b.complete_events,b.accepted_at began,pg_xact_commit_timestamp(b.xmin) AS committed
         FROM report_batch b JOIN report_source s ON s.id=b.source_id,bounds
        WHERE b.accepted_at<hi AND b.accepted_at>=lo-interval '30 minutes' AND NOT b.deleted
    ) SELECT coalesce(json_agg(row_to_json(x)),'[]') FROM (
       SELECT role,stream,{('shard,' if billing_shards else '')}count(*) batches,round(avg(complete_events),2) events_per_batch,
          round((percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM committed-began)*1000))::numeric,2) tx_p95_ms,
          round(sum(extract(epoch FROM least(committed,hi)-greatest(began,lo)))/{float(right-left)},3) transaction_fraction
       FROM tx,bounds WHERE committed>lo AND began<hi {"AND stream='billing'" if billing_shards else ''}
       GROUP BY role,stream{',shard' if billing_shards else ''} ORDER BY role,stream{',shard' if billing_shards else ''}) x"""))


def exact(sql, team, rows, label, trace, folder, *, require_diagnostics=True):
    ids = [str(uuid.UUID(x["id"])) for x in rows if x["ok"]]
    assert len(ids) == len(set(ids)) and label.isalnum()
    if not ids:
        raise ValueError("No successful SSE to reconcile")
    sql("COPY bench.accepted(stage,request_id) FROM STDIN;\n" +
        "".join(f"{label}\t{rid}\n" for rid in ids) + "\\.\n")
    # Join actual client IDs; eliminate weekly leaves before the point lookups on large production tables.
    data = sql(f"""/*bench_postload_ledger*/ SELECT e.request_id,extract(epoch FROM pg_xact_commit_timestamp(e.xmin)),
          e.amount,r.hold_amount,r.hold_max_output_tokens,r.hold_state,r.sale_amount,r.sale_status,
          (r.hold_lease_id<>'00000000-0000-0000-0000-000000000000'),a.purchase_status,
          a.cache_hit,a.cache_miss,a.output_tokens
        FROM bench.accepted s JOIN billing_wallet_entry e ON e.ledger_week=billing_uuid_week(s.request_id)
          AND e.reference=s.request_id AND e.team_id='{uuid.UUID(team)}' AND e.kind='sale' AND NOT e.deleted
        JOIN billing_request r ON r.request_id=e.request_id AND r.ledger_week=e.ledger_week
        JOIN billing_attempt a ON a.request_id=e.request_id AND a.ledger_week=e.ledger_week
        WHERE s.stage='{label}'""")
    commits = {}
    leased = 0
    for line in data.splitlines():
        rid, stamp, amount, hold, cap, status, sale, kind, lease, purchase, hit, miss, output = line.split("|")
        assert rid not in commits and stamp and kind == purchase == "priced" and status == "settled", line
        assert Decimal(sale) == -Decimal(amount) == Decimal(".000168")
        assert Decimal(hold) == Decimal(".000640") and cap == "16", line
        assert (hit,miss,output)==("80","20","12"),line
        commits[rid] = float(stamp)
        leased += lease == "t"
    assert set(commits) == set(ids), (len(commits),len(ids))
    # Also verify the report/full-body contract after the timed writers have caught up.
    text = sql(f"""/*bench_postload_diagnostics*/ WITH s AS MATERIALIZED
       (SELECT request_id FROM bench.accepted WHERE stage='{label}')
       SELECT (SELECT count(*) FROM s JOIN report_model_request r USING(request_id) WHERE r.finished AND NOT r.deleted),
       (SELECT count(DISTINCT i.request_id) FROM s JOIN report_inference_piece i USING(request_id) WHERE NOT i.deleted),
       (SELECT count(*) FROM s JOIN billing_evidence e USING(request_id) WHERE NOT e.deleted),
       (SELECT count(DISTINCT t.request_id) FROM s JOIN report_trace_event t USING(request_id) WHERE NOT t.deleted)""")
    summaries, bodies, evidence, traces = map(int, text.split("|"))
    assert evidence == len(ids)*3, text
    diagnostics_complete = (summaries, bodies, traces) == (len(ids),len(ids) if trace else 0,len(ids) if trace else 0)
    if require_diagnostics:
        assert diagnostics_complete, text
    balance,reserved,leases,unsettled = map(Decimal,sql(f"""/*bench_postload_wallet*/ SELECT
       w.balance,w.reserved,(SELECT coalesce(sum(amount-transferred-released),0) FROM billing_prepaid_lease
          WHERE team_id=w.team_id AND currency=w.currency AND NOT forced AND NOT deleted),
       (SELECT coalesce(sum(hold_amount),0) FROM billing_request r WHERE r.hold_team_id=w.team_id
          AND r.hold_state IN ('held','review') AND NOT r.hold_deleted AND NOT r.deleted)
       FROM billing_wallet w WHERE w.team_id='{uuid.UUID(team)}'""").split("|"))
    assert reserved == leases + unsettled and not unsettled, (balance,reserved,leases,unsettled)
    with (folder/"request-times.jsonl").open("w") as file:
        for row in rows:
            file.write(json.dumps(dict(row,commit=commits.get(row["id"])),separators=(",",":")) + "\n")
    return commits, dict(sales=len(ids),attempts=len(ids),leased=leased,strict=len(ids)-leased,
                         debited=str(Decimal(".000168")*len(ids)),evidence=evidence,requests=summaries,
                         bodyRequests=bodies,traceRequests=traces,diagnosticsComplete=diagnostics_complete,balance=str(balance),
                         reserved=str(reserved),remainingLeases=str(leases),unsettled=str(unsettled))


def summarize(start, duration, rate, rows, commits, samples, interval=5):
    good = [r for r in rows if r["ok"]]
    responses = sorted(r["finished"] for r in good)
    billed = sorted(commits.values())
    offered = sorted(r["sent"] for r in rows if r["sent"] is not None)
    end = max(start+duration, responses[-1], billed[-1])
    curve = []
    for sec in range(interval, math.ceil((end-start)/interval)*interval+1, interval):
        t = start + sec
        offered_n = bisect.bisect_right(offered,t)
        resp = bisect.bisect_right(responses,t)
        written = bisect.bisect_right(billed,t)
        curve.append(dict(second=sec, offered=offered_n,responses=resp,commits=written,
                          responseMinusCommitted=resp-written,
                          httpTPS=round((resp-(curve[-1]["responses"] if curve else 0))/interval,2),
                          ledgerTPS=round((written-(curve[-1]["commits"] if curve else 0))/interval,2)))
    # Allow signed latency: the two machines are on one clock and a tiny fraction can bill before the client finishes reading.
    delays = [(commits[r["id"]] - r["finished"])*1000 for r in good]
    late_tail = [s for s in curve if duration * .35 <= s["second"] <= duration]
    saturated = [s["ledgerTPS"] for s in curve if s["responseMinusCommitted"] > rate*2 and s["commits"]]
    begin, finish = samples[0], samples[-1]
    seconds = finish["time"]-begin["time"]
    resources = {}
    for role in ("pg","app"):
        first, last = begin[role], finish[role]
        resources[role] = dict(avgCores=round((last["cpuUsec"]-first["cpuUsec"])/seconds/1e6,3),
                               peakCgroupMiB=round(max(s[role]["memoryBytes"] for s in samples)/2**20,1),
                               writtenMiB=round((last["writeBytes"]-first["writeBytes"])/2**20,2))
    resources["pg"]["peakProcessPssMiB"] = round(max(s["pg"]["processPssBytes"] for s in samples)/2**20,1)
    steady = sum(s["ledgerTPS"] for s in late_tail)/len(late_tail)
    return dict(offeredTPS=len(rows)/duration, httpByDeadlineTPS=round(bisect.bisect_right(responses,start+duration)/duration,2),
                hostSwapPageDelta={k:finish["hostSwapPages"][k]-v for k,v in begin["hostSwapPages"].items()},
                submitted=len(offered), generatorMissed=len(rows)-len(offered),
                successful=len(good), failed=len(rows)-len(good), target=rate, seconds=duration,
                httpTPSWhileOffered=round(sum(s["httpTPS"] for s in late_tail)/len(late_tail),2),
                ledgerTPSWhileOffered=round(steady,2), saturatedLedgerTPS=round(statistics.median(saturated),2) if saturated else None,
                finalFiveSecondWindows=late_tail[-4:], catchupAfterLastResponseSeconds=round(max(0,billed[-1]-responses[-1]),3),
                allStreamsObservedCaughtUpSeconds=round(max(0,samples[-1]["time"]-responses[-1]),3),
                responseMs={p:qvalue([1000*(r["finished"]-r["sent"]) for r in good],p) for p in (50,95,99)},
                responseToCommitMs={p:qvalue(delays,p) for p in (50,95,99)},
                launchDelayMsP99=qvalue([(r["sent"]-r["planned"])*1000 for r in rows if r["sent"] is not None],99),
                httpErrors=Counter(r["error"] for r in rows if not r["ok"]),
                pgWalMiB=round((finish["db"]["wal"]-begin["db"]["wal"])/2**20,2),
                resources=resources, peakPGConnections=max(s["db"]["backends"] for s in samples),
                peakPGActive=max(s["db"]["active"] for s in samples), peakPGWaitingLock=max(s["db"]["lockWait"] for s in samples),
                peakJvmRssMiB={role:round(max(s["jvmRss"][role] for s in samples)/2**20,1) for role in begin["jvmRss"]},
                maxJsonlBacklogBytes=max(sum(s["backlogBytes"].values()) for s in samples),curve=curve)
