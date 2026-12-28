"""Fast contracts for the capacity CLI. No JVM, database or privileged shell required."""
import asyncio
import io
import json
import tempfile
import unittest
from argparse import Namespace
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager, nullcontext, redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import AsyncMock, Mock, patch

import capacity_bench as cli
import gateway_burst_io
import performance_modes_upstream
from benchmarks import capacity_conversation as dialog
from benchmarks import capacity_events as events
from benchmarks import capacity_load
from benchmarks import capacity_metrics as metrics
from benchmarks import capacity_runtime
from benchmarks import capacity_sweep
from benchmarks.capacity_measure import acceptance, backlog_growth, comparison_score, gc_pauses, rates, warmup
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


class ConversationTest(unittest.TestCase):
    def test_comparison_is_opt_in_and_separates_training_inputs(self):
        base = ["run", *PATHS, "--tps", "50", "--topology", "C", "--diagnostics", "off"]
        self.assertNotIn("workload", vars(cli.parse(base)))
        hashes = set()
        with patch.object(capacity_runtime, "application_jar"), patch.object(capacity_runtime, "digest", return_value="h"):
            old = capacity_runtime.cache_identity(cli.parse(base))
            self.assertNotIn("workload", old)
            for name in cli.WORKLOADS:
                args = cli.parse(base + ["--workload", name])
                identity = capacity_runtime.cache_identity(args)
                self.assertEqual(dict(old, workload=name), identity)
                hashes.add(capacity_runtime.cache_dir(args, identity))
        self.assertEqual(4, len(hashes))
        opt = ["--workload", "messages-chat-json"]
        bad = [base + option.split() for option in ("--diagnostics all", "--diagnostics errors",
                                                   "--direct-control", "--capture-hops")]
        bad.append(["sweep", *PATHS, "--spec", "B:off:epoll:50"])
        bad.append(["train", *PATHS, *CASE])
        for command in bad:
            with self.subTest(command=command), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                cli.parse(command + opt)

    def test_upstream_cannot_hide_missing_call_with_retry_or_native_messages(self):
        origin = dialog.ChatOrigin("messages-chat-sse")
        path = b"POST /v1/chat/completions HTTP/1.1"

        def outbound(i):
            _, data = dialog.request("chat-sse", i)
            return dict(data, model=dialog.WIRE_MODEL)

        origin.reset(2)
        origin.respond(path, outbound(1))
        origin.respond(path, outbound(0))
        self.assertTrue(dialog.one_per_call(origin.evidence(), 2))
        origin.reset(2)
        for _ in range(2):
            origin.respond(path, outbound(0))
        self.assertFalse(dialog.one_per_call(origin.evidence(), 2))
        for line, payload in ((b"POST /v1/messages HTTP/1.1", outbound(0)), (path, outbound(1)),
                              (path, dict(outbound(0), max_tokens=15)), (path, dict(outbound(0), stream=False))):
            origin.reset(1)
            self.assertTrue(origin.respond(line, payload).startswith(b"HTTP/1.1 400"))
            self.assertFalse(dialog.one_per_call(origin.evidence(), 1))

    def test_json_requires_model_stop_text_and_correct_cache_split(self):
        usage = dict(input_tokens=20, cache_read_input_tokens=80, output_tokens=12)
        message = dict(id="m", model=dialog.MODEL, role="assistant", type="message", stop_reason="end_turn",
                       content=[dict(type="text", text=dialog.TEXT)], usage=usage)
        self.assertIsNone(events.check_json(json.dumps(message), True))
        for invalid in (dict(model="other"), dict(stop_reason="max_tokens"), dict(content=[]),
                        dict(usage=dict(usage, input_tokens=100)), dict(usage=dict(usage, output_tokens=11))):
            with self.assertRaises(ValueError):
                events.check_json(json.dumps({**message, **invalid}), True)
        raw = dialog.chat_reply(False).split(b"\r\n\r\n", 1)[1]
        reply = dict(json.loads(raw), model=dialog.MODEL)
        self.assertIsNone(events.check_json(json.dumps(reply), False))
        with self.assertRaises(ValueError):
            events.check_json(json.dumps(dict(reply, usage={})), False)

    def test_comparison_summary_keeps_timing_order_and_rejects_duplicate_ids(self):
        score, audit = passing()
        score.update(tps=2, seconds=1, submitted=2, successful=2, ledgerTailTPS=None, resources={}, gc={}, errors={})
        rows = [dict(id="a", queueMs=0, sentMs=1, headersMs=2, ttftMs=3, bodyMs=4, bodyBytes=500),
                dict(id="a", queueMs=0, sentMs=1, headersMs=2, ttftMs=5, bodyMs=6, bodyBytes=500)]
        source = Mock()
        source.command.return_value = dict(requests=2, unique=2, duplicates=0, invalid=0)
        comparison_score(score, "chat-sse", rows, source)
        self.assertFalse(acceptance(score, "off", audit)["uniqueRequestIds"])
        rows[1]["id"] = "b"
        source.command.return_value.update(unique=1, duplicates=1)
        comparison_score(score, "chat-sse", rows, source)
        self.assertFalse(acceptance(score, "off", audit)["oneUpstreamPerRequest"])
        source.command.return_value.update(unique=2, duplicates=0)
        comparison_score(score, "chat-sse", rows, source)
        self.assertTrue(all(acceptance(score, "off", audit).values()))
        config = dict(topology="B", diagnostics="off", transport="epoll", billingShards=4, artifacts={}, jdk25="jdk",
                      workload="chat-sse", environment={})
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            for name, stamp in (("a", 3), ("b", 1)):
                data = dict(schemaVersion=1, kind="run", configuration=config, checks={}, passed=True, pgSystemId=name,
                            stages={"score": dict(score, startUnix=stamp)}, warmup="short", pgVersion="15",
                            workers=1, inflight=20, aot={})
                (root / name).write_text(json.dumps(data))
            report = summarize([root / "a", root / "b"])
        self.assertEqual(["b", "a"], [r["pgSystemId"] for r in report["runs"]])
        self.assertIn("3 / 5 / 5", markdown(report))
        self.assertIn("4 / 6 / 6", markdown(report))

    def test_only_completed_gc_pauses_inside_the_score_window_count(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "gc.log"
            path.write_text("[0.8s][999ms][gc] GC(0) Pause Young 1.0ms\n"
                            "[1.0s][1000ms][gc,start] GC(1) Pause Full\n"
                            "[1.1s][1100ms][gc] GC(1) Pause Full 23.9ms\n"
                            "[1.9s][1999ms][gc] GC(2) Pause Young 1.1ms\n"
                            "[2.0s][2000ms][gc] GC(3) Pause Young 1.2ms\n")
            self.assertEqual(dict(count=2, full=1, totalMs=25, maxMs=23.9),
                             gc_pauses(path, dict(startUnix=1, seconds=1)))


class StreamTimingTest(unittest.IsolatedAsyncioTestCase):
    async def test_unequal_workers_share_no_ordinals_and_legacy_still_requires_501_bytes(self):
        def worker(port, key, rate, seconds, inflight, start, direct, workload, offset):
            return [dict(ok=True, bodyBytes=500, ordinal=offset + idx) for idx in range(rate * seconds)]

        with ThreadPoolExecutor(2) as pool, patch.object(capacity_load, "worker", worker):
            args = pool, 4, 0, "test", 5, 3, 16
            with self.assertRaises(AssertionError):
                await capacity_load.arrivals(*args)
            _, rows = await capacity_load.arrivals(*args, workload="chat-json")
        self.assertEqual(list(range(15)), sorted(row["ordinal"] for row in rows))

    async def test_chat_ttft_uses_read_completing_text_not_role_or_http_chunk_end(self):
        common = dict(id="c", object="chat.completion.chunk", model=dialog.MODEL)

        def delta(part, finish=None):
            return performance_modes_upstream.frame(common, choices=[dict(index=0, delta=part, finish_reason=finish)])

        role = b": ping\n\n" + delta(dict(role="assistant")) + delta(dict(content=""))
        text = delta(dict(content=dialog.TEXT))
        stop = delta({}, "stop") + performance_modes_upstream.frame(common, choices=[], usage=dialog.USAGE)
        done = b"data: [DONE]\n\n"
        raw = role + text + stop + done
        # A text frame starts in the first HTTP chunk and ends before the second is fully read.
        blocks = [role + text[:8], text[8:-1], text[-1:] + stop[:4], stop[4:] + done]
        lengths = [len(blocks[0]), len(raw) - len(blocks[0])]
        lines = [f"{n:x}\r\n".encode() for n in lengths] + [b"0\r\n", b"\r\n"]
        reader = Mock(read=AsyncMock(side_effect=blocks), readline=AsyncMock(side_effect=lines),
                      readexactly=AsyncMock(return_value=b"\r\n"))
        headers = {b"transfer-encoding": b"chunked", b"content-type": b"text/event-stream"}
        arrivals = []
        with patch.object(performance_modes_upstream, "time", Mock(monotonic=Mock(side_effect=[1, 2, 3, 4]))):
            body = await performance_modes_upstream.read_body(reader, headers, arrivals=arrivals)
        self.assertEqual(raw, body)
        self.assertEqual(3, events.validate("chat-sse", headers, body, arrivals))
        for invalid in (body[:-len(done)], role + text + done, body[:-1], body + done):
            with self.assertRaises(ValueError):
                events.validate("chat-sse", headers, invalid, [(len(invalid), 4)])

    async def test_messages_ttft_ignores_ping_and_empty_blocks_but_requires_final_usage_and_stop(self):
        def frame(kind, **data):
            return f"event: {kind}\r\ndata: {json.dumps(dict(type=kind, **data))}\r\n\r\n".encode()

        message = dict(id="m", model=dialog.MODEL, role="assistant", type="message", content=[])
        start = (frame("message_start", message=message) + frame("ping") +
                 frame("content_block_start", index=0, content_block=dict(type="text", text="")) +
                 frame("content_block_delta", index=0, delta=dict(type="text_delta", text="")))
        text = frame("content_block_delta", index=0, delta=dict(type="text_delta", text=dialog.TEXT))
        usage = dict(input_tokens=20, cache_read_input_tokens=80, output_tokens=12)
        finish = frame("content_block_stop", index=0) + frame("message_delta", delta=dict(stop_reason="end_turn"), usage=usage)
        stop = frame("message_stop")
        raw = start + text + finish + stop
        marks = [(len(start), 1), (len(start + text) - 1, 2), (len(start + text), 3), (len(raw), 5)]
        self.assertEqual(3, events.messages_stream(events.events(raw, marks)))
        for invalid in (start + text + stop, start + text + finish, start + finish + stop, start + text + stop + finish):
            with self.assertRaises(ValueError):
                events.messages_stream(events.events(invalid, [(len(invalid), 5)]))

    async def test_incomplete_http_200_preserves_request_id_even_after_done(self):
        request_id = "01940000-0000-7000-8000-000000000001"
        head = (f"HTTP/1.1 200 OK\r\nX-Request-Id: {request_id}\r\nContent-Type: text/event-stream\r\n"
                "Transfer-Encoding: chunked\r\n\r\n").encode()
        reader = asyncio.StreamReader()
        reader.feed_data(head + b"e\r\ndata: [DONE]\n\n\r\n")
        reader.feed_eof()
        writer = Mock(drain=AsyncMock())
        _, row = await gateway_burst_io.single(0, "test", 0, 0, (reader, writer), False,
                                               workload="chat-sse", verify_sse=True)
        self.assertEqual((200, request_id), (row["status"], row["requestId"]))
        self.assertIn("missing_http_chunk_terminator", row["error"])
        self.assertIn("done=True", row["error"])


if __name__ == "__main__":
    unittest.main()
