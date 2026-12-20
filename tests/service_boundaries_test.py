"""Regression fixtures for service boundaries that Kotlin can erase from JVM bytecode."""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
import unittest
import warnings
import zipfile

from tools.check_service_boundaries import (
    REACTOR_OVERLAY_CLASSES,
    REACTOR_OVERLAY_LICENSE,
    bytecode_checks,
    control_bytecode_data_error,
    overlay_jar_checks,
    source_checks,
)
from tools.protocol_dependencies import analyze, cycle_edges, reports


class ServiceBoundariesTest(unittest.TestCase):
    def test_reports_every_edge_in_direct_and_indirect_cycles(self):
        cycle = {("A", "B"), ("B", "C"), ("C", "A"), ("D", "E"), ("E", "D")}
        graph = reports(set("ABCDEF"), cycle | {("C", "D"), ("E", "F")})["files"]
        self.assertEqual(cycle, set(cycle_edges(graph["cyclic_components"], graph["dependencies"])))

    def test_distinguishes_package_cycles_from_indirect_file_cycles(self):
        files = {"tasks/Register.kt", "tasks/Recover.kt", "billing/Hold.kt", "billing/Settle.kt"}
        edges = {("tasks/Register.kt", "billing/Hold.kt"), ("billing/Settle.kt", "tasks/Recover.kt")}
        graph = reports(files, edges)
        self.assertEqual([["billing", "tasks"]], graph["packages"]["cyclic_components"])
        self.assertEqual([], graph["files"]["cyclic_components"])
        edges.update({("billing/Hold.kt", "tasks/Recover.kt"), ("tasks/Recover.kt", "tasks/Register.kt")})
        self.assertEqual([["billing/Hold.kt", "tasks/Recover.kt", "tasks/Register.kt"]],
                         reports(files, edges)["files"]["cyclic_components"])

    def test_protocol_package_cycle_includes_erased_kotlin_references(self):
        self.fixture("protocol.catalog", "Names", 'internal const val MODEL = "model"\ninternal inline fun allow() = true')
        self.fixture("protocol.llm.transport", "Binding",
                     "import org.zooway.protocol.catalog.MODEL as FIELD\nimport org.zooway.protocol.catalog.allow")
        # A different pair of files contributes the opposite edge through compiled bytecode.
        classes = {"org.zooway.protocol.catalog.Factory": "catalog/Factory.kt",
                   "org.zooway.protocol.llm.transport.Wire": "llm/transport/Wire.kt"}
        listing = "org.zooway.protocol.catalog.Factory -> org.zooway.protocol.llm.transport.Wire protocol"
        with patch("tools.protocol_dependencies.source_files", return_value=classes), \
                patch("tools.protocol_dependencies.jdk", return_value=listing):
            report = analyze(self.root, self.root / "protocol/src/main/kotlin/org/zooway/protocol")
        self.assertEqual([], report["packages"]["cyclic_components"])
        combined = report["including_inline_sources"]
        self.assertEqual([], combined["files"]["cyclic_components"])
        self.assertEqual([["catalog", "llm/transport"]], combined["packages"]["cyclic_components"])
        self.assertEqual(["org.zooway.protocol.catalog.MODEL", "org.zooway.protocol.catalog.allow"],
                         report["inline_source_edges"][0]["symbols"])

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.fixture("common.config", "PublicApi", 'const val MODEL_API_PREFIX = "/gateway"\nconst val ADMIN_API_PREFIX = "/admin/v1/api"')
        self.fixture("gateway.api.paths", "MediaEndpoints", 'val imagePath = "$MODEL_API_PREFIX/v1/images/generations"')
        self.fixture("gateway.api.paths", "ChatEndpoints", 'val chatPath = "/v1/chat/completions"')

    def fixture(self, package, name, source):
        module = package.split(".")[0]
        folder = self.root / module / "src/main/kotlin/org/zooway" / package.replace(".", "/")
        folder.mkdir(parents=True, exist_ok=True)
        (folder / (name + ".kt")).write_text(f"package org.zooway.{package}\n{source}\n", encoding="utf-8")

    def test_reactor_overlay_exception_requires_matching_gateway_and_protocol_files(self):
        gateway_folder = self.root / "gateway/src/main/java/reactor/core/publisher"
        protocol_folder = self.root / "protocol/src/main/java/reactor/core/publisher"
        gateway_folder.mkdir(parents=True)
        protocol_folder.mkdir(parents=True)
        gateway_overlay = gateway_folder / "FluxConcatArray.java"
        protocol_overlay = protocol_folder / "FluxConcatArray.java"
        other = protocol_folder / "Other.java"
        gateway_overlay.write_text("package reactor.core.publisher;\n", encoding="utf-8")
        missing_error = ("keep gateway and protocol FluxConcatArray overlays in sync or remove both "
                         f"(missing: {protocol_overlay.relative_to(self.root)})")
        self.assertEqual([missing_error], list(source_checks(self.root)))
        protocol_overlay.write_text("package reactor.core.publisher;\n// drift\n", encoding="utf-8")
        self.assertEqual(["gateway and protocol FluxConcatArray overlays must match byte-for-byte"],
                         list(source_checks(self.root)))
        protocol_overlay.write_text("package reactor.core.publisher;\n", encoding="utf-8")
        self.assertEqual([], list(source_checks(self.root)))
        other.write_text("package reactor.core.publisher;\n", encoding="utf-8")
        adjacent_error = f"{other.relative_to(self.root)}: unexpected package reactor.core.publisher"
        self.assertEqual([adjacent_error], list(source_checks(self.root)))
        gateway_overlay.write_text("package reactor.core.other;\n", encoding="utf-8")
        protocol_overlay.write_text("package reactor.core.other;\n", encoding="utf-8")
        self.assertCountEqual([
            adjacent_error,
            f"{gateway_overlay.relative_to(self.root)}: unexpected package reactor.core.other",
            f"{protocol_overlay.relative_to(self.root)}: unexpected package reactor.core.other",
        ], list(source_checks(self.root)))

    def _write_zip(self, path, entries):
        path.parent.mkdir(parents=True, exist_ok=True)
        items = entries.items() if isinstance(entries, dict) else entries
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(path, "w") as archive:
                for name, data in items:
                    archive.writestr(name, data)

    def test_reactor_overlay_jar_checks_catch_runtime_leaks_and_missing_boot_entries(self):
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>0.1.0-SNAPSHOT</version></project>\n',
            encoding="utf-8",
        )
        for rel in ("gateway/src/main/java/reactor/core/publisher/FluxConcatArray.java",
                    "protocol/src/main/java/reactor/core/publisher/FluxConcatArray.java"):
            path = self.root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("package reactor.core.publisher;\n", encoding="utf-8")
        good_overlay = {name: b"same" for name in (*REACTOR_OVERLAY_CLASSES, REACTOR_OVERLAY_LICENSE)}
        runtime_path = self.root / "protocol/target/lib/protocol-0.1.0-SNAPSHOT-runtime.jar"
        protocol_jar = self.root / "protocol/target/protocol-0.1.0-SNAPSHOT.jar"
        gateway_jar = self.root / "gateway/target/gateway-0.1.0-SNAPSHOT.jar"
        nested_key = "BOOT-INF/lib/protocol-0.1.0-SNAPSHOT-runtime.jar"
        disk_label = "protocol/target/lib/protocol-0.1.0-SNAPSHOT-runtime.jar"
        nested_label = f"gateway/target/gateway-0.1.0-SNAPSHOT.jar!/{nested_key}"

        missing_all = list(overlay_jar_checks(self.root, require_packaged=True))
        self.assertEqual(3, len(missing_all), missing_all)
        self.assertEqual([], list(overlay_jar_checks(self.root, require_packaged=False)))

        self._write_zip(runtime_path, {"org/zooway/protocol/ProtocolApplication.class": b"ok"})
        clean_runtime_bytes = runtime_path.read_bytes()
        self._write_zip(protocol_jar, good_overlay)
        self._write_zip(gateway_jar, {**good_overlay, nested_key: clean_runtime_bytes})
        self.assertEqual([], list(overlay_jar_checks(self.root, require_packaged=True)))

        # Missing nested runtime JAR inside gateway.jar is rejected even without require_packaged.
        self._write_zip(gateway_jar, good_overlay)
        self.assertEqual(
            [f"gateway/target/gateway-0.1.0-SNAPSHOT.jar: expected {nested_key} only (found none)"],
            list(overlay_jar_checks(self.root, require_packaged=False)),
        )

        # Dual-version nested runtime JARs inside gateway.jar are rejected even if the current version is clean.
        old_runtime_path = self.root / "protocol/target/lib/protocol-0.0.9-runtime.jar"
        self._write_zip(old_runtime_path, {"reactor/core/publisher/FluxConcatArray.class": b"old-leak"})
        old_nested_key = "BOOT-INF/lib/protocol-0.0.9-runtime.jar"
        self._write_zip(gateway_jar, {
            **good_overlay,
            nested_key: clean_runtime_bytes,
            old_nested_key: old_runtime_path.read_bytes(),
        })
        self.assertEqual(
            [f"gateway/target/gateway-0.1.0-SNAPSHOT.jar: expected {nested_key} only (found {nested_key}, {old_nested_key})"],
            list(overlay_jar_checks(self.root, require_packaged=True)),
        )
        old_runtime_path.unlink()

        # Two clean runtime JARs with different bytes between disk and nested copies are rejected independently.
        self._write_zip(runtime_path, {"org/zooway/protocol/ProtocolApplication.class": b"v2"})
        self._write_zip(gateway_jar, {**good_overlay, nested_key: clean_runtime_bytes})
        self.assertEqual(
            [f"{nested_label}: nested protocol-runtime JAR differs from disk artifact"],
            list(overlay_jar_checks(self.root, require_packaged=True)),
        )

        # Disk-only runtime leak (nested copy stays clean) reports exact disk label + mismatch.
        self._write_zip(runtime_path, {
            "reactor/core/publisher/FluxConcatArray$ConcatArraySubscriber.class": b"leak",
            "reactor/core/publisher/Helper.class": b"leak",
            "META-INF/licenses/reactor-core/LICENSE": b"leak",
        })
        self._write_zip(gateway_jar, {**good_overlay, nested_key: clean_runtime_bytes})
        disk_errors = list(overlay_jar_checks(self.root, require_packaged=True))
        self.assertTrue(any(e.startswith(f"{disk_label}: exclude Reactor overlay files") and "Helper.class" in e for e in disk_errors), disk_errors)
        self.assertFalse(any(e.startswith(f"{nested_label}: exclude Reactor overlay files") for e in disk_errors), disk_errors)
        self.assertTrue(any(e == f"{nested_label}: nested protocol-runtime JAR differs from disk artifact" for e in disk_errors), disk_errors)

        # Nested-only runtime leak (disk copy stays clean) reports exact nested label only.
        leaked_runtime_bytes = runtime_path.read_bytes()
        self._write_zip(runtime_path, {"org/zooway/protocol/ProtocolApplication.class": b"ok"})
        self._write_zip(gateway_jar, {**good_overlay, nested_key: leaked_runtime_bytes})
        nested_errors = list(overlay_jar_checks(self.root, require_packaged=True))
        self.assertFalse(any(e.startswith(f"{disk_label}: exclude Reactor overlay files") for e in nested_errors), nested_errors)
        self.assertTrue(any(e.startswith(f"{nested_label}: exclude Reactor overlay files") and "Helper.class" in e for e in nested_errors), nested_errors)

        # Duplicate ZIP entry, extra license file, and missing inner class in protocol.jar are all caught.
        self._write_zip(gateway_jar, {**good_overlay, nested_key: runtime_path.read_bytes()})
        dup_entries = [
            (REACTOR_OVERLAY_CLASSES[0], b"same"),
            (REACTOR_OVERLAY_CLASSES[0], b"same"),
            (REACTOR_OVERLAY_CLASSES[2], b"same"),
            (REACTOR_OVERLAY_LICENSE, b"same"),
            ("META-INF/licenses/reactor-core/LICENSE.old", b"old"),
        ]
        self._write_zip(protocol_jar, dup_entries)
        boot_errors = list(overlay_jar_checks(self.root, require_packaged=True))
        self.assertTrue(any("duplicate Reactor overlay ZIP entries" in e for e in boot_errors), boot_errors)
        self.assertTrue(any("missing Reactor overlay entries" in e for e in boot_errors), boot_errors)
        self.assertTrue(any("unexpected Reactor overlay entries" in e and "LICENSE.old" in e for e in boot_errors), boot_errors)

        drifted_protocol = {**good_overlay, REACTOR_OVERLAY_CLASSES[0]: b"different"}
        self._write_zip(protocol_jar, drifted_protocol)
        self.assertEqual(["packaged protocol and gateway Reactor overlay entries must match byte-for-byte"],
                         list(overlay_jar_checks(self.root, require_packaged=True)))

    def test_protocol_core_only_knows_provider_contracts(self):
        self.fixture("protocol.embedded", "EmbeddedProtocol", '@ComponentScan("org.zooway.protocol.provider")')
        self.fixture("protocol.provider.ark", "ArkMediaAdapter", "import org.zooway.protocol.media.MediaApiHandler")
        self.fixture("protocol.provider.ark", "ArkMediaTasks", "import org.zooway.protocol.provider.ark.ArkMediaAdapter")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("protocol.media", "MediaProtocol", "import org.zooway.protocol.provider.ark.ArkMediaAdapter as Ark")
        self.fixture("protocol.catalog", "Registry", "val key = org.zooway.protocol.provider.kimi.CONST")
        self.fixture("protocol.providers", "Hooks", "import org.zooway.protocol.provider.ark.*")
        errors = list(source_checks(self.root))
        self.assertEqual(3, len(errors))
        for owner in ("media.MediaProtocol", "catalog.Registry", "providers.Hooks"):
            self.assertTrue(any(f"protocol.{owner} -> protocol.provider." in e for e in errors), errors)

    def test_protocol_provider_files_use_registered_prefixes_roles_and_exceptions(self):
        allowed = (("ark", "ArkSystemOneClient"), ("bailian", "BailianRealtimeUsage"), ("bedrock", "BedrockEventStream"),
                   ("deepseek", "DeepSeekPrepaidPolicy"), ("kimi", "KimiBatchAdapter"),
                   ("openrouter", "OpenRouterTransport"), ("vertex", "VertexClaudeWire"))
        for provider, name in allowed:
            self.fixture("protocol.provider." + provider, name, "class " + name)
        self.assertEqual([], list(source_checks(self.root)))
        rejected = (("ark", "PrepaidArkMedia"), ("ark", "BedrockEventStream"), ("ark", "ArkEventStream"),
                    ("deepseek", "DeepseekTransport"), ("vertex", "VertexWire"), ("vertex", "VertexgeminiClient"),
                    ("kimi", "KimiBatchAdapterExtra"), ("new", "NewSettings"))
        for provider, name in rejected:
            self.fixture("protocol.provider." + provider, name, "class " + name)
        errors = list(source_checks(self.root))
        self.assertEqual(len(rejected), len(errors), errors)
        for _, name in rejected:
            self.assertTrue(any(name + ".kt" in error and "docs/protocol.md" in error for error in errors), name)

    def test_bytecode_flags_synthetic_protocol_callers_but_accepts_provider_to_core(self):
        folder = self.root / "protocol/target/classes"
        folder.mkdir(parents=True)
        (folder / "Fixture.class").touch()
        listing = ("org.zooway.protocol.llm.ChatRoute$1 -> org.zooway.protocol.provider.ark.Wire protocol\n"
                   "org.zooway.protocol.provider.ark.Wire -> org.zooway.protocol.llm.transport.ChatWire protocol\n")
        with patch("tools.check_service_boundaries.MODULES", {"protocol"}), \
                patch("tools.check_service_boundaries.subprocess.run") as jdeps:
            jdeps.return_value.stdout = listing
            self.assertEqual(["protocol.llm.ChatRoute$1 -> protocol.provider.ark.Wire"], list(bytecode_checks(self.root)))

    def test_bytecode_flags_boot_runners_that_embedded_refresh_would_skip(self):
        folder = self.root / "control/target/classes"
        folder.mkdir(parents=True)
        (folder / "Fixture.class").touch()
        edges = [("control.config.Bootstrap$1", "boot.ApplicationRunner"),
                 ("protocol.config.Setup", "boot.CommandLineRunner"),
                 ("control.ControlApplication", "boot.CommandLineRunner"),
                 ("protocol.ProtocolApplicationKt", "boot.ApplicationRunner"),
                 ("gateway.GatewayApplication", "boot.ApplicationRunner"),
                 ("control.config.Setup", "beans.factory.SmartInitializingSingleton")]
        with patch("tools.check_service_boundaries.MODULES", {"control"}), \
                patch("tools.check_service_boundaries.subprocess.run") as jdeps:
            jdeps.return_value.stdout = "\n".join(
                f"org.zooway.{caller} -> org.springframework.{target} not found" for caller, target in edges)
            errors = list(bytecode_checks(self.root))
            self.assertEqual(2, len(errors), errors)
            self.assertIn("control.config.Bootstrap$1", errors[0])
            self.assertIn("protocol.config.Setup", errors[1])

    def test_only_embedded_bootstrap_can_import_an_application(self):
        self.fixture("gateway.embedded", "EmbeddedProtocolConfiguration", "import org.zooway.protocol.embedded.EmbeddedProtocol")
        self.fixture("gateway.embedded", "GatewayControlInitializer", "import org.zooway.control.ControlApplication")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("gateway.media", "MediaController", "import org.zooway.protocol.media.MediaProtocol as Media")
        self.fixture("common.media", "MediaWire", "import org.zooway.control.ControlApplication")
        errors = list(source_checks(self.root))
        self.assertEqual(2, len(errors))
        self.assertTrue(any("gateway.media.MediaController -> protocol.media.MediaProtocol" in e for e in errors))
        self.assertTrue(any("common.media.MediaWire -> control.ControlApplication" in e for e in errors))

    def test_catches_configuration_and_public_route_leaks_in_source(self):
        self.fixture("control.billing", "RealtimeWallet", 'class RealtimeWallet(@org.springframework.beans.factory.annotation.Value("4") val limit: Int)')
        self.fixture("protocol.api.http", "RequestFilter", "class RequestFilter")
        self.fixture("gateway.media", "MediaController", 'class MediaController { @org.springframework.web.bind.annotation.PostMapping("/gateway/v1/images/generations") fun create() = Unit }')
        errors = list(source_checks(self.root))
        self.assertEqual(4, len(errors))
        for expected in ("bind this property", "HTTP controllers", "public route contract", "declare public HTTP endpoints"):
            self.assertTrue(any(expected in e for e in errors), expected)

    def test_only_current_database_bootstrap_can_wire_the_reporting_pool(self):
        self.fixture("control.maintenance", "ControlDatabaseConfiguration", "class ControlDatabaseConfiguration(val db: ReportingDatabase)")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("control.config.bootstrap", "ControlDatabaseConfiguration", "class ControlDatabaseConfiguration(val db: ReportingDatabase)")
        errors = list(source_checks(self.root))
        self.assertEqual(1, len(errors), errors)
        self.assertIn("reserve the reporting data source", errors[0])

    def test_reporting_pool_lifecycle_and_partitions_stay_private_after_the_move(self):
        self.fixture("control.maintenance", "ReportingDatabase", "class ReportingDatabase")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("control.db", "ReportingDatabase", "class ReportingDatabase")
        errors = list(source_checks(self.root))
        self.assertEqual(1, len(errors), errors)
        self.assertIn("reserve the reporting data source", errors[0])
        pool = "org.zooway.control.maintenance.ReportingDatabase"
        for caller in ("control.reporting.BillDirectoryQuery", "control.maintenance.ControlDatabaseConfiguration",
                       "control.maintenance.ReportingDatabase$snapshot"):
            self.assertIsNone(control_bytecode_data_error(caller, pool))
        for caller in ("control.maintenance.PartitionMaintenance", "control.billing.Wallet", "control.db.ReportingDatabase"):
            self.assertIsNotNone(control_bytecode_data_error(caller, pool))
        self.assertIsNotNone(control_bytecode_data_error("control.billing.Wallet", "org.zooway.control.db.ReportingDatabase"))
        self.assertIsNotNone(control_bytecode_data_error("control.api.admin.storage.StorageController",
                                                       "org.zooway.control.maintenance.partition.DailyPartitions"))

    def test_wallet_cannot_read_from_the_reporting_pool(self):
        self.fixture("control.reporting", "BillDirectoryQuery", "class BillDirectoryQuery(val db: ReportingDatabase)")
        self.fixture("control.billing", "Wallet", "class Wallet(val db: ReportingDatabase)")
        self.fixture("control.accounts", "Authorization", "import org.zooway.control.reporting.BillDirectoryQuery")
        errors = list(source_checks(self.root))
        self.assertEqual(2, len(errors))
        self.assertTrue(any("reserve the reporting data source" in error for error in errors))
        self.assertTrue(any("control.accounts.Authorization -> control.reporting.BillDirectoryQuery" in error for error in errors))

    def test_portal_reporting_access_is_limited_to_its_team_audit_reader(self):
        self.fixture("control.api.portal.observability", "TeamAuditController",
                     "import org.zooway.control.reporting.TeamAuditHistory\n@RestController class TeamAuditController")
        self.assertTrue(any("TeamAuditHistory" in e for e in source_checks(self.root)))
        self.fixture("control.api.portal.observability", "TeamAuditController",
                     "import org.zooway.control.reporting.TeamAuditHistoryQuery\n@RestController class TeamAuditController")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("control.api.portal.observability", "TeamAuditController",
                     "import org.zooway.control.reporting.OperatorAuditHistoryQuery\n@RestController class TeamAuditController")
        self.fixture("control.api.portal.observability", "OtherController",
                     "import org.zooway.control.reporting.TeamAuditHistoryQuery\n@RestController class OtherController")
        errors = list(source_checks(self.root))
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(any("TeamAuditController -> control.reporting.OperatorAuditHistoryQuery" in e for e in errors))
        self.assertTrue(any("OtherController -> control.reporting.TeamAuditHistoryQuery" in e for e in errors))

    def test_shared_public_paths_cannot_register_their_own_handlers(self):
        self.fixture("gateway.api.paths", "AlternateEndpoints", "@RestController class AlternateEndpoints")
        errors = list(source_checks(self.root))
        self.assertEqual(1, len(errors))
        self.assertIn("shared public route definitions", errors[0])

    def test_gateway_api_contains_only_public_declarations(self):
        self.fixture("gateway.api", "ModelsController", '@RestController class ModelsController { val label = "Service" }')
        self.fixture("gateway.api", "ControlRoutes", "fun controlRoutes(builder: RouteLocatorBuilder) = builder.routes()")
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("gateway.api", "KeyCache", "class KeyCache")
        self.fixture("gateway.api", "BatchController", "@RestController class BatchController { @Scheduled fun retry() {} }")
        self.fixture("gateway.chat", "ChatRoutes", "fun routes(builder: RouteLocatorBuilder) = builder.routes()")
        errors = list(source_checks(self.root))
        self.assertEqual(3, len(errors))
        for expected in ("gateway.api is for public HTTP declarations", "move filters, workers", "declare public HTTP endpoints"):
            self.assertTrue(any(expected in e for e in errors), expected)

    def test_admin_is_forwarded_as_a_namespace_owned_by_control(self):
        self.fixture("gateway.api.paths", "DiagnosticEndpoints", 'const val BASE = "/admin/v1/api/diagnostics"')
        self.fixture("gateway.api", "ControlRoutes", 'fun proxy(builder: RouteLocatorBuilder) = builder.routes().path("/admin", "/admin/**")')
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("gateway.api", "LocalController", '@RestController class LocalController { @GetMapping("/admin/probe") fun get() = 1 }')
        self.fixture("gateway.api", "ControlRoutes", 'fun proxy(builder: RouteLocatorBuilder) = builder.routes().path("/admin/alerts")')
        errors = list(source_checks(self.root))
        self.assertEqual(2, len(errors))
        self.assertTrue(all("declare admin handlers in Control" in error for error in errors))

    def test_control_controllers_require_exactly_one_business_package(self):
        for package in ("control.api.admin", "control.api.portal", "control.api.internal",
                        "control.api.staff.billing", "control.api.admin.billing.history", "control.api.admin.2fa"):
            self.fixture(package, "BadController", "@RestController class BadController")
        errors = list(source_checks(self.root))
        self.assertEqual(6, len(errors), errors)
        self.assertTrue(all("control.api.<admin|portal|internal>.<domain>" in error for error in errors))

    def test_physical_directories_must_match_the_declared_package(self):
        self.fixture("control.api.admin.billing", "MovedController", "@RestController class MovedController")
        folder = self.root / "control/src/main/kotlin/org/zooway/control/api/admin"
        (folder / "billing/MovedController.kt").rename(folder / "MovedController.kt")
        errors = list(source_checks(self.root))
        self.assertEqual(1, len(errors), errors)
        self.assertIn("source directory must match declared package", errors[0])

    def test_controller_dependencies_cannot_cross_roles(self):
        self.fixture("control.api.portal.billing", "WalletController",
                     "import org.zooway.control.api.admin.billing.BillsController\n@RestController class WalletController")
        self.fixture("control.api.portal.account", "TeamAuditController",
                     "import org.zooway.control.reporting.TeamAuditHistoryQuery\n@RestController class TeamAuditController")
        errors = list(source_checks(self.root))
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(any("WalletController -> control.api.admin.billing.BillsController" in error for error in errors))
        self.assertTrue(any("portal.account.TeamAuditController -> control.reporting.TeamAuditHistoryQuery" in error for error in errors))

    def test_control_controllers_are_grouped_by_caller_and_domains_do_not_import_them(self):
        self.fixture("control.api.admin.accounts", "TeamsController", '@RestController class TeamsController')
        self.fixture("control.api.portal.billing", "WalletController", '@RestController class WalletController')
        self.fixture("control.api.internal.tasks", "TaskController", '@RestController class TaskController')
        self.assertEqual([], list(source_checks(self.root)))
        self.fixture("control.tasks", "Tasks", "import org.zooway.control.api.internal.tasks.TaskController as TasksHttp")
        self.fixture("control.billing", "Wallet", 'class Wallet { @org.springframework.web.bind.annotation.PostMapping("/internal/fund") fun fund() {} }')
        self.fixture("control.api", "CatalogController", "@RestController class CatalogController")
        self.fixture("control.api.portal.account", "TickerController", "@RestController class TickerController { @Scheduled fun tick() {} }")
        errors = list(source_checks(self.root))
        self.assertEqual(4, len(errors))
        for expected in ("Tasks -> control.api.internal.tasks.TaskController", "declare Control HTTP endpoints",
                         "control.api.<admin|portal|internal>.<domain>", "move workers, advice and services"):
            self.assertTrue(any(expected in e for e in errors), expected)

    def test_no_controller_may_use_database_access_or_transactions(self):
        for package, name, source in (
            ("portal", "AccountController", "import org.springframework.jdbc.core.JdbcTemplate as DB"),
            ("internal", "BatchMeteringController", "@org.springframework.transaction.annotation.Transactional"),
            ("admin", "ModelKeyHeadersController", "import java.sql.*"),
            ("admin", "ProviderProbeController", "import org.zooway.control.catalog.CatalogDatabase as Directory"),
            ("admin", "StorageController", "import org.zooway.control.maintenance.partition.DailyPartitions as Days"),
        ):
            self.fixture("control.api." + package + ".catalog", name, source + "\n@RestController class " + name)
            self.assertTrue(any(name in error and "database access and transactions" in error for error in source_checks(self.root)), name)
        for target in ("org.springframework.jdbc.core.JdbcOperations", "java.sql.ResultSet", "javax.sql.DataSource",
                       "org.springframework.transaction.annotation.Transactional", "org.zooway.control.catalog.CatalogDatabase"):
            self.assertIsNotNone(control_bytecode_data_error("control.api.admin.platform.ModelKeyHeadersController$read", target))
            self.assertIsNone(control_bytecode_data_error("control.catalog.CatalogAdministration", target))

    def test_controllers_cannot_pass_query_text_to_another_object(self):
        for literal in ('"SELECT 1"', '"""-- query\n  select count(*)\n from bills"""',
                        '" FROM portal_notice WHERE published"', '" AND deleted=false"', '"update bill set amount=?"',
                        '"BEGIN;"', '"START TRANSACTION"'):
            self.fixture("control.api.portal.billing", "BillsController",
                         '@RestController class BillsController { fun list() = bills.read(' + literal + ') }')
            self.assertTrue(any("SQL" in error for error in source_checks(self.root)), literal)
        self.fixture("control.api.portal.billing", "BillsController",
                     '// old "SELECT 1"\n/* "FROM table" */\n@RestController class BillsController { '
                     '@GetMapping("/reports/from") fun update() = bills.update("Select an account") }')
        self.assertEqual([], list(source_checks(self.root)))
