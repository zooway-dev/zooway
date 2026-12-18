"""Fast contracts for the capacity CLI. No JVM, database or privileged shell required."""
import io
import json
import tempfile
import unittest
from argparse import Namespace
from contextlib import ExitStack, contextmanager, nullcontext, redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch

import capacity_bench as cli
from benchmarks import capacity_metrics as metrics
from benchmarks import capacity_runtime
from benchmarks import capacity_sweep
from benchmarks.capacity_measure import acceptance, backlog_growth, rates, warmup
from benchmarks.capacity_report import markdown, summarize
from benchmarks.capacity_runtime import check_free, services


PATHS = "--work cache --output result --pg-bin pg --jdk25 java25".split()
CASE = "--topology C --diagnostics errors --transport epoll".split()


def passing():
    score = dict(tps=100, seconds=10, submitted=1000, successful=1000, httpByDeadlineTPS=95,
                 httpTailTPS=95, ledgerTailTPS=95, p95Ms=10, p99Ms=19, backlogGrowthFraction=.0499,
                 accounts=dict(sales=1000, evidence=3000, diagnosticsComplete=True))
    audit = dict(deadlocks=0, frozenWallets=0, wrongEvidenceCount=0, walletReconciled=True,
                 requestsWithAllNineEvents=1000, financialRowsUnchanged=True)
    return score, audit


class CapacityTest(unittest.TestCase):
    def test_cli_defaults_and_rejections(self):
        run = ["run", *PATHS, *CASE, "--tps", "200"]
        args = cli.parse(run)
        self.assertEqual(Path("java25").resolve(), args.jdk25)
        self.assertEqual((120, 4, 16384, "ramp80", 18),
                         (args.seconds, args.billing_shards, args.inflight, args.warmup, args.min_free_gib))
        invalid = (["--seconds", "0"], ["--tps", "-1"], ["--billing-shards", "17"], ["--env", ":KEY=x"],
                   ["--env", "pg:KEY=x"], ["--env", "1KEY=x"], ["--env", "KEY"], ["--transport", "uring"],
                   ["--topology", "B", "--capture-hops"], ["--env", "A-B=x"], ["--workers", "0"], ["--jdk21", "java21"])
        for extra in invalid:
            with self.subTest(extra=extra), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                cli.parse(run + extra)
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            cli.parse(["sweep", *PATHS, "--spec", "B:errors:epoll:300", "--confirm-seconds", "10"])

    def test_prune_failed_raw_is_opt_in_for_scored_commands(self):
        for command in (["run", *CASE, "--tps", "200"], ["sweep", "--spec", "A:all:epoll:200"]):
            self.assertFalse(cli.parse(command + PATHS).prune_failed_raw)
            self.assertTrue(cli.parse(command + PATHS + ["--prune-failed-raw"]).prune_failed_raw)
        with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            cli.parse(["train", *PATHS, *CASE, "--prune-failed-raw"])

    def test_env_reaches_each_jvm_role_with_original_value(self):
        args = cli.parse(["train", *PATHS, *CASE, "--env", "QUEUE=100", "--env", "gateway:QUEUE=200",
                          "--env", "EMPTY=", "--env", "protocol:RAW= x:= y ", "--env", "QUEUE=150"])
        configurations = {}
        @contextmanager
        def node(case, role, cache, training, config, base, group, options):
            configurations[role] = config
            yield len(configurations), object()
        with patch("benchmarks.capacity_runtime.node", node):
            with services(args, {}, ("control", "protocol", "gateway"), Path("group"), Path("base"), True):
                pass
        self.assertEqual(["150", "150", "200"], [c["QUEUE"] for c in configurations.values()])
        self.assertTrue(all(c["EMPTY"] == "" for c in configurations.values()))
        self.assertEqual(" x:= y ", configurations["protocol"]["RAW"])
        self.assertNotIn("RAW", configurations["gateway"])

    def test_arbitrary_metric_identity_escaping_and_delta(self):
        before = metrics.parse('# TYPE some:future gauge\nsome:future{z=" a ",a="q\\"b"} 9.5 179\nold_total 17')
        after = metrics.parse('some:future{a="q\\"b",z=" a "} -1.5\nbrand_new{tag="x\\ny\\\\z"} 5e3')
        rows = {r["name"]: r for r in metrics.changes(before, after)}
        self.assertEqual(-11, rows["some:future"]["delta"])
        self.assertEqual({'a': 'q"b', 'z': ' a '}, rows["some:future"]["labels"])
        self.assertEqual("x\ny\\z", rows["brand_new"]["labels"]["tag"])
        self.assertEqual((None, 5000), (rows["brand_new"]["before"], rows["brand_new"]["delta"]))
        self.assertIsNone(rows["old_total"]["final"])
        self.assertIsNone(rows["old_total"]["delta"])

    def test_metric_special_values_precision_and_duplicates(self):
        first = metrics.parse("unusual 9007199254740992\na NaN\nb +Inf")
        last = metrics.parse("unusual 9007199254740993\na NaN\nb +Inf")
        rows = metrics.changes(first, last)
        self.assertEqual(1, rows[-1]["delta"])
        self.assertIn('"NaN"', json.dumps(rows, allow_nan=False))
        with self.assertRaises(ValueError):
            metrics.parse('x{b="1",a="2"} 1\nx{a="2",b="1"} 2')

    def test_wire_page_is_saved_before_parsing(self):
        raw = b'# HELP future Something\r\nfuture{pool="any-new-name"} 23\r\n'
        conn = Mock()
        conn.getresponse.return_value.status = 200
        conn.getresponse.return_value.read.return_value = raw
        with tempfile.TemporaryDirectory() as temp, patch.object(metrics, "HTTPConnection", return_value=conn):
            root = Path(temp)
            with metrics.record(root, {"protocol": 42}, "token", None) as captured:
                pass
            for folder in ("metrics-before", "metrics-after"):
                self.assertEqual(raw, (root / folder / "protocol.txt").read_bytes())
            self.assertEqual(0, captured["protocol"][0]["delta"])

    def test_all_paid_gates_independent(self):
        score, audit = passing()
        self.assertTrue(all(acceptance(score, "all", audit).values()))
        for key, val, gate in (("successful", 999, "completeSse"), ("httpByDeadlineTPS", 94.99, "httpDeadline"),
                               ("httpTailTPS", 94.99, "httpTail"), ("ledgerTailTPS", 94.99, "ledgerTail"),
                               ("backlogGrowthFraction", .05, "backlog"), ("backlogGrowthFraction", None, "backlog")):
            self.assertFalse(acceptance(dict(score, **{key: val}), "all", audit)[gate], key)
        for key, val, gate in (("frozenWallets", 1, "walletsReleased"), ("deadlocks", 1, "noDeadlocks"),
                               ("walletReconciled", False, "exactSales"), ("wrongEvidenceCount", 1, "threeReceipts"),
                               ("requestsWithAllNineEvents", 999, "allNineEvents")):
            self.assertFalse(acceptance(score, "all", dict(audit, **{key: val}))[gate], key)
        for key, val, gate in (("sales", 999, "exactSales"), ("evidence", 2999, "threeReceipts"),
                               ("diagnosticsComplete", False, "diagnostics")):
            bad = dict(score, accounts=dict(score["accounts"], **{key: val}))
            self.assertFalse(acceptance(bad, "all", audit)[gate], key)

    def test_off_and_errors_contracts(self):
        score, audit = passing()
        self.assertNotIn("allNineEvents", acceptance(score, "errors", audit))
        del score["accounts"]
        self.assertTrue(all(acceptance(score, "off", audit).values()))
        self.assertFalse(acceptance(score, "off", dict(audit, financialRowsUnchanged=False))["noLedgerWrites"])

    def test_windows_use_measured_timestamps(self):
        self.assertEqual((1, .5), rates([.5, 1, 2, 3.5, 4.1], 0, 4, 2))
        marks = [{"time": t, "backlogBytes": {"all": q}, "spoolBytes": {"all": written}}
                 for t, q, written in [(1, 100, 200), (4, 10, 300), (9, 14, 400), (11, 0, 500)]]
        self.assertEqual(.04, backlog_growth(marks, 0, 10))
        self.assertEqual(80, sum(t for _, _, t in warmup("ramp80", 1300)))
        self.assertEqual(65, sum(t for _, _, t in warmup("fixed65", 1300)))
        self.assertFalse(warmup("none", 1300))

    def test_sweep_brackets_both_directions_and_bisects(self):
        for start, ceiling, step, expected in ((1800, 2350, 100, (2300, 2400)), (3300, 1850, 100, (1800, 1900)),
                                                (3000, 3650, 250, (3500, 3750)), (750, 45, 100, (None, 50))):
            observed = []
            def run(rate, sec):
                observed.append((rate, sec))
                return rate <= ceiling
            self.assertEqual(expected, capacity_sweep.boundary(start, step, run))
            self.assertEqual(len(observed), len(set(observed)))
            self.assertEqual({120}, {sec for _, sec in observed})
            self.assertIn((expected[1], 120), observed)

    def test_sweep_trains_once_resumes_and_confirms_only_on_request(self):
        with tempfile.TemporaryDirectory() as folder:
            args = cli.parse(["sweep", *PATHS, "--spec", "A:all:epoll:200", "--output", folder])
            root = Path(folder)
            proof = {"gateway": {"sha256": "cache"}}
            calls = []
            def execute(trial):
                calls.append(trial.command)
                trial.output.mkdir(parents=True)
                if trial.command == "train":
                    (root / "aot-check.json").write_text(json.dumps({"aot": proof}))
                    return
                row = dict(configuration={}, aot=proof, stages={"score":{"tps":trial.tps,"seconds":trial.seconds}},
                           passed=trial.tps <= 250)
                (trial.output / "result.json").write_text(json.dumps(row))
                return row
            with patch.object(capacity_sweep, "cache_identity", return_value={}), patch.object(capacity_sweep, "disk_guard"):
                with patch.object(capacity_sweep, "cache_dir", return_value=root), patch.object(capacity_sweep, "execute", execute):
                    with redirect_stdout(io.StringIO()):
                        self.assertEqual(0, capacity_sweep.sweep(args))
                        # The previous suite wrote this profile before failed-run pruning existed.
                        previous = dict(configuration={}, aot=proof, warmup="ramp80", inflight=16384, workers=None,
                                        captureHops=False, directControl=False, metricsInterval=None,
                                        keepPg=False, settleSeconds=900)
                        profile_dir = root / "A-all-epoll" / capacity_runtime.fingerprint(previous)
                        self.assertEqual(previous, json.loads((profile_dir / "profile.json").read_bytes()))
                        args.prune_failed_raw = True
                        self.assertEqual(0, capacity_sweep.sweep(args))
                        self.assertEqual(["train", "run", "run"], calls)
                        args.confirm_seconds = 300
                        self.assertEqual(0, capacity_sweep.sweep(args))
            self.assertEqual(["train", "run", "run", "run"], calls)
            self.assertEqual(1, len(list(root.rglob("200x300-*/run/result.json"))))

    def test_disk_guard_checks_host_free_bytes(self):
        with patch("benchmarks.capacity_runtime.shutil.disk_usage", return_value=Namespace(free=17 * 2**30)):
            with self.assertRaises(OSError):
                check_free(Path("."), 18)

    def test_read_only_summary_is_portable_and_deduplicates_inputs(self):
        score, _ = passing()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            config = dict(topology="A", diagnostics="all", transport="epoll", billingShards=4, artifacts={"gateway": "hash"})
            data = dict(schemaVersion=1, kind="run", configuration=config, passed=False, checks={"httpTail": False},
                        pgSystemId="20", stages={"score": score}, pgLocation=str(path), metrics={"new_series": []})
            file = path / "result.json"
            file.write_text(json.dumps(data))
            original = file.read_bytes()
            report = summarize([path, file])
            self.assertEqual(1, len(report["runs"]))
            for rendered in (json.dumps(report), markdown(report)):
                self.assertNotIn(str(path), rendered)
                self.assertIn("httpTail", rendered)
            self.assertEqual(original, file.read_bytes())
            self.assertEqual([file], list(path.iterdir()))


class RawRetentionTest(unittest.TestCase):
    evidence = ("score/samples.json", "score/responses.json", "metrics-before/gateway.txt",
                "metrics-after/gateway.txt", "gateway/service.log", "gateway/gc.log")

    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        self.args = cli.parse(["run", "--topology", "A", "--diagnostics", "all", "--tps", "1",
                               "--work", str(self.root / "cache"), "--output", str(self.root / "run"),
                               "--pg-work-dir", str(self.root / "pg"), "--artifacts", str(self.root),
                               "--jdk25", str(self.root), "--pg-bin", str(self.root / "postgres/15/bin")])
        (self.root / "release").write_text("fixture JDK")
        jar = self.root / "gateway/target/gateway-fixture.jar"
        jar.parent.mkdir(parents=True)
        jar.write_bytes(b"fixture jar")
        identity = capacity_runtime.cache_identity(self.args)
        cache = capacity_runtime.cache_dir(self.args, identity)
        aot = cache / "generation/gateway.aot"
        aot.parent.mkdir(parents=True)
        aot.write_bytes(b"fixture cache")
        capacity_runtime.save(cache / "aot-check.json", dict(configuration=identity, generation="generation",
                              aot={"gateway": {"sha256": capacity_runtime.digest(aot)}}))
        stack.enter_context(patch.dict("os.environ", {"LLMGW_BENCH_CGROUP": str(self.root)}))
        stack.enter_context(patch.object(capacity_runtime.chat_chain_smoke, "ROOT", self.root))
        stack.enter_context(patch.object(capacity_runtime, "disk_guard"))
        stack.enter_context(patch.object(capacity_runtime, "configure_groups", return_value={}))
        stack.enter_context(patch.object(capacity_runtime, "burst_supplier", return_value=nullcontext()))
        stack.enter_context(patch.object(capacity_runtime, "trial", self.record_trial))
        self.outcome = True

    def record_trial(self, args, pg, *unused):
        self.pg = pg
        (pg / "database").write_bytes(b"fixture PG")
        for name in (*self.evidence, "data/gateway/billing.jsonl"):
            file = args.output / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(name)
        if isinstance(self.outcome, Exception):
            raise self.outcome
        return dict(passed=self.outcome)

    def test_completed_trials_apply_their_own_raw_retention(self):
        cases = ((True, False, False, False), (True, False, True, False), (True, True, False, True), (True, True, True, True),
                 (False, False, False, True), (False, False, True, False), (False, True, True, False))
        for index, (passed, keep_pass, prune_fail, retain) in enumerate(cases):
            with self.subTest(passed=passed, keep_pass=keep_pass, prune_fail=prune_fail):
                self.args.output = self.root / str(index)
                self.args.keep_pg_on_pass, self.args.prune_failed_raw = keep_pass, prune_fail
                self.outcome = passed
                capacity_runtime.execute(self.args)
                self.assertIs(passed, json.loads((self.args.output / "result.json").read_bytes())["passed"])
                self.assertEqual(retain, self.pg.is_dir())
                self.assertEqual(retain, (self.args.output / "data").is_dir())
                for name in self.evidence:
                    self.assertEqual(name, (self.args.output / name).read_text())

    def assert_incident_kept_raw(self, kind):
        out = self.args.output
        self.assertFalse((out / "result.json").exists())
        self.assertEqual(kind, json.loads((out / "incident.json").read_bytes())["kind"])
        self.assertTrue((self.pg / "database").is_file())
        self.assertTrue((out / "data/gateway/billing.jsonl").is_file())

    def test_crash_preserves_pg_and_jsonl_even_when_pruning(self):
        self.args.prune_failed_raw = True
        self.outcome = RuntimeError("interrupted trial")
        with self.assertRaises(RuntimeError):
            capacity_runtime.execute(self.args)
        self.assert_incident_kept_raw("RuntimeError")

    def test_raw_survives_failed_result_publication(self):
        with patch.object(Path, "replace", side_effect=OSError("result publication failed")), self.assertRaises(OSError):
            capacity_runtime.execute(self.args)
        self.assert_incident_kept_raw("OSError")


if __name__ == "__main__":
    unittest.main()
