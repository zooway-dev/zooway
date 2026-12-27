"""Check JVM architecture, table ownership, directory widths and shrink-only legacy allowances."""
import argparse
import hashlib
import json
import subprocess
import sys
from collections import Counter
from pathlib import Path, PurePosixPath

from architecture_rules import source_rules
from check_service_boundaries import source_checks
from postgres_migrations import migration_sql

ROOT = Path(__file__).resolve().parents[1]
MODULES = ("common", "control", "gateway", "protocol")
TOOLS = ROOT / "tools"
BASELINE = "tools/control_legacy.json"
WIDTH_LIMIT = 15


def ddl_tokens(source):
    """Discard comments/quoted values; dollar-quoted procedure bodies cannot create phantom tables."""
    i = 0
    while i < len(source):
        c = source[i]
        if c.isspace():
            i += 1
        elif source.startswith("--",i):
            i = source.find("\n",i)
            if i < 0:
                return
        elif source.startswith("/*",i):
            end = source.find("*/",i+2)
            i = end+2 if end >= 0 else len(source)
        elif c == "$" and (end := source.find("$",i+1)) >= 0 and (end == i+1 or source[i+1:end].isidentifier()):
            marker = source[i:end+1]
            closing = source.find(marker,end+1)
            i = len(source) if closing < 0 else closing+len(marker)
        elif c in {"'", '"'}:
            end = i+1
            while end < len(source):
                end = source.find(c,end)
                if end < 0:
                    end = len(source)
                    break
                if source[end+1:end+2] != c:
                    break
                end += 2
            yield source[i+1:end].lower() if c=='"' else "?"
            i = end+1
        elif c.isalnum() or c == "_":
            end = i+1
            while end < len(source) and (source[end].isalnum() or source[end]=="_"):
                end += 1
            yield source[i:end].lower()
            i = end
        else:
            yield c
            i += 1


def altered_column_errors(tokens, table, start_index):
    # Split only top-level ALTER actions. Commas inside numeric precision or a CHECK
    # do not start a new column. An ADD cannot rely on a later migration for NOT NULL.
    action, depth = [], 0
    for index in range(start_index, len(tokens) + 1):
        token = tokens[index] if index < len(tokens) else ";"
        if not depth and token in (",", ";"):
            if action[:1] == ["add"] and action[1:2] not in (["constraint"], ["primary"], ["unique"], ["foreign"], ["check"]):
                start = 2 if action[1:2] == ["column"] else 1
                if action[start:start+3] == ["if", "not", "exists"]:
                    start += 3
                if start < len(action) and ("not", "null") not in zip(action, action[1:]):
                    yield f"{table}.{action[start]}: missing NOT NULL"
            if action[:1] == ["alter"] and action[-3:] == ["drop", "not", "null"]:
                yield f"{table}: DROP NOT NULL is forbidden"
            if token == ";":
                return
            action = []
        elif token == "(":
            depth += 1
        elif token == ")":
            depth -= 1
        elif not depth:
            action.append(token)


def schema_errors(ddl, owners):
    tokens = list(ddl_tokens(ddl))
    tables = set()
    for i,t in enumerate(tokens):
        if t == "alter" and tokens[i+1:i+2] == ["table"]:
            table = i + 2
            if tokens[table:table+2] == ["if", "exists"]:
                table += 2
            if tokens[table:table+1] == ["only"]:
                table += 1
            if tokens[table+1:table+2] == ["."]:
                table += 2
            if table >= len(tokens):
                yield "ALTER TABLE: missing table name"
                continue
            start = table + 1
            if tokens[start:start+1] == ["*"]:
                start += 1
            yield from altered_column_errors(tokens, tokens[table], start)
        if t!="create" or tokens[i+1:i+2]!=["table"]:
            continue
        table = tokens[i+2]
        if tokens[i+3:i+5] == ["partition","of"]:
            continue  # Attached storage inherits its parent's columns and production SQL.
        if tokens[i+3] != "(":
            yield f"{table}: unsupported table declaration"
            continue
        tables.add(table)
        fields, column = {}, []
        depth = 0
        for tok in tokens[i+4:]:
            if depth == 0 and tok in {",",")"}:
                if column and column[0] not in {"primary","foreign","constraint","unique","check","exclude"}:
                    pairs = set(zip(column,column[1:]))
                    fields[column[0]] = ("not","null") in pairs or ("primary","key") in pairs or "identity" in column
                column = []
                if tok == ")":
                    break
                continue
            if depth == 0:
                column.append(tok)
            depth += (tok=="(") - (tok==")")
        for col,non_null in fields.items():
            if not non_null:
                yield f"{table}.{col}: missing NOT NULL"
        for missing in {"create_time","last_update_time","deleted"} - fields.keys():
            yield f"{table}: missing {missing}"
    for table in sorted(tables ^ owners.keys()):
        yield f"{table}: migrations and Repo ownership manifest differ"
    for table, owner in owners.items():
        parts = owner.split("/")
        if len(parts)<2 or any(not part.isidentifier() for part in parts) or not parts[-1].endswith("Repo"):
            yield f"{table}: invalid domain/Repo path {owner}"


def baseline_growth(before, after):
    for path, entries in after.items():
        for key, n in entries.items():
            if not isinstance(n,int) or n <= 0 or n > before.get(path,{}).get(key,0):
                yield f"{path}: legacy baseline may only shrink: {key}"


def package_directory(directory):
    """Group the Java and Kotlin source roots of one module by package directory."""
    parts = directory.split("/")
    if parts[1:4] == ["src", "main", "java"]:
        parts[3] = "kotlin"
    return "/".join(parts)


def directory_widths(names):
    physical = Counter()
    for path in map(PurePosixPath, names):
        if path.parts[1:3] == ("src", "main") and path.suffix in {".kt", ".java"}:
            physical[path.parent.as_posix()] += 1
    widths = Counter()
    for directory, count in physical.items():
        kotlin = package_directory(directory)
        # Report a real directory. Prefer Kotlin when both roots contain files in this package.
        widths[kotlin if kotlin in physical else directory] += count
    return widths


def directory_width_errors(widths):
    for directory, count in sorted(widths.items()):
        if count > WIDTH_LIMIT:
            yield f"{directory}: {count} JVM source files exceed directory width limit {WIDTH_LIMIT}"


def files(module):
    src = ROOT / module / "src"
    return sorted(p for p in src.rglob("*") if p.suffix in {".kt", ".java"} and p.is_file())


def read_json(path, default=None):
    try:
        return json.loads(path.read_bytes())
    except (FileNotFoundError, ValueError):
        if default is not None:
            return default
        raise


def cache_version(owners, types):
    digest = hashlib.sha256()
    for name in ("architecture_rules.py","check_architecture.py","check_service_boundaries.py"):
        digest.update((TOOLS/name).read_bytes())
    digest.update(json.dumps(owners,sort_keys=True).encode())
    digest.update(" ".join(sorted(types)).encode())
    return digest.hexdigest()


def scan(module, paths, owners, types, baseline, version, use_cache):
    errors = []
    tables = set()
    cache = ROOT / module / "target" / "architecture-check.json"
    prior = read_json(cache,{}) if use_cache else {}
    entries = prior.get("files",{}) if prior.get("version") == version else {}
    current = {}
    for p in paths:
        name = p.relative_to(ROOT).as_posix()
        raw = p.read_bytes()
        digest = hashlib.sha256(raw).hexdigest()
        row = entries.get(name)
        if not row or row[0] != digest:
            source = raw.decode("utf-8-sig")
            counts, lines, used = source_rules(name,source,owners,types)
            row = [digest,dict(counts),lines,sorted(used)]
        current[name] = row
        permitted = baseline.get(name,{})
        for key, n in row[1].items():
            if n > permitted.get(key,0):
                errors.append(f"{name}:{row[2][key]} {key} ({n} > {permitted.get(key,0)})")
        for key, n in permitted.items():
            if n > row[1].get(key,0):
                errors.append(f"{name}: remove resolved legacy allowance: {key}")
        tables.update(row[3])
    for removed in sorted(p for p in baseline if p.startswith(module+"/") and p not in current):
        errors.append(f"{removed}: remove deleted file from legacy baseline")
    if use_cache and (current != entries or prior.get("version") != version):
        # Concurrent local compilers may compute the same cache; each publishes a complete file.
        import os
        cache.parent.mkdir(parents=True,exist_ok=True)
        temporary = cache.with_suffix(f".{os.getpid()}.tmp")
        temporary.write_text(json.dumps({"version":version,"files":current},separators=(",",":")),encoding="utf-8")
        os.replace(temporary,cache)
    if module=="control":
        for table in sorted(owners.keys()-tables):
            errors.append(f"{table}: no runtime SQL consumer")
    return errors


def verify_baseline(ref, owners, baseline, use_cache):
    head = subprocess.run(["git","rev-parse","--verify",ref+"^{commit}"],cwd=ROOT,capture_output=True,text=True)
    if head.returncode:
        return [f"Cannot resolve legacy baseline revision {ref}"]
    commit = head.stdout.strip()
    # A restored GoogleAdc source must invalidate the cache even when the manifest is unchanged.
    vertex = "protocol/src/main/kotlin/org/zooway/protocol/provider/vertex/"
    old, new = vertex + "GoogleAdc.kt", vertex + "VertexAuth.kt"
    moved = old not in baseline and new in baseline and not (ROOT/old).exists() and (ROOT/new).is_file()
    manifest = json.dumps([baseline, moved], sort_keys=True, separators=(",", ":")).encode()
    fingerprint = hashlib.sha256((commit + cache_version(owners, set())).encode() + manifest).hexdigest()
    cache = ROOT/"target"/"architecture-baseline.sha256"
    if use_cache and cache.is_file() and cache.read_text(encoding="ascii")==fingerprint:
        return []
    refs = subprocess.check_output(["git", "ls-tree", "--name-only", commit, "--", BASELINE, old, new],
                                   cwd=ROOT, text=True).splitlines()
    if BASELINE in refs:
        raw = subprocess.check_output(["git", "show", f"{commit}:{BASELINE}"], cwd=ROOT)
        before = json.loads(raw)
        # Only the exact pre-Zooway manifest may carry its four existing lifecycle waits
        # across the package move. Never translate a later change or a new allowance.
        if hashlib.sha256(raw).hexdigest() == "09bb1c946af1f4dcf4a095b47250644435c7dfd1ff57656ba31828df421bf160":
            moved_entries = {}
            for path, entries in before.items():
                source, qualified = path.split("/kotlin/", 1)
                _, _, relative = qualified.split("/", 2)
                moved_entries[f"{source}/kotlin/org/zooway/{relative}"] = entries
            before = moved_entries
    else:
        before = legacy_at(commit,owners)
    # Only the existing ADC preflight can follow this rename. Retired Jackson allowances stay retired.
    preflight = "validate|reactive-blocking|block"
    if moved and old in refs and new not in refs and new not in before and before.get(old, {}).get(preflight) == 1:
        before[new] = {preflight: 1}
    errors = list(baseline_growth(before,baseline))
    if not errors and use_cache:
        import os
        cache.parent.mkdir(parents=True,exist_ok=True)
        temporary = cache.with_suffix(f".{os.getpid()}.tmp")
        temporary.write_text(fingerprint,encoding="ascii")
        os.replace(temporary,cache)
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--module",choices=(*MODULES,"zooway-parent"))
    parser.add_argument("--base",help="trusted Git revision for CI baseline growth check")
    parser.add_argument("--no-cache",action="store_true")
    args = parser.parse_args()
    owners = read_json(TOOLS/"control_table_owners.json")
    baseline = read_json(ROOT/BASELINE)
    # Every module entry point counts all production sources, including untracked files.
    module_paths = {module: files(module) for module in MODULES}
    widths = directory_widths(p.relative_to(ROOT).as_posix() for paths in module_paths.values() for p in paths)
    errors = list(directory_width_errors(widths))
    if args.base or (ROOT/".git").exists():
        errors.extend(verify_baseline(args.base or "HEAD", owners, baseline, not args.no_cache))
    if args.module in (None,"zooway-parent","control"):
        try:
            ref = args.base or ("HEAD" if (ROOT / ".git").exists() else None)
            errors.extend(schema_errors(migration_sql(ROOT, ref), owners))
        except (OSError, ValueError, subprocess.CalledProcessError) as failure:
            errors.append(f"PostgreSQL migrations: {failure}")
    modules = MODULES if args.module is None else ((args.module,) if args.module in MODULES else ())
    for module in modules:
        paths = module_paths[module]
        types = {p.stem for p in paths if "main" in p.parts} if module == "control" else set()
        errors.extend(source_checks(ROOT, (module,)))
        errors.extend(scan(module, paths, owners, types, baseline, cache_version(owners, types), not args.no_cache))
    if errors:
        print("\n".join(errors),file=sys.stderr)
        return 1
    print("Architecture checks passed",args.module or "all modules")
    return 0


def legacy_at(ref, owners):
    """Use immutable source bytes (limited to the four JVM modules) for baseline bootstrap/review."""
    import io
    import tarfile
    proc = subprocess.run(["git","archive",ref,"--",*(m+"/src" for m in MODULES)],
                          cwd=ROOT,capture_output=True,check=True)
    with tarfile.open(fileobj=io.BytesIO(proc.stdout)) as archive:
        paths = [m for m in archive if m.isfile() and m.name.endswith((".kt",".java"))]
        types = {Path(m.name).stem for m in paths if m.name.startswith("control/src/main/")}
        inventory = {}
        for m in paths:
            counts,_,_ = source_rules(m.name,archive.extractfile(m).read().decode("utf-8-sig"),owners,types)
            if counts:
                inventory[m.name] = dict(sorted(counts.items()))
    return inventory


if __name__ == "__main__":
    sys.exit(main())
