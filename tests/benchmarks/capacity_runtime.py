"""An isolated PostgreSQL cluster and process group for one training or measurement."""
import asyncio
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import time
from contextlib import ExitStack, contextmanager
from copy import copy
from pathlib import Path

import chat_chain_smoke
from accounts_smoke import wait_for_model_key
from benchmarks.capacity_jvm import application_jar, archived_transport, configure_db, digest, extract, launch_in, node, transport
from benchmarks.capacity_load import open_loop
from benchmarks.sustained_pg_stats import configure_groups, save
from billing_latency_smoke import MODEL
from capacity_bench import role_env
from control_modes_smoke import unused_port
from gateway_burst_io import burst_supplier
from postgres_bench_storage import native_database


REPO = Path(__file__).resolve().parents[2]


def fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def cache_identity(args):
    roles = ("control", "protocol", "gateway") if args.topology == "C" else ("gateway",)
    inputs = dict(schema=1, topology=args.topology, diagnostics=args.diagnostics, transport=args.transport,
                  billingShards=args.billing_shards, jdk25=digest(args.jdk25 / "release"),
                  artifacts={r: digest(application_jar(args.artifacts, r)) for r in roles},
                  environment={r: fingerprint(role_env(args.env, r)) for r in roles})
    if getattr(args, "workload", None):
        inputs["workload"] = args.workload
    if args.transport == "uring":
        inputs["native"] = {p.name: digest(p) for p in sorted(args.uring_libs.glob("netty-transport-*-io_uring-*.jar"))}
    return inputs


def cache_dir(args, identity):
    return args.work / f"{args.topology}-{args.diagnostics}-{args.transport}" / fingerprint(identity)


def disk_guard(args):
    for path in (args.output, args.work, args.pg_work_dir or Path(tempfile.gettempdir())):
        if path.resolve().is_relative_to(REPO):
            raise ValueError(f"Benchmark output must be outside the repository: {path}")
        while not path.exists():
            path = path.parent
        check_free(path, args.min_free_gib)
    if args.backing_volume:
        check_free(args.backing_volume, args.min_free_gib)


def check_free(path, gib):
    free = shutil.disk_usage(path).free
    if free < gib * 2**30:
        raise OSError(f"Disk guard stopped the run: {path} has {free / 2**30:.1f} GiB free, minimum {gib}")


@contextmanager
def services(args, cfg, roles, groups, base, training):
    ports, procs = {}, {}
    cfg = dict(cfg, GATEWAY_CONTROL_EMBEDDED_PORT=str(unused_port()))
    with ExitStack() as stack:
        for role in roles:
            if "control" in ports:
                url = f"http://127.0.0.1:{ports['control']}"
                cfg.update(CONTROL_BASE_URL=url, GATEWAY_CONTROL_BASE_URL=url)
            if "protocol" in ports:
                cfg.update(GATEWAY_CONTROL_MODE="remote", GATEWAY_PROTOCOL_MODE="remote",
                           GATEWAY_PROTOCOL_BASE_URL=f"http://127.0.0.1:{ports['protocol']}")
            config = dict(cfg, **role_env(args.env, role))
            group = groups / "app" if args.topology == "B" else groups / "app" / role
            cache = args.work / (role + ".aot")
            ports[role], procs[role] = stack.enter_context(node(args.output, role, cache, training, config, base, group, args))
        endpoints = dict(ports)
        if args.topology != "C":
            endpoints["control"] = int(config["GATEWAY_CONTROL_EMBEDDED_PORT"])
        yield ports["gateway"], procs, endpoints


def verify_transport(procs, uring):
    observations = {role: transport(proc.pid) for role, proc in procs.items() if role != "control"}
    for role, observed in observations.items():
        thread = "reactor-http-io" if uring else "reactor-http-ep"
        if bool(observed["ioUringFds"]) != uring or thread not in observed["nettyThreads"]:
            raise RuntimeError(f"{role} transport mismatch: {observed}")
    return observations


def train(args, sql, port, key, procs, team, mock):
    if getattr(args, "workload", None):
        from benchmarks.capacity_conversation import one_per_call
        mock.command("expect_chat", 200)
        _, rows = asyncio.run(open_loop(port, key, 40, 5, 256, verify_sse=True, workload=args.workload))
        evidence = mock.command("chat_evidence", None)
        if len(rows) != 200 or not all(r["ok"] for r in rows) or not one_per_call(evidence, 200):
            save(args.output / "training-responses.json", rows)
            raise RuntimeError(f"Invalid {args.workload} training: {evidence}, {sum(r['ok'] for r in rows)}/200")
        summary = dict(trainingRequests=len(rows), upstream=evidence)
    else:
        _, rows = asyncio.run(open_loop(port, key, 40, 5, 256, verify_sse=True))
        if len(rows) != 200 or not all(r["ok"] and r["bodyBytes"] == 501 for r in rows):
            raise RuntimeError(f"AOT training completed {sum(r['ok'] for r in rows)}/200 SSE")
        summary = dict(trainingSse=len(rows))
    if args.diagnostics != "off":
        until = time.monotonic() + 90
        while int(sql(f"SELECT count(*) FROM billing_wallet_entry WHERE team_id='{team}' AND kind='sale' AND NOT deleted")) != 200:
            if time.monotonic() >= until:
                raise RuntimeError("Training sales did not settle")
            time.sleep(.5)
    observed = verify_transport(procs, args.transport == "uring")
    for role, proc in procs.items():
        with (args.output / role / "aot-finish.log").open("w") as log:
            subprocess.run([args.jdk25 / "bin/jcmd", str(proc.pid), "AOT.end_recording"],
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=180)
    return dict(summary, observed=observed)


def cache_proof(args, roles):
    checks = {}
    for role in roles:
        cache = args.work / (role + ".aot")
        launcher = args.work / "extracted" / role / (role + "-bench.jar")
        checks[role] = ({"sha256": digest(cache)} if role == "control"
                        else archived_transport(args.jdk25, cache, launcher, args.transport == "uring"))
    return checks


def fixture(args, db, mock, token, admin):
    mode = args.diagnostics
    cfg = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
               CONTROL_CATALOG_SERVICE_TOKEN=token, ZOOWAY_METRICS_TOKEN=token, CONTROL_BILLING_MODE="full",
               CONTROL_PREPAID_RESERVE_MODE="leased", CONTROL_OBSERVABILITY_MODE="control",
               CONTROL_INFERENCE_CAPTURE={"all": "answer", "errors": "errors-only", "off": "none"}[mode],
               CONTROL_TRACE_CAPTURE={"all": "full", "errors": "errors-only", "off": "none"}[mode],
               DEEPSEEK_API_KEY="mock-only", DEEPSEEK_BASE_URL=f"http://127.0.0.1:{mock.server_port}",
               ZOOWAY_LOG_REPORT_BILLING_SHARDS=str(args.billing_shards), ZOOWAY_LOG_DIR=str(args.output / "data"))
    if getattr(args, "workload", None):
        cfg["BENCH_ORIGIN_KEY"] = secrets.token_urlsafe(24)
        team, key = configure_db(args.output, cfg, admin, mock, comparison=True)
    else:
        team, key = configure_db(args.output, cfg, admin, mock)
    if mode == "off":
        cfg["CONTROL_BILLING_MODE"] = "off"
    if getattr(args, "capture_hops", False):
        cfg["GATEWAY_SSE_GROUP_DIAGNOSTICS"] = "true"
    return team, key, cfg


def trial(args, pg, mock, stack, identity, limits, base, groups):
    roles = tuple(identity["artifacts"])
    with launch_in(base, groups / "pg"):
        db, sql, _ = stack.enter_context(native_database(pg, args.pg_bin, shared_buffers_mb=512 if args.topology == "B" else 1024))
    version = sql("SHOW server_version_num")
    if not version.startswith("15") or Path(sql("SHOW data_directory")).resolve() != pg / "pgdata":
        raise ValueError("Expected a fresh private PostgreSQL 15 cluster")
    token = secrets.token_urlsafe(32)
    team, key, cfg = fixture(args, db, mock, token, secrets.token_urlsafe(32))
    training = args.command == "train"
    result = dict(schemaVersion=1, kind=args.command, configuration=identity, limits=limits,
                  pgSystemId=sql("SELECT system_identifier FROM pg_control_system()"), pgVersion=version)
    model = MODEL
    if "workload" in identity:
        from benchmarks import capacity_conversation
        from benchmarks.capacity_ledger import ledger_snapshot
        model = capacity_conversation.MODEL
        if training:
            before = ledger_snapshot(sql)
    if not training:
        from benchmarks.capacity_measure import prepare, measure, reconcile
        before = prepare(sql, args.diagnostics)
    with services(args, cfg, roles, groups, base, training) as (port, procs, endpoints):
        wait_for_model_key(port, key, [model])
        if training:
            result.update(train(args, sql, port, key, procs, team, mock))
        else:
            result.update(measure(args, groups, sql, team, key, port, procs, endpoints, token, mock))
            result["observed"] = verify_transport(procs, args.transport == "uring")
    if training:
        if "workload" in identity:
            if before != ledger_snapshot(sql):
                raise RuntimeError("Ledger changed during unbilled training")
            result["noLedgerWrites"] = True
        result["aot"] = cache_proof(args, roles)
    else:
        if "workload" in identity:
            from benchmarks.capacity_measure import gc_pauses
            score = result["stages"]["score"]
            score["gc"] = {role: gc_pauses(args.output / role / "gc.log", score) for role in roles}
        reconcile(result, sql, team, before)
    return result


def execute(options):
    args = copy(options)
    disk_guard(args)
    identity = cache_identity(args)
    directory = cache_dir(args, identity)
    manifest = directory / "aot-check.json"
    training = args.command == "train"
    if not training and not manifest.is_file():
        raise ValueError("Missing AOT cache for these inputs. Run train with the same configuration first.")
    args.output.mkdir(parents=True, exist_ok=False)
    if training:
        directory.mkdir(parents=True, exist_ok=True)
        args.work = Path(tempfile.mkdtemp(prefix="training-", dir=directory))
        if args.transport != "uring":
            args.uring_libs = None
        extract(args, tuple(identity["artifacts"]))
    else:
        proof = json.loads(manifest.read_bytes())
        args.work = directory / proof["generation"]
        if proof["configuration"] != identity or any(digest(args.work / (r + ".aot")) != x["sha256"] for r, x in proof["aot"].items()):
            raise ValueError("AOT cache does not match the selected training inputs")
    base = Path(os.environ["LLMGW_BENCH_CGROUP"])
    groups = base / "shared" if args.topology == "B" else base
    limits = configure_groups(base, 2, distributed=args.topology == "C", shared=args.topology == "B")
    chat_chain_smoke.ROOT = args.artifacts
    os.environ.update(JAVA_HOME=str(args.jdk25), LD_LIBRARY_PATH=str(args.pg_bin.parents[3] / "lib/x86_64-linux-gnu"))
    if args.pg_work_dir:
        args.pg_work_dir.mkdir(parents=True, exist_ok=True)
    pg = Path(tempfile.mkdtemp(prefix="cap-pg-", dir=args.pg_work_dir)).resolve()
    save(args.output / "pg-location.json", str(pg))
    try:
        with burst_supplier(identity.get("workload")) as mock, ExitStack() as stack:
            result = trial(args, pg, mock, stack, identity, limits, base, groups)
        if not training:
            result["aot"] = proof["aot"]
            # Publish the reconciled result before releasing any of its raw evidence.
            temporary = args.output / "result.tmp"
            save(temporary, result)
            temporary.replace(args.output / "result.json")
    except Exception as error:
        save(args.output / "incident.json", dict(kind=type(error).__name__, message=str(error)))
        raise
    if training:
        shutil.rmtree(pg)
        result["generation"] = args.work.name
        save(args.output / "aot-check.json", result)
        temporary = manifest.with_suffix(".tmp")
        save(temporary, result)
        temporary.replace(manifest)
        return result

    prune_raw = not args.keep_pg_on_pass if result["passed"] else args.prune_failed_raw
    if prune_raw:
        shutil.rmtree(pg)
        data = args.output / "data"
        if data.is_dir():
            shutil.rmtree(data)
    return result
