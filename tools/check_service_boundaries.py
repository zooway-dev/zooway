"""Check production dependencies, including inlined Kotlin references and JVM annotations."""

import argparse
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile


ROOT = Path(__file__).resolve().parents[1]
MODULES = {"gateway", "protocol", "control", "common"}
PREFIX = "org.zooway."
BOOTSTRAPS = {
    "gateway.embedded.EmbeddedProtocolConfiguration": "protocol.embedded.EmbeddedProtocol",
    "gateway.embedded.GatewayControlInitializer": "control.ControlApplication",
}
REACTOR_OVERLAYS = (
    "gateway/src/main/java/reactor/core/publisher/FluxConcatArray.java",
    "protocol/src/main/java/reactor/core/publisher/FluxConcatArray.java",
)
REACTOR_OVERLAY_CLASSES = (
    "BOOT-INF/classes/reactor/core/publisher/FluxConcatArray.class",
    "BOOT-INF/classes/reactor/core/publisher/FluxConcatArray$ConcatArraySubscriber.class",
    "BOOT-INF/classes/reactor/core/publisher/FluxConcatArray$ConcatArrayDelayErrorSubscriber.class",
)
REACTOR_OVERLAY_LICENSE = "META-INF/licenses/reactor-core/LICENSE"
REACTOR_RUNTIME_FORBIDDEN = (
    "reactor/core/publisher/",
    "META-INF/licenses/reactor-core/",
)
PROVIDER_PREFIXES = {name.lower(): name for name in (
    "Ark", "Azure", "Bailian", "Bedrock", "DeepSeek", "Kimi", "OpenRouter", "Vertex",
)}
PROVIDER_SUFFIXES = {
    "Settings", "Transport", "Auth", "PrepaidPolicy", "TokenUsage", "MediaAdapter", "MediaPrepaid",
    "MediaTasks", "MediaUsage", "Image", "Video", "BatchAdapter", "RealtimeAdapter", "RealtimeUsage",
}
PROVIDER_FILE_EXCEPTIONS = {
    "BedrockEventStream": "AWS 二进制 EventStream 的帧边界解析与 CRC 校验独立于具体协议的 Client 和 Wire。",
}


def provider_filename_errors(path, package):
    root = PREFIX + "protocol.provider"
    if package != root and not package.startswith(root + "."):
        return
    provider = package.removeprefix(root + ".").partition(".")[0]
    prefix = PROVIDER_PREFIXES.get(provider)
    if prefix and path.stem.startswith(prefix):
        suffix = path.stem[len(prefix):]
        if suffix in PROVIDER_SUFFIXES or PROVIDER_FILE_EXCEPTIONS.get(path.stem):
            return
        for role in ("Client", "Wire"):
            if suffix.endswith(role):
                protocol = suffix.removesuffix(role)
                if protocol.isascii() and protocol.isalnum() and protocol[0].isupper():
                    return
    expected = f"文件名应以 {prefix} 开头" if prefix else "请在 PROVIDER_PREFIXES 登记所属厂商包及名称"
    yield f"{path}: {expected}，须使用标准后缀，或在允许表及 docs/protocol.md 中说明新增理由后登记"


def permitted(caller, target):
    service = caller.partition(".")[0]
    other = target.partition(".")[0]
    # EmbeddedProtocol scans the package by name. Only a provider may depend on its classes.
    if service == "protocol" and target.startswith("protocol.provider."):
        return caller.startswith("protocol.provider.")
    if service == "control" and target.startswith("control.api."):
        if not caller.startswith("control.api.") or caller.split(".")[2] != target.split(".")[2]:
            return False
    if service == "control" and target.startswith("control.reporting."):
        return (caller.startswith(("control.api.admin.", "control.reporting.")) or
                (caller == "control.api.portal.observability.TeamAuditController" and target == "control.reporting.TeamAuditHistoryQuery"))
    if other == service or other == "common" or other not in MODULES:
        return True
    outer = caller.partition("$")[0]
    return BOOTSTRAPS.get(outer) == target


# Include annotations with fully qualified names and both Spring route registration styles.
GATEWAY_MAPPINGS = {"RestController", "Controller", "GetMapping", "PostMapping", "PutMapping", "PatchMapping",
                    "DeleteMapping", "RequestMapping", "RouteLocatorBuilder", "RouterFunction", "RouterFunctions",
                    "RequestMappingHandlerMapping", "registerMapping", "coRouter", "RouteDefinitionLocator"}


def source_words(content):
    code = "\n".join(" ".join(line.split('"')[::2]) for line in content.splitlines()
                     if not line.lstrip().startswith(("//", "/*", "*")))
    return "".join(char if char.isalnum() or char == "_" else " " for char in code).split()


def gateway_api_errors(path, package, content):
    names = set(source_words(content))
    binding = bool(names & GATEWAY_MAPPINGS)
    if package == PREFIX + "gateway.api.paths":
        if not path.stem.endswith("Endpoints") or binding or names & {"Component", "Service", "EventListener", "Scheduled"}:
            yield f"{path}: gateway.api.paths is for shared public route definitions"
        return
    if package != PREFIX + "gateway.api":
        if binding:
            yield f"{path}: declare public HTTP endpoints in gateway.api"
        return
    if not binding:
        yield f"{path}: gateway.api is for public HTTP declarations"
    if names & {"WebFilter", "GlobalFilter", "HttpHandler", "Scheduled", "EventListener", "SmartLifecycle", "Repository", "Service"}:
        yield f"{path}: move filters, workers and services out of gateway.api"


DB_PACKAGES = ("org.springframework.jdbc.", "org.springframework.transaction.", "java.sql.", "javax.sql.",
               "org.springframework.r2dbc.", "io.r2dbc.spi.", "jakarta.persistence.", PREFIX + "control.db.",
               PREFIX + "control.maintenance.partition.")
DB_TYPES = {"JdbcTemplate", "JdbcOperations", "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations",
            "JdbcClient", "DataSource", "Transactional", "TransactionTemplate", "TransactionOperations",
            "PlatformTransactionManager", "TransactionManager", "CatalogDatabase", "EntityManager", "DatabaseClient"}


def reporting_reader(caller):
    return caller.startswith("control.reporting.") or caller.partition("$")[0] in {
        "control.maintenance.ControlDatabaseConfiguration", "control.maintenance.ReportingDatabase"}


def control_bytecode_data_error(caller, target):
    if target in {PREFIX + "control.maintenance.ReportingDatabase", PREFIX + "control.db.ReportingDatabase"} and not reporting_reader(caller):
        return f"{caller} -> {target}: reserve the reporting data source for control.reporting"
    if caller.startswith("control.api.") and (target.startswith(DB_PACKAGES) or target == PREFIX + "control.catalog.CatalogDatabase"):
        return f"{caller} -> {target}: move database access and transactions into the owning Control service"
    return None


def controller_tokens(source):
    """Yield code words and quoted literals, ignoring comments and character literals."""
    i = 0
    while i < len(source):
        if source.startswith("//", i):
            end = source.find("\n", i + 2)
            i = len(source) if end < 0 else end + 1
        elif source.startswith("/*", i):
            depth = 1
            i += 2
            while i < len(source) and depth:
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
        elif source[i] in "\"'":
            quote = '"""' if source.startswith('"""', i) else source[i]
            start = i + len(quote)
            i = start
            while i < len(source) and not source.startswith(quote, i):
                i += 2 if len(quote) == 1 and source[i] == "\\" else 1
            if quote != "'":
                yield "literal", source[start:i]
            i += len(quote)
        elif source[i].isalpha() or source[i] == "_":
            start = i
            while i < len(source) and (source[i].isalnum() or source[i] in "_."):
                i += 1
            yield "code", source[start:i]
        else:
            i += 1


def sql_literal(literal):
    statement = "\n".join(line for line in literal.splitlines() if not line.lstrip().startswith("--")).strip()
    words = statement.lstrip("(").upper().split()
    if len(words) < 2:
        return bool(words) and words[0].rstrip(";") in {"BEGIN", "COMMIT", "ROLLBACK"}
    head, second = words[:2]
    if head == "SELECT":
        return second[0] in "*?0123456789" or "FROM" in words or "(" in second or len(words) == 2
    if head in {"FROM", "WHERE", "HAVING"}:
        return True
    if head in {"AND", "OR"}:
        return any(mark in statement for mark in ("=", "<", ">", "?")) or bool({"IS", "IN", "EXISTS"} & set(words))
    if head in {"LIMIT", "OFFSET"}:
        return second[0] in "0123456789?:$"
    if head == "WITH":
        return "AS" in words
    if head == "UPDATE":
        return "SET" in words
    return (head, second) in {("INSERT", "INTO"), ("DELETE", "FROM"), ("ORDER", "BY"), ("GROUP", "BY"),
                              ("START", "TRANSACTION"), ("SET", "TRANSACTION"),
                              ("LEFT", "JOIN"), ("INNER", "JOIN"), ("RIGHT", "JOIN"), ("CREATE", "TABLE"),
                              ("ALTER", "TABLE"), ("DROP", "TABLE"), ("FOR", "UPDATE")} or head == "JOIN"


def control_api_errors(path, package, content):
    words = source_words(content)
    names = set(words)
    if "ReportingDatabase" in names and not reporting_reader(package.removeprefix(PREFIX) + "." + path.stem):
        yield f"{path}: reserve the reporting data source for control.reporting"
    root = PREFIX + "control.api"
    if package != root and not package.startswith(root + "."):
        mappings = names & GATEWAY_MAPPINGS
        if package == PREFIX + "control.config" and path.stem == "PublicApiPaths":
            # Registers version aliases for existing handlers. Endpoint declarations still belong to control.api.
            mappings = mappings - {"RequestMappingHandlerMapping"}
        if mappings:
            yield f"{path}: declare Control HTTP endpoints in control.api"
        return
    parts = package.removeprefix(root + ".").split(".")
    if len(parts) != 2 or parts[0] not in ("admin", "portal", "internal") or not parts[1].isidentifier():
        yield f"{path}: place Control HTTP controllers in control.api.<admin|portal|internal>.<domain>"
    if not path.stem.endswith("Controller") or not names & {"Controller", "RestController"} or names & {
            "ControllerAdvice", "RestControllerAdvice", "Scheduled", "Service", "Repository", "WebFilter", "HandlerInterceptor"}:
        yield f"{path}: control.api is for HTTP controllers; move workers, advice and services to their owning packages"
    for kind, value in controller_tokens(content):
        if kind == "code" and (value.startswith(DB_PACKAGES) or DB_TYPES.intersection(value.split("."))):
            yield f"{path}: move database access and transactions into the owning Control service"
            return
        if kind == "literal" and sql_literal(value):
            yield f"{path}: move SQL and query fragments into the owning Control service"
            return


def source_checks(root, services=None):
    prefix_file = root / "common/src/main/kotlin/org/zooway/common/config/PublicApi.kt"
    prefixes = {}
    if prefix_file.exists():
        for line in prefix_file.read_text(encoding="utf-8").splitlines():
            if line.startswith("const val "):
                name, _, literal = line.removeprefix("const val ").partition(" = ")
                prefixes["$" + name] = literal.strip('"')

    def path_literals(line):
        for literal in line.split('"')[1::2]:
            name, slash, suffix = literal.partition("/")
            yield prefixes.get(name, name) + slash + suffix

    contracts = root / "gateway/src/main/kotlin/org/zooway/gateway/api/paths"
    path_contracts = set(contracts.glob("*Endpoints.kt"))
    public_paths = {value for file in path_contracts for line in file.read_text(encoding="utf-8").splitlines()
                    for value in path_literals(line) if value.startswith("/") and len(value) > 1
                    and value.rstrip("/") not in prefixes.values()}
    overlay_paths = [root / rel for rel in REACTOR_OVERLAYS]
    for service in sorted(MODULES if services is None else services):
        main = root / service / "src/main"
        for path in sorted(main.rglob("*")):
            if path.suffix not in (".kt", ".java"):
                continue
            content = path.read_text(encoding="utf-8")
            declaration = next((line for line in content.splitlines() if line.startswith("package ")), "")
            package = declaration.removeprefix("package ").strip().rstrip(";")
            source_dir = path.relative_to(main).parts
            caller = package.removeprefix(PREFIX) + "." + path.stem
            reactor_overlay = package == "reactor.core.publisher" and path in overlay_paths
            if not package.startswith(PREFIX + service + ".") and package != PREFIX + service and not reactor_overlay:
                yield f"{path.relative_to(root)}: unexpected package {package}"
            elif source_dir[0] not in ("kotlin", "java") or tuple(package.split(".")) != source_dir[1:-1]:
                yield f"{path.relative_to(root)}: source directory must match declared package {package}"
            if service == "protocol":
                yield from provider_filename_errors(path.relative_to(root), package)
                if package == PREFIX + "protocol.api" or package.startswith(PREFIX + "protocol.api."):
                    if not path.stem.endswith("Controller") or "@RestController" not in content:
                        yield f"{path.relative_to(root)}: protocol.api is for HTTP controllers"
            if service == "gateway":
                yield from gateway_api_errors(path.relative_to(root), package, content)
            if service == "control":
                yield from control_api_errors(path.relative_to(root), package, content)
            for number, line in enumerate(content.splitlines(), 1):
                literals = list(path_literals(line))
                if caller.startswith("gateway.api.") and any(
                        (value == "/admin" or value.startswith("/admin/"))
                        and not (caller == "gateway.api.ControlRoutes" and value in {"/admin", "/admin/**"})
                        and not (caller == "gateway.api.paths.DiagnosticEndpoints" and value == "/admin/v1/api/diagnostics")
                        for value in literals):
                    yield f"{path.relative_to(root)}:{number}: forward the /admin namespace in ControlRoutes; declare admin handlers in Control"
                if service == "gateway" and path not in path_contracts and any(
                        value == route or value.startswith(route + "/") for value in literals for route in public_paths):
                    yield f"{path.relative_to(root)}:{number}: use the public route contract in gateway.api.paths"
                value_injection = ("org.springframework.beans.factory.annotation.Value" in line or
                                   "@Value(" in line or ":Value(" in line)
                if package != PREFIX + service + ".config" and value_injection:
                    yield f"{path.relative_to(root)}:{number}: bind this property in the service configuration"
                for suffix in line.split(PREFIX)[1:]:
                    target = "".join(take_name(suffix))
                    if not permitted(caller, target):
                        yield f"{path.relative_to(root)}:{number}: {caller} -> {target}"
    present_overlays = [path for path in overlay_paths if path.exists()]
    if present_overlays:
        if len(present_overlays) != len(overlay_paths):
            missing = ", ".join(str(path.relative_to(root)) for path in overlay_paths if not path.exists())
            yield f"keep gateway and protocol FluxConcatArray overlays in sync or remove both (missing: {missing})"
        elif len({path.read_bytes() for path in present_overlays}) != 1:
            yield "gateway and protocol FluxConcatArray overlays must match byte-for-byte"


def take_name(text):
    for char in text:
        if char != "." and char != "_" and not char.isalnum():
            break
        yield char


def pom_checks(root):
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    for module in sorted(MODULES):
        pom = ET.parse(root / module / "pom.xml")
        for dep in pom.findall("m:dependencies/m:dependency", ns):
            if dep.findtext("m:groupId", namespaces=ns) != "org.zooway":
                continue
            target = dep.findtext("m:artifactId", namespaces=ns)
            embedded = module == "gateway" and target in {"control", "protocol"}
            if embedded and dep.findtext("m:classifier", namespaces=ns) == "runtime":
                continue
            if target != "common" or module == "common":
                yield f"{module}/pom.xml: disallowed project dependency {target}"


def project_version(root):
    pom = root / "pom.xml"
    if not pom.exists():
        return None
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    return ET.parse(pom).findtext("m:version", namespaces=ns)


def forbidden_runtime_entries(archive, label):
    leaks = sorted({name for name in archive.namelist()
                    if not name.endswith("/") and name.startswith(REACTOR_RUNTIME_FORBIDDEN)})
    if leaks:
        yield f"{label}: exclude Reactor overlay files ({', '.join(leaks)})"


def boot_overlay_entries(archive, label):
    raw_names = archive.namelist()
    seen = set()
    duplicates = set()
    for name in raw_names:
        if name.endswith("/"):
            continue
        if not name.startswith(("BOOT-INF/classes/reactor/core/publisher/", "META-INF/licenses/reactor-core/")):
            continue
        if name in seen:
            duplicates.add(name)
        seen.add(name)
    if duplicates:
        yield f"{label}: duplicate Reactor overlay ZIP entries ({', '.join(sorted(duplicates))})"
    expected = set(REACTOR_OVERLAY_CLASSES) | {REACTOR_OVERLAY_LICENSE}
    missing = sorted(entry for entry in (*REACTOR_OVERLAY_CLASSES, REACTOR_OVERLAY_LICENSE) if entry not in seen)
    if missing:
        yield f"{label}: missing Reactor overlay entries ({', '.join(missing)})"
    extra = sorted(name for name in seen if name not in expected)
    if extra:
        yield f"{label}: unexpected Reactor overlay entries ({', '.join(extra)})"


def nested_runtime_errors(archive, label, expected_name, disk_bytes):
    nested_runtimes = [name for name in archive.namelist()
                       if name.startswith("BOOT-INF/lib/protocol-")
                       and name.endswith("-runtime.jar")]
    if len(nested_runtimes) != 1 or (expected_name and nested_runtimes != [expected_name]):
        detail = f"{expected_name} only" if expected_name else "one protocol-runtime JAR"
        found = ", ".join(nested_runtimes) or "none"
        yield f"{label}: expected {detail} (found {found})"
        return
    nested = nested_runtimes[0]
    raw = archive.read(nested)
    with zipfile.ZipFile(io.BytesIO(raw)) as nested_archive:
        yield from forbidden_runtime_entries(nested_archive, f"{label}!/{nested}")
    if disk_bytes is not None and raw != disk_bytes:
        yield f"{label}!/{nested}: nested protocol-runtime JAR differs from disk artifact"


def resolve_packaged_jars(root, version):
    if version:
        runtime = root / "protocol/target/lib" / f"protocol-{version}-runtime.jar"
        protocol = root / "protocol/target" / f"protocol-{version}.jar"
        gateway = root / "gateway/target" / f"gateway-{version}.jar"
        return (
            [runtime] if runtime.exists() else [],
            [protocol] if protocol.exists() else [],
            [gateway] if gateway.exists() else [],
            f"BOOT-INF/lib/protocol-{version}-runtime.jar",
        )
    runtime_jars = sorted((root / "protocol/target/lib").glob("protocol-*-runtime.jar"))
    protocol_jars = [p for p in sorted((root / "protocol/target").glob("protocol-*.jar"))
                     if not p.name.endswith("-runtime.jar")]
    gateway_jars = sorted((root / "gateway/target").glob("gateway-*.jar"))
    return runtime_jars, protocol_jars, gateway_jars, None


def overlay_jar_checks(root, require_packaged=False):
    if not any((root / rel).exists() for rel in REACTOR_OVERLAYS):
        return
    version = project_version(root)
    runtime_jars, protocol_jars, gateway_jars, nested_name = resolve_packaged_jars(root, version)
    if require_packaged:
        for desc, jars in (("protocol runtime JAR", runtime_jars),
                           ("protocol executable JAR", protocol_jars),
                           ("gateway executable JAR", gateway_jars)):
            if len(jars) != 1:
                yield f"missing or ambiguous packaged {desc} (found {len(jars)})"
    disk_runtime_bytes = None
    for runtime_jar in runtime_jars:
        disk_runtime_bytes = runtime_jar.read_bytes()
        with zipfile.ZipFile(io.BytesIO(disk_runtime_bytes)) as archive:
            yield from forbidden_runtime_entries(archive, runtime_jar.relative_to(root).as_posix())
    packaged = {}
    for module, jars in (("protocol", protocol_jars), ("gateway", gateway_jars)):
        for jar_path in jars:
            label = jar_path.relative_to(root).as_posix()
            with zipfile.ZipFile(jar_path) as archive:
                jar_errors = list(boot_overlay_entries(archive, label))
                yield from jar_errors
                if not jar_errors:
                    packaged[module] = {entry: archive.read(entry)
                                        for entry in (*REACTOR_OVERLAY_CLASSES, REACTOR_OVERLAY_LICENSE)}
                if module == "gateway":
                    yield from nested_runtime_errors(archive, label, nested_name, disk_runtime_bytes)
    if "protocol" in packaged and "gateway" in packaged and packaged["protocol"] != packaged["gateway"]:
        yield "packaged protocol and gateway Reactor overlay entries must match byte-for-byte"


def embedded_runner_error(caller, target):
    # Embedded contexts only refresh(). Boot invokes runners exclusively in a standalone SpringApplication.
    if target not in ("org.springframework.boot.ApplicationRunner", "org.springframework.boot.CommandLineRunner"):
        return None
    owner = caller.partition("$")[0]
    if owner.startswith(("control.", "protocol.")) and owner not in (
            "control.ControlApplication", "control.ControlApplicationKt",
            "protocol.ProtocolApplication", "protocol.ProtocolApplicationKt"):
        return f"{caller} -> {target}: embedded startup does not run Spring Boot runners"
    return None


def bytecode_checks(root, require_packaged=False):
    jdk = os.environ.get("JAVA_HOME")
    tool = Path(jdk) / "bin" / ("jdeps.exe" if os.name == "nt" else "jdeps") if jdk else shutil.which("jdeps")
    for service in sorted(MODULES):
        classes = root / service / "target/classes"
        if not any(classes.rglob("*.class")):
            yield f"Build {service} before checking bytecode"
            continue
        run = subprocess.run([str(tool), "--multi-release", "21", "-verbose:class", "-filter:none", str(classes)],
                             capture_output=True, text=True, errors="replace", check=True)
        for line in run.stdout.splitlines():
            parts = line.split()
            if len(parts) < 3 or parts[1] != "->" or not parts[0].startswith(PREFIX):
                continue
            caller = parts[0][len(PREFIX):]
            error = embedded_runner_error(caller, parts[2]) or control_bytecode_data_error(caller, parts[2])
            if error:
                yield error
            if not parts[2].startswith(PREFIX):
                continue
            target = parts[2][len(PREFIX):]
            if not permitted(caller, target):
                yield f"{caller} -> {target}"
    yield from overlay_jar_checks(root, require_packaged=require_packaged)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bytecode", action="store_true", help="also verify all compiled main classes with JDK 21")
    parser.add_argument("--packaged", action="store_true",
                        help="require packaged protocol/gateway JARs and nested runtime JAR when Reactor overlays exist")
    args = parser.parse_args()
    errors = list(pom_checks(ROOT)) + list(source_checks(ROOT))
    if args.bytecode:
        errors.extend(bytecode_checks(ROOT, require_packaged=args.packaged))
    elif args.packaged:
        errors.extend(overlay_jar_checks(ROOT, require_packaged=True))
    if errors:
        print("\n".join(sorted(set(errors))), file=sys.stderr)
        return 1
    parts = ["source", "Maven"]
    if args.bytecode:
        parts.append("bytecode")
    if args.packaged:
        parts.append("packaged")
    print(f"Backend service boundaries verified ({', '.join(parts)}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
