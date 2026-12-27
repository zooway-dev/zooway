"""Executable examples for the compile-time architecture contract."""
import hashlib
import json
import shutil
import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

TOOLS = Path(__file__).resolve().parents[1] / "tools"
sys.path.insert(0, str(TOOLS))
from architecture_rules import source_rules
from check_architecture import baseline_growth, schema_errors
from postgres_migrations import DIRECTORY, RELEASED, migration_sql

OWNERS = {"alpha":"directory/AlphaRepo","beta":"billing/BetaRepo","gamma":"directory/GammaRepo"}
NAMES = {s for s in ("ExampleController","EntryJob","CoordinatorFacade","EntryService","BrokerClient",
                     "HistoryManager","AlphaRepo","BetaRepo","GammaRepo","RowsQuery","LogsEsStore","NodeMetricsQuery")}


class ArchitectureGuardTest(unittest.TestCase):
    def check(self, file, source, module="control"):
        path = f"{module}/src/main/kotlin/org/zooway/{module}/directory/{file}.kt"
        return source_rules(path,source,OWNERS,NAMES)[0]

    def test_entry_and_facade_reader_matrix(self):
        for name in ("ExampleController","EntryJob","CoordinatorFacade"):
            for target in ("EntryService","RowsQuery","LogsEsStore","NodeMetricsQuery"):
                self.assertFalse(self.check(name,f"fun list(q: {target}) = q.read()"))
            for target in ("BrokerClient","HistoryManager","AlphaRepo"):
                self.assertIn(f"list|dependency|{target}",self.check(name,f"fun list(q: {target}) = q.read()"))

    def test_manager_repo_and_external_clients(self):
        self.assertFalse(self.check("HistoryManager","fun save(r: AlphaRepo) = r.save()"))
        for name,dep in (("HistoryManager","EntryService"),("HistoryManager","RowsQuery"),("AlphaRepo","GammaRepo"),
                         ("AlphaRepo","HistoryManager"),("RowsQuery","BrokerClient")):
            self.assertIn(f"read|dependency|{dep}",self.check(name,f"fun read(x: {dep}) = x.read()"))
        for name in ("EntryService","LogsEsStore","NodeMetricsQuery"):
            self.assertFalse(self.check(name,"fun send(c: BrokerClient) = c.send()"))
        for name in ("HistoryManager","AlphaRepo","RowsQuery","Payload"):
            self.assertTrue(self.check(name,"import com.unboundid.ldap.sdk.SearchRequest"))
            self.assertTrue(self.check(name,"fun waitHere() = Thread.sleep(1)"))
            self.assertTrue(self.check(name,"import static java.lang.Thread.sleep;"))
        self.assertTrue(self.check("Payload","fun load(db: JdbcTemplate) = db.execute(query)"))
        self.assertTrue(self.check("EntryService","@Transactional fun send() = Unit"))

    def test_sql_cte_ownership_and_join(self):
        def sql(name,stmt): return self.check(name,'fun find() = """'+stmt+'"""')
        self.assertFalse(sql("AlphaRepo","SELECT a.id FROM alpha a JOIN beta b ON a.id=b.id"))
        self.assertFalse(sql("AlphaRepo","SELECT id FROM gamma"))
        self.assertIn("find|repo-owner|beta",sql("AlphaRepo","SELECT id FROM beta"))
        self.assertTrue(sql("AlphaRepo","SELECT id FROM $dynamic"))
        self.assertTrue(sql("AlphaRepo","SELECT id FROM "))
        self.assertFalse(sql("AlphaRepo","UPDATE ONLY alpha SET x=1"))
        self.assertIn("find|repo-owner|gamma",sql("AlphaRepo","UPDATE gamma SET x=1"))
        self.assertIn("find|repo-owner|beta",sql("AlphaRepo","WITH x AS (DELETE FROM beta RETURNING id) SELECT id FROM alpha"))
        self.assertTrue(sql("RowsQuery","WITH x AS (UPDATE alpha SET n=1 RETURNING id) SELECT id FROM x"))
        self.assertTrue(sql("RowsQuery","SELECT id FROM alpha FOR NO KEY UPDATE"))
        lock = "SELECT a.id FROM alpha a JOIN beta b ON a.id=b.id FOR NO KEY UPDATE OF a"
        self.assertFalse(sql("AlphaRepo", lock))
        self.assertIn("find|read-lock|alpha", sql("RowsQuery", lock))
        self.assertIn("find|repo-owner|beta", sql("AlphaRepo", "WITH x AS (" + lock + ") UPDATE beta SET n=1"))
        for name in ("Payload","HistoryManager","ExampleController","EntryJob","CoordinatorFacade","EntryService"):
            self.assertTrue(sql(name,"SELECT id FROM alpha"))

    def test_reasons_and_safe_values(self):
        self.assertTrue(self.check("Value",'fun bad(n: JsonNode) = n.stringValue()'))
        self.assertFalse(self.check("Value",'fun good(n: JsonNode) = if (n.isString) n.stringValue() else ""'))
        self.assertTrue(self.check("Value",'fun bad(a: JsonNode,b: JsonNode) = if (a.isString) b.stringValue() else ""'))
        for sample in ("if (!n.isString) n.stringValue()", "if (!n.isString) return n.stringValue()",
                       "if (n.isString) 1 else n.stringValue()",
                       "fun a(n: JsonNode) = n.isString\nfun b(n: JsonNode) = n.stringValue()",
                       "a.takeIf { it.isString }; n.stringValue()"):
            self.assertTrue(self.check("Value",sample),sample)
        self.assertFalse(self.check("Value","fun text(n: JsonNode) = n.takeIf { it.isString }?.stringValue()"))
        self.assertFalse(self.check("Value","fun text(n: JsonNode) { if (!n.isString) return null\n return n.stringValue() }"))
        self.assertTrue(self.check("Payload","fun load(c: BrokerClient) = c.fetch()"))
        self.assertTrue(self.check("Value",'fun parse() = Regex("x*")'))
        self.assertFalse(self.check("Value",'// regex: test fixture for a justified expression\nfun parse() = Regex("x*")'))
        deep = "fun walk() {"+"if (ok) {"*6+"call()"+"}"*7
        self.assertTrue(self.check("Value",deep))
        self.assertFalse(self.check("Value","// nesting: one callback owns each resource\n"+deep))
        self.assertTrue(self.check("Route","fun load() = service.load().block()","gateway"))
        self.assertFalse(self.check("Value",'fun label() = "not code: Thread.sleep or {{"'))

    def test_schema_nullability_audit_and_duplicate_exemptions(self):
        fields = "id bigint PRIMARY KEY, create_time timestamp NOT NULL, last_update_time timestamp NOT NULL, deleted boolean NOT NULL"
        owners = {"alpha":"directory/AlphaRepo"}
        good = f"CREATE TABLE alpha ({fields}, CONSTRAINT positive CHECK (id>0));"
        self.assertEqual([],list(schema_errors(good,owners)))
        self.assertTrue(list(schema_errors(good.replace("deleted boolean NOT NULL","deleted boolean"),owners)))
        self.assertTrue(list(schema_errors(good.replace("last_update_time","mtime"),owners)))
        self.assertTrue(list(schema_errors(good,{})))
        one = self.check("Value",'fun read() { query("SELECT id FROM alpha") }')
        twice = self.check("Value",'fun read() { query("SELECT id FROM alpha"); query("SELECT id FROM alpha") }')
        self.assertTrue(list(baseline_growth({"Value.kt":one},{"Value.kt":twice})))
        self.assertTrue(list(baseline_growth({"Value.kt":one},{"Other.kt":one})))
        self.assertFalse(list(baseline_growth({"Value.kt":one},{})))


class DirectoryWidthTest(unittest.TestCase):
    billing = "control/src/main/kotlin/org/zooway/control/billing"

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name)
        tools = self.repo / "tools"
        tools.mkdir()
        for name in ("check_architecture.py", "architecture_rules.py", "check_service_boundaries.py", "postgres_migrations.py"):
            shutil.copyfile(TOOLS / name, tools / name)
        for name in ("control_table_owners.json", "control_legacy.json"):
            (tools / name).write_text("{}", encoding="utf-8")
        ddl = self.repo / DIRECTORY / "V1__init.sql"
        ddl.parent.mkdir(parents=True)
        ddl.write_bytes(b"SELECT 1;\n")
        ddl.with_name("V2__next.sql").write_bytes(b"SELECT 2;\n")
        (self.repo / RELEASED).write_text(json.dumps({ddl.name: hashlib.sha256(ddl.read_bytes()).hexdigest()}), encoding="utf-8")
        (self.repo / ".gitignore").write_text("target/\n", encoding="utf-8")
        self.git("init", "--quiet")

    def git(self, *args):
        return subprocess.check_output(["git", "-c", "core.autocrlf=false", *args], cwd=self.repo, text=True).strip()

    def snapshot(self):
        self.git("add", ".")
        self.git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "-c", "commit.gpgSign=false", "-c", "core.hooksPath=.git/no-hooks",
                 "commit", "--quiet", "-m", "test: snapshot directory widths")
        return self.git("rev-parse", "HEAD")

    def obsolete_manifest(self, limits):
        (self.repo / "tools/dir_width_legacy.json").write_text(json.dumps(limits), encoding="utf-8")

    def sources(self, directory, count):
        folder = self.repo / directory
        folder.mkdir(parents=True, exist_ok=True)
        language = directory.split("/")[3]
        package = ".".join(directory.split("/")[4:])
        ext = "java" if language == "java" else "kt"
        terminator = ";" if ext == "java" else ""
        paths = []
        for idx in range(count):
            name = language.capitalize() + str(idx)
            path = folder / f"{name}.{ext}"
            path.write_text(f"package {package}{terminator}\nclass {name} {{}}\n", encoding="utf-8")
            paths.append(path)
        return paths

    def check(self, *args, error=None, cwd=None):
        command = [sys.executable, "-B", str(self.repo / "tools/check_architecture.py"), *args]
        result = subprocess.run(command, cwd=cwd or self.repo, capture_output=True, text=True)
        self.assertEqual(0 if error is None else 1, result.returncode, result.stderr)
        if error is not None:
            self.assertIn(error, result.stderr)

    def test_frozen_migration_cannot_be_rewritten_even_with_an_updated_digest(self):
        ref = self.snapshot()
        self.check("--base", ref)
        original = self.repo / DIRECTORY / "V1__init.sql"
        original.write_bytes(b"SELECT 42;\n")
        self.check("--base", ref, error="Released migration was modified")
        digest = hashlib.sha256(original.read_bytes()).hexdigest()
        (self.repo / RELEASED).write_text(json.dumps({original.name: digest}), encoding="utf-8")
        self.check("--base", ref, error="checksum may not be removed or changed")

    def test_migrations_are_consecutive_unique_and_numeric(self):
        folder = self.repo / DIRECTORY
        for number in range(3, 11):
            (folder / f"V{number}__next.sql").write_text(f"SELECT {number};", encoding="utf-8")
        ddl = migration_sql(self.repo)
        self.assertLess(ddl.index("SELECT 9;"), ddl.index("SELECT 10;"))
        (folder / "V3__next.sql").rename(folder / "V2__other.sql")
        with self.assertRaises(ValueError) as duplicate:
            migration_sql(self.repo)
        self.assertIn("Duplicate migration", str(duplicate.exception))
        (folder / "V2__other.sql").unlink()
        with self.assertRaises(ValueError) as gap:
            migration_sql(self.repo)
        self.assertIn("consecutive", str(gap.exception))

    def test_incremental_columns_keep_nullability_constraints(self):
        ddl = "ALTER TABLE invoice ADD amount numeric(19,8) NOT NULL, ADD COLUMN state text NOT NULL;"
        self.assertEqual([], list(schema_errors(ddl, {})))
        self.assertIn("invoice.state: missing NOT NULL",
                      list(schema_errors(ddl.replace("text NOT NULL", "text CHECK (state IS NOT NULL)"), {})))
        self.assertIn("invoice: DROP NOT NULL is forbidden",
                      list(schema_errors("ALTER TABLE ONLY invoice ALTER COLUMN state DROP NOT NULL;", {})))
        for target in ("IF EXISTS invoice", "public.invoice", 'IF EXISTS ONLY "public"."invoice"', "invoice *"):
            with self.subTest(target=target):
                alter = "ALTER TABLE " + target
                self.assertIn("invoice.memo: missing NOT NULL",
                              list(schema_errors(alter + " ADD COLUMN IF NOT EXISTS memo text;", {})))
                self.assertIn("invoice: DROP NOT NULL is forbidden",
                              list(schema_errors(alter + " ALTER COLUMN metadata DROP NOT NULL;", {})))

    def test_cached_git_baseline_never_grandfathers_large_packages(self):
        self.sources(self.billing, 15)
        java = self.billing.replace("/kotlin/", "/java/")
        extra = self.sources(java, 1)[0]
        ref = self.snapshot()  # The baseline has 16 files and no directory manifest.
        extra.unlink()
        self.check("--module", "control", cwd=self.repo / "control")
        self.assertTrue((self.repo / "target/architecture-baseline.sha256").is_file())

        self.sources(java, 1)
        error = self.billing + ": 16 JVM source files exceed directory width limit 15"
        self.check("--module", "control", error=error, cwd=self.repo / "control")
        self.obsolete_manifest({self.billing: 16})
        self.check("--no-cache", "--base", ref, error=error)
        self.sources(java, 2)
        self.obsolete_manifest({self.billing: 17})
        self.check("--module", "control", error="17 JVM source files exceed directory width limit 15")

    def test_control_cannot_restore_retired_directory_allowances(self):
        self.snapshot()
        for name in ("catalog", "directory", "observability", "accounts", "billing"):
            with self.subTest(domain=name):
                domain = self.billing.replace("/billing", "/" + name)
                paths = self.sources(domain, 16)
                error = domain + ": 16 JVM source files exceed directory width limit 15"
                self.check("--module", "control", error=error)
                self.obsolete_manifest({domain: 16})
                self.check("--module", "control", error=error)
                paths[-1].unlink()

    def test_protocol_llm_cannot_reintroduce_its_retired_allowance(self):
        llm = "protocol/src/main/kotlin/org/zooway/protocol/llm"
        self.snapshot()
        self.sources(llm, 16)
        error = llm + ": 16 JVM source files exceed directory width limit 15"
        self.check("--module", "protocol", error=error)
        self.obsolete_manifest({llm: 16})
        self.check("--module", "protocol", error=error)

    def test_older_git_manifest_does_not_raise_the_fixed_limit(self):
        paths = self.sources(self.billing, 18)
        self.obsolete_manifest({self.billing: 18})
        old = self.snapshot()
        paths[17].unlink()
        error = "17 JVM source files exceed directory width limit 15"
        self.check("--module", "control", error=error)
        self.obsolete_manifest({self.billing: 17})
        self.check("--module", "control", error=error)
        for path in paths[15:17]:
            path.unlink()
        (self.repo / "tools/dir_width_legacy.json").unlink()
        self.check("--no-cache", "--base", old)
        retired = self.snapshot()
        self.sources(self.billing, 16)
        self.obsolete_manifest({self.billing: 16})
        self.snapshot()  # Current HEAD reintroduced the old file.
        error = self.billing + ": 16 JVM source files exceed directory width limit 15"
        self.check("--no-cache", "--base", retired, error=error)
        self.check("--no-cache", "--base", old, error=error)

    def test_unlisted_package_combines_languages_across_module_entry_points(self):
        folder = "common/src/main/java/org/zooway/common/values"
        self.sources(folder, 15)
        self.sources(folder + "/child", 15)
        self.sources(folder.replace("/main/", "/test/"), 16)
        self.snapshot()
        self.check("--no-cache")
        kotlin = folder.replace("/java/", "/kotlin/")
        self.sources(kotlin, 1)
        error = kotlin + ": 16 JVM source files exceed directory width limit 15"
        self.check("--module", "control", cwd=self.repo / "control", error=error)
        self.check("--module", "zooway-parent", error=error)

    def test_provider_rename_only_carries_the_single_vertex_adc_preflight(self):
        folder = "protocol/src/main/kotlin/org/zooway/protocol/provider/"
        old = folder + "vertex/GoogleAdc.kt"
        new = folder + "vertex/VertexAuth.kt"
        old_ark = folder + "ark/SeedreamImage.kt"
        ark = folder + "ark/ArkImage.kt"
        for source in (old, old_ark):
            previous = self.repo / source
            previous.parent.mkdir(parents=True)
            previous.touch()
        key = "validate|reactive-blocking|block"
        delegate = "configured|jackson-string|it"
        images = {"resultCount|jackson-string|encoded": 1, "validate|jackson-string|?": 1}
        manifest = self.repo / "tools/control_legacy.json"
        manifest.write_text(json.dumps({old: {key: 1, delegate: 1}, old_ark: images}), encoding="utf-8")
        self.snapshot()
        (self.repo / old).rename(self.repo / new)
        (self.repo / old_ark).rename(self.repo / ark)
        manifest.write_text(json.dumps({new: {key: 1}}), encoding="utf-8")
        # Isolate the comparison against Git from the per-module scan of current source.
        self.check("--module", "zooway-parent")
        error = new + ": legacy baseline may only shrink"
        (self.repo / old).touch()
        self.check("--module", "zooway-parent", error=error)
        (self.repo / old).unlink()
        for entries in ({old: {key: 1}, new: {key: 1}}, {new: {key: 2}},
                        {new: {"other|reactive-blocking|block": 1}}, {new: {"validate|jackson-string|block": 1}},
                        {new: {key: 1, delegate: 1}}):
            manifest.write_text(json.dumps(entries), encoding="utf-8")
            self.check("--module", "zooway-parent", error=error)
        for image_key in images:
            manifest.write_text(json.dumps({new: {key: 1}, ark: {image_key: 1}}), encoding="utf-8")
            self.check("--module", "zooway-parent", error=ark + ": legacy baseline may only shrink")
        manifest.write_text("{}", encoding="utf-8")
        self.check("--module", "zooway-parent")

    def test_switching_language_roots_preserves_the_fixed_limit(self):
        java = self.billing.replace("/kotlin/", "/java/")
        self.sources(java, 16)
        self.obsolete_manifest({java: 16})
        self.snapshot()
        self.check("--module", "control", error=java + ": 16 JVM source files exceed directory width limit 15")
        (self.repo / java / "Java15.java").unlink()
        self.check("--module", "control")
        self.sources(self.billing, 1)
        self.obsolete_manifest({self.billing: 16})
        self.check("--module", "control", error=self.billing + ": 16 JVM source files exceed directory width limit 15")


if __name__ == "__main__":
    unittest.main()
