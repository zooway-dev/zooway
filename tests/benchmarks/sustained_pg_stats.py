"""Observe the private native PG and independently capped JVMs. Financial completion uses commit time."""
import json
import math
import time
import uuid
from collections import Counter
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
