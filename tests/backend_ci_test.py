"""Negative cases for the parallel jobs' coverage gate. No stack or Maven repository required."""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from tools import backend_ci as ci
from tools.protocol_dependencies import check_cycles, reports


class BackendCiTest(unittest.TestCase):
    def setUp(self):
        self.other = [f"{m}\t{m}.ExampleTest\tcase" for m in ("common", "protocol", "gateway")]
        self.control = [f"control\tx.{name}\tcase" for name in ci.SLOW]

    def test_split_is_stable_disjoint_and_keeps_each_class_whole(self):
        rows = self.other + self.control + [f"control\tx.NewTest\tcase(String)[{i}]" for i in (1, 2)]
        plan = ci.split(rows)
        self.assertEqual(plan, ci.split(reversed(rows)))
        self.assertEqual(set(ci.SHARDS), set(plan))
        self.assertCountEqual(rows, ["\t".join(case) for shard in plan.values() for case in shard])
        for shard in ("control-1", "control-2"):
            classes = {name for _, name, _ in plan[shard]}
            self.assertIn(len(classes.intersection("x." + n for n in ci.SLOW)), (2, 3))
            self.assertIn(sum(name == "x.NewTest" for _, name, _ in plan[shard]), (0, 2))

    def test_rejects_empty_shards_duplicate_inventory_and_missing_modules(self):
        for rows in (self.other + self.control[:1], self.other * 2 + self.control, self.other[1:] + self.control):
            with self.assertRaises(ValueError):
                ci.split(rows)

    def test_duplicate_cannot_replace_missing_case_even_at_the_same_total(self):
        shard = ci.split(self.other + self.control)["other"]
        passed = [row + "\tpass" for row in self.other]
        self.assertEqual((3, 0), ci.verify_shard(shard, "other", passed))
        for rows in ([], passed[1:], passed[1:] + passed[1:2], passed[1:] + [self.control[0] + "\tpass"],
                     passed[1:] + [self.other[0] + "\tskip"]):
            with self.assertRaises(ValueError):
                ci.verify_shard(shard, "other", rows)

    def test_surefire_keeps_parameter_indices_and_rejects_failed_tests(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp) / "control/target/surefire-reports"
            folder.mkdir(parents=True)
            xml = folder / "TEST-x.xml"
            xml.write_text('<testsuite><testcase classname="x" name="case(String)[1]"/>'
                           '<testcase classname="x" name="case(String)[2]"/></testsuite>', encoding="utf-8")
            self.assertEqual([f"control\tx\tcase(String)[{i}]\tpass" for i in (1, 2)],
                             list(ci.report(Path(tmp), "control-1")))
            xml.write_text('<testsuite><testcase classname="x" name="case"><failure/></testcase></testsuite>',
                           encoding="utf-8")
            with self.assertRaises(ValueError):
                list(ci.report(Path(tmp), "control-1"))

    def test_no_arbitrary_skips_in_environment_dependent_classes(self):
        name = "org.zooway.control.storage.LedgerStorageTest"
        method = next(iter(ci.ENVIRONMENT_SKIPS[name]))
        expected = {("control", name, method)}
        self.assertEqual((0, 1), ci.verify_shard(expected, "control-1", [f"control\t{name}\t{method}\tskip"]))
        with self.assertRaises(ValueError):
            ci.verify_shard({("control", name, "another")}, "control-1", [f"control\t{name}\tanother\tskip"])

    def test_smoke_success_needs_a_nonempty_result_for_each_command(self):
        commands = ["python3 -B tests/a_smoke.py -v", "  -- env PATH=x python3 -B tests/b_smoke.py -v"]
        result = ["Ran 2 tests in 0.02s", "OK"]
        self.assertEqual(["a_smoke.py\t2", "b_smoke.py\t2"], ci.smoke_receipt(commands, result * 2))
        for tail in ([], ["Ran 0 tests in 0.01s", "OK"], ["Ran 1 test in 0.01s", "OK (skipped=1)"]):
            with self.assertRaises(ValueError):
                ci.smoke_receipt(commands, result + tail)

    def test_missing_or_duplicate_smoke_commands_fail_the_final_gate(self):
        with TemporaryDirectory() as tmp, redirect_stdout(StringIO()):
            rows = [f"{name}_smoke.py\t{count}\n" for name, count in ci.SMOKE_MINIMUMS.items()]
            for i, lane in enumerate(ci.SMOKES):
                path = Path(tmp) / f"smoke-{lane}.txt"
                path.write_text("".join(rows[i::4]), encoding="utf-8")
            ci.verify_smokes(Path(tmp))
            path = Path(tmp) / "smoke-billing.txt"
            rest = "".join(rows[4::4])
            for text in ("", rest, rows[1] + rest, "billing_spool_smoke.py\t3\n" + rest):
                path.write_text(text, encoding="utf-8")
                with self.assertRaises(ValueError):
                    ci.verify_smokes(Path(tmp))

    def test_joint_scan_rejects_cycles_at_either_level(self):
        nodes = {"a/X.kt", "a/Y.kt", "b/Z.kt"}
        edges = {("a/X.kt", "b/Z.kt"), ("b/Z.kt", "a/Y.kt")}
        with redirect_stdout(StringIO()), redirect_stderr(StringIO()):
            self.assertTrue(check_cycles("test", reports(nodes, set()), "both"))
            self.assertFalse(check_cycles("test", reports(nodes, edges), "both"))  # package only
            self.assertFalse(check_cycles("test", reports(nodes, {("a/X.kt", "a/Y.kt"), ("a/Y.kt", "a/X.kt")}),
                                          "both"))  # file only
