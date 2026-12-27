"""Scheduler, short paths and failed-cluster isolation, without starting the stack."""
from contextlib import ExitStack
import os
import socket
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import chat_chain_smoke
import chat_concurrency_smoke
import collector_pull_smoke
import run_smokes
from smoke_cluster import ClusterCase, share_cluster


class SmokeRunnerTest(unittest.TestCase):
    def test_another_listener_cannot_receive_operator_bootstrap(self):
        # Simulate a port claimed between selection and the JVM starting.
        # A TCP probe would succeed but the child has no successful bind.
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            root = Path(tmp)
            (root / "control/target").mkdir(parents=True)
            (root / "control/target/control-test.jar").touch()
            stack.enter_context(patch.object(chat_chain_smoke, "ROOT", root))
            stack.enter_context(patch.dict(os.environ, JAVA_HOME=tmp))
            launch = stack.enter_context(patch.object(subprocess, "Popen"))
            ready = stack.enter_context(patch.object(chat_chain_smoke, "node_ready", return_value=True))
            bootstrap = stack.enter_context(patch("accounts_smoke.fixture_operator"))
            config = {"CONTROL_ACCOUNTS_ADMIN_TOKEN": "<fixture>"}
            for requested in (None, 41092):
                launch.return_value.poll.side_effect = [None, 1, 1]
                with self.assertRaises(RuntimeError) as error:
                    with chat_chain_smoke.service("control", config, root, port=requested):
                        self.fail("a foreign listener appeared ready")
                self.assertIn("control failed to start", str(error.exception))
                self.assertEqual(str(requested or 0), launch.call_args.kwargs["env"]["SERVER_PORT"])
            ready.assert_not_called()
            bootstrap.assert_not_called()

    def test_public_listener_registers_mock_only_on_its_actual_port(self):
        def launch(*args, stdout, env, **kwargs):
            self.assertEqual("0", env["SERVER_PORT"])
            stdout.write(b"Tomcat started on port 41092 (http)\nNetty started on port 41093 (http)\n")
            child = Mock()
            child.poll.side_effect = [None, 0]
            return child

        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            root = Path(tmp)
            (root / "gateway/target").mkdir(parents=True)
            (root / "gateway/target/gateway-test.jar").touch()
            stack.enter_context(patch.object(chat_chain_smoke, "ROOT", root))
            stack.enter_context(patch.dict(os.environ, JAVA_HOME=tmp))
            stack.enter_context(patch.object(subprocess, "Popen", launch))
            ready = stack.enter_context(patch.object(chat_chain_smoke, "node_ready", return_value=True))
            with chat_chain_smoke.service("gateway", {}, root, wait_ready=True) as port:
                self.assertEqual(41093, port)
                ready.assert_called_once_with(port, True)
                self.assertIn("Authorization", chat_chain_smoke.fixture_headers(port))
                self.assertFalse(chat_chain_smoke.fixture_headers(41092))
            self.assertFalse(chat_chain_smoke.fixture_headers(port))

    def test_offline_target_refuses_connections_and_holds_port_until_launch(self):
        with ExitStack() as resources:
            pending = chat_chain_smoke.PendingListener(resources)
            address = (chat_chain_smoke.HOST, pending.port)
            with socket.socket() as attempt:
                attempt.settimeout(1)
                self.assertNotEqual(0, attempt.connect_ex(address))
            with socket.socket() as other, self.assertRaises(OSError):
                other.bind(address)
            with socket.socket() as owner:
                if sys.platform.startswith("linux"):
                    owner.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                owner.bind((address[0], pending.handoff()))
                owner.listen()
                with socket.create_connection(address, timeout=2), owner.accept()[0]:
                    self.assertEqual(address, owner.getsockname())

    def test_recovery_probe_is_not_proof_that_both_views_have_refreshed(self):
        case = chat_concurrency_smoke.TwoGateways("test_2_key_status_and_sse_commit")
        case.gateways = ("first", "second")
        case.control, case.admin = "fixture", "<fixture>"
        half_open = {"a": {"endpoint": {"untilMs": 1, "leaseUntilMs": 0}}}
        # The probe succeeds, one stale node still rejects A, then both are current.
        case.health_request = Mock(side_effect=[200] * 4 + [503, 200, 200, 200] + [200] * 4)
        with patch.object(chat_concurrency_smoke, "json_call", side_effect=[half_open, {}, {}]) as state:
            with patch.object(chat_concurrency_smoke.time, "sleep"):
                case.healthy()
        self.assertEqual(3, state.call_count)
        self.assertEqual(12, case.health_request.call_count)

    def test_defaults_keep_fresh_install_cold_and_respect_external_configuration(self):
        settings = {}

        def record(command, *, env, **kwargs):
            name = Path(command[4]).stem.removesuffix("_smoke")
            settings[name] = (env.get("SMOKE_JVM_PROCESSORS"), env.get("SMOKE_PG_TEMPLATE"))
            return subprocess.CompletedProcess(command, 0)

        with tempfile.TemporaryDirectory() as output, patch.object(subprocess, "run", record), self.assertLogs(level="INFO"):
            argv = ["run_smokes", "m1_admin", "kimi_batch", "--workers", "4", "--output-root", output]
            with patch.object(sys, "argv", argv), patch.dict(os.environ, {}, clear=True):
                self.assertEqual(0, run_smokes.main())
                self.assertEqual({"m1_admin": ("4", None), "kimi_batch": ("4", "1")}, settings)
                os.environ.update(SMOKE_JVM_PROCESSORS="2", SMOKE_PG_TEMPLATE="0")
                self.assertEqual(0, run_smokes.main())
                self.assertEqual(("2", "0"), settings["kimi_batch"])

    def test_lpt_and_unreviewed_scripts_run_alone(self):
        known = {p.name.removesuffix("_smoke.py") for p in Path(__file__).parent.glob("*_smoke.py")}
        with patch.dict(os.environ, WALLET_TEST_REAL_GRACE="1"):
            pool, heavy, exclusive = run_smokes.schedule(sorted(known | {"future_script"}))
        self.assertCountEqual(known | {"future_script"}, pool + heavy + exclusive)
        self.assertEqual("wallet_safety", pool[0])
        self.assertEqual(sorted(pool, key=run_smokes.POOL_SECONDS.get, reverse=True), pool)
        self.assertEqual(sorted(heavy, key=run_smokes.HEAVY_SECONDS.get, reverse=True), heavy)
        for name in ("future_script", "cloud_directory", "social_oauth", "chat_concurrency", "standalone",
                     "monitoring", "nfs_slot", "azure_openai", "inference_capture", "inference_transition",
                     "realtime_concurrency"):
            self.assertIn(name, exclusive)
        for name in ("collector_pull", "observability_backends", "capture_pipeline", "mq_kafka"):
            self.assertIn(name, heavy)

    def test_bounded_overlap_and_exclusive_barrier(self):
        pool = ["wallet", "chat", "payments"]
        heavy = ["kafka", "collector"]
        began = {name: threading.Event() for name in pool + heavy}
        ended = {name: threading.Event() for name in pool + heavy}

        def run(name):
            if name == "external":
                self.assertTrue(all(e.is_set() for e in ended.values()))
                return name
            began[name].set()
            if name in ("wallet", "kafka"):
                self.assertTrue(began["kafka" if name == "wallet" else "wallet"].wait(5))
            if name == "chat":
                self.assertTrue(ended["wallet"].is_set() or ended["collector"].is_set())
            if name == "collector":
                self.assertTrue(ended["kafka"].is_set())
            ended[name].set()
            return name

        self.assertCountEqual(pool + heavy + ["external"], run_smokes.execute(run, pool, heavy, ["external"], 2))
        self.assertEqual(pool + heavy, run_smokes.execute(str, pool, heavy, [], 1))

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux AF_UNIX path limit")
    def test_long_tmpdir_preserves_evidence_on_failure(self):
        with tempfile.TemporaryDirectory() as root:
            output = Path(root) / ("x" * 120)
            with self.assertRaises(RuntimeError):
                with run_smokes.scratch(output) as scratch:
                    self.assertLessEqual(len(os.fsencode(scratch)) + 55, 107)
                    (scratch / "failure.txt").write_text("fixture", encoding="ascii")
                    raise RuntimeError("fixture")
            self.assertEqual("fixture", (output / "failure.txt").read_text(encoding="ascii"))
            self.assertFalse(scratch.exists())

    def test_failed_case_cannot_share_with_the_next_case(self):
        owners = []

        class Example(ClusterCase, unittest.TestCase):
            @share_cluster
            def test_case(self):
                owners.append(self.cluster)
                if len(owners) == 2:
                    self.fail("fixture")

        result = unittest.TestResult()
        unittest.TestSuite(Example("test_case") for _ in range(3)).run(result)
        self.assertEqual(1, len(result.failures))
        self.assertIs(owners[0], owners[1])
        self.assertIsNot(owners[1], owners[2])
        self.assertIsNone(Example._live_services)

    def test_compose_failure_keeps_logs_and_removes_only_its_project(self):
        commands = []

        def docker_call(args, **kwargs):
            commands.append(args)
            if "up" in args:
                raise subprocess.CalledProcessError(1, args)

        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ, COLLECTOR_TEST_ES_CONTAINER=""):
            with patch.object(subprocess, "run", docker_call), patch.object(collector_pull_smoke, "docker", return_value=""):
                with self.assertRaises(subprocess.CalledProcessError), ExitStack() as stack:
                    collector_pull_smoke.start_collectors(stack, Path(root) / "volume" / "pull", 9200, "")
            project = (Path(root) / "collector-compose-project.txt").read_text(encoding="ascii").strip()
            self.assertTrue(project.startswith("pull-test-"))
            self.assertTrue((Path(root) / "logstash-filebeat.log").exists())
            self.assertEqual(["up", "logs", "down"], [args[6] for args in commands])
            self.assertTrue(all(args[0:4] == ["docker", "compose", "-p", project] for args in commands))
            self.assertIn("--volumes", commands[-1])


if __name__ == "__main__":
    unittest.main()
