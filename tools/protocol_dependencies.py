"""Report dependencies inside a compiled backend service. Requires JDK 21."""
import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile


PREFIX = "org/zooway/protocol/"

def cycle_edges(groups, dependencies):
    edges = []
    for group in groups:
        members = set(group)
        for source in group:
            edges.extend((source, target) for target in sorted(members.intersection(dependencies[source])))
    return edges


def jdk(tool, *args):
    home = os.environ.get("JAVA_HOME")
    executable = Path(home) / "bin" / tool if home else tool
    return subprocess.check_output([executable, *args], encoding="utf-8", errors="replace")


def source_files(compiled, source_root=None):
    if compiled.is_dir():
        entries = [file.relative_to(compiled).as_posix() for file in (compiled / PREFIX).rglob("*.class")]
    else:
        with ZipFile(compiled) as jar:
            entries = [name for name in jar.namelist() if name.startswith(PREFIX) and name.endswith(".class")]
    if not entries:
        raise ValueError("Expected service class files or a plain service JAR")

    names = sorted(entry[:-6].replace("/", ".") for entry in entries)
    sources = {}
    # Bound the Windows command line when passing compiled classes to javap.
    for start in range(0, len(names), 50):
        batch = names[start:start + 50]
        listing = jdk("javap", "-J-Duser.language=en", "-sysinfo", "-classpath", str(compiled), *batch)
        classes = iter(batch)
        for line in listing.splitlines():
            line = line.strip()
            if line.startswith("Classfile "):
                current = next(classes)
                expected = current.replace(".", "/") + ".class"
                if not line.replace("\\", "/").endswith(expected):
                    raise ValueError("Unexpected javap class " + line)
            elif line.startswith('Compiled from "') and line.endswith('"'):
                package = current.replace(".", "/").removeprefix(PREFIX).rpartition("/")[0]
                sources[current] = (package + "/" if package else "") + line.split('"')[1]
        if next(classes, None) is not None:
            raise ValueError("Incomplete javap listing")

    # Kotlin can omit SourceFile on synthetic classes such as $WhenMappings.
    for name in names:
        # An inlined stdlib comparator can claim a Kotlin library file (e.g. Comparisons.kt).
        # Count its edges against the application caller, as with other generated inner classes.
        owner = name.partition("$$inlined$")[0]
        while "$" in owner:
            if owner in sources and (source_root is None or (source_root / sources[owner]).is_file()):
                break
            owner = owner.rsplit("$", 1)[0]
        sources[name] = sources[owner]
    return sources


def graph_report(nodes, edges):
    outgoing = {node: set() for node in nodes}
    incoming = {node: set() for node in nodes}
    for source, target in edges:
        if source != target:
            outgoing[source].add(target)
            incoming[target].add(source)

    def visit(node, graph, seen, finished):
        if node in seen:
            return
        seen.add(node)
        for other in sorted(graph[node]):
            visit(other, graph, seen, finished)
        finished.append(node)

    order, seen = [], set()
    for node in sorted(nodes):
        visit(node, outgoing, seen, order)
    seen.clear()
    components = []
    for node in reversed(order):
        group = []
        visit(node, incoming, seen, group)
        if len(group) > 1:
            components.append(sorted(group))
    pairs = [(source, target) for source in sorted(nodes) for target in sorted(outgoing[source])
             if source < target and source in outgoing[target]]
    return {"nodes": len(nodes), "edges": sum(map(len, outgoing.values())),
            "mutual_pairs": pairs, "cyclic_components": sorted(components, key=lambda g: (-len(g), g)),
            "dependencies": {node: sorted(outgoing[node]) for node in sorted(nodes)}}


def inline_references(root):
    # Kotlin inlines top-level constants and inline functions at the call site.
    # Explicit imports identify the source file even after the class reference disappears.
    prefix = PREFIX.replace("/", ".")
    sources, declarations = {}, {}
    for path in root.rglob("*.kt"):
        file = path.relative_to(root).as_posix()
        lines = path.read_text(encoding="utf-8-sig").splitlines()
        package = next(line[8:].strip() for line in lines if line.startswith("package "))
        if not (package + ".").startswith(prefix):
            raise ValueError("Expected the service package as the source root")
        sources[file] = package, lines
        for line in lines:
            signature = line.removeprefix("internal ").removeprefix("public ")
            if signature.startswith("const val "):
                name = signature[10:].split()[0].rstrip(":")
            elif signature.startswith("inline fun "):
                name = signature[11:].partition("(")[0].strip()
            else:
                continue
            declarations[package + "." + name] = file
    if not sources:
        raise ValueError("No Kotlin sources found")

    evidence = {}
    for file, (package, lines) in sources.items():
        imports = {line[7:].partition(" as ")[0] for line in lines if line.startswith("import ")}
        body = "\n".join(line for line in lines if not line.startswith(("package ", "import "))
                         and not line.lstrip().startswith(("//", "*", "/*")))
        words = set("".join(c if c.isalnum() or c == "_" else " " for c in body).split())
        for qualified, owner in declarations.items():
            if owner == file:
                continue
            namespace, _, name = qualified.rpartition(".")
            if (qualified in imports or qualified in body or
                    (namespace == package or namespace + ".*" in imports) and name in words):
                evidence.setdefault((file, owner), []).append(qualified)
    return evidence


def reports(files, edges):
    def package(file):
        return file.rpartition("/")[0] or "."

    return {"files": graph_report(files, edges), "packages": graph_report({package(f) for f in files},
            {(package(a), package(b)) for a, b in edges})}


def analyze(compiled, source_root=None):
    if compiled.is_file() and compiled.suffix.lower() != ".jar":
        # Spring Boot saves the ordinary JAR as .jar.original. jdeps uses the file extension to choose its reader.
        with TemporaryDirectory() as directory:
            jar = Path(directory) / "service.jar"
            shutil.copyfile(compiled, jar)
            return analyze(jar, source_root)
    sources = source_files(compiled, source_root)
    edges = set()
    for line in jdk("jdeps", "-q", "-filter:none", "-verbose:class", str(compiled)).splitlines():
        fields = line.split()
        if len(fields) >= 3 and fields[1] == "->" and fields[0] in sources and fields[2] in sources:
            edges.add((sources[fields[0]], sources[fields[2]]))
    files = set(sources.values())
    result = reports(files, edges)
    if source_root:
        evidence = inline_references(source_root)
        result["including_inline_sources"] = reports(files.union(f for pair in evidence for f in pair), edges.union(evidence))
        result["inline_source_edges"] = [{"from": a, "to": b, "symbols": sorted(names)}
                                         for (a, b), names in sorted(evidence.items()) if (a, b) not in edges]
    return result


def check_cycles(module, graphs, scope, file_package=None):
    failed = False
    for kind in ("packages", "files") if scope == "both" else (scope,):
        graph = graphs[kind]
        prefix = file_package.replace(".", "/") + "/" if file_package else ""
        checked = {node for node in graph["dependencies"] if node.startswith(prefix)}
        if not checked:
            raise ValueError(f"no compiled {kind} in the requested scope")
        # Inspect the full component so a cycle that leaves and re-enters this package is still caught.
        cycles = [group for group in graph["cyclic_components"] if checked.intersection(group)]
        for source, target in cycle_edges(cycles, graph["dependencies"]):
            print(f"{module} {kind}: reference in a cycle: {source} -> {target}", file=sys.stderr)
            failed = True
        print(f"{module}: {len(checked)} {kind} checked, {len(cycles)} cycle groups")
    return not failed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("compiled", type=Path, nargs="?")
    parser.add_argument("--module", choices=("protocol", "gateway", "control", "common"), default="protocol")
    parser.add_argument("--inline-sources", type=Path, help="also check imports and names of Kotlin top-level const/inline declarations")
    parser.add_argument("--forbid-cycles", choices=("packages", "files", "both"), help="fail if any group can reach itself through another member")
    parser.add_argument("--file-package", help="check file cycles touching this module-relative package or its descendants")
    args = parser.parse_args()
    if args.file_package and args.forbid_cycles != "files":
        parser.error("--file-package requires --forbid-cycles files")
    PREFIX = f"org/zooway/{args.module}/"
    compiled = args.compiled or Path(args.module) / "target/classes"
    sources = args.inline_sources
    if args.forbid_cycles and sources is None:
        sources = Path(args.module) / "src/main/kotlin" / PREFIX
    report = analyze(compiled.resolve(), sources)
    if args.forbid_cycles:
        try:
            if not check_cycles(args.module, report["including_inline_sources"], args.forbid_cycles, args.file_package):
                sys.exit(1)
        except ValueError as error:
            parser.error(str(error))
    else:
        print(json.dumps(report, ensure_ascii=False, indent=2))
