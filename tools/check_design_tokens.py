#!/usr/bin/env python3
"""Check front-end design tokens using the admin app's installed AST parsers."""

import argparse
from collections import Counter
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parent.parent
SOURCE_ROOTS = tuple(ROOT / name / "src" for name in ("common-fe", "control-fe", "portal-fe"))
EXTENSIONS = {".vue", ".css", ".pcss", ".postcss", ".js", ".mjs", ".cjs", ".ts", ".jsx", ".tsx", ".svg"}
RATCHET_PATH = ROOT / "tools/design_tokens_ratchet.json"
SCANNER = ROOT / "tools/design_tokens.mjs"
CATEGORIES = (
    "raw_color", "non_scale_px", "non_scale_radius", "non_scale_typography",
    "raw_shadow", "non_standard_z_index", "non_standard_breakpoint",
    "inline_layout_style", "non_standard_dialog_width",
)


def read_sources(path: str | None = None) -> dict[str, str]:
    if path:
        source = (ROOT / path).resolve()
        if not any(source.is_relative_to(folder) for folder in SOURCE_ROOTS):
            raise ValueError("Expected a file inside a front-end src directory")
        if not source.is_file():
            raise FileNotFoundError(f"Missing front-end source: {path}")
        if source.suffix.lower() not in EXTENSIONS:
            raise ValueError(f"Unsupported file: {path}")
        # Resolve shared <style src> blocks as part of the same AST scan.
        relative = source.relative_to(ROOT).as_posix()
        if source.suffix.lower() != ".vue":
            return {relative: source.read_text(encoding="utf-8")}
        return {name: text for name, text in read_sources().items() if name == relative or name.endswith(".css")}

    files = {}
    for folder in SOURCE_ROOTS:
        if not folder.is_dir():
            raise FileNotFoundError(f"Missing front-end sources: {folder}")
        start = len(files)
        for source in sorted(folder.rglob("*")):
            if source.suffix.lower() in {".scss", ".sass", ".less", ".styl", ".stylus"}:
                raise ValueError(f"Unsupported stylesheet dialect: {source}")
            if source.suffix.lower() in EXTENSIONS and source.is_file():
                files[source.relative_to(ROOT).as_posix()] = source.read_text(encoding="utf-8")
        if len(files) == start:
            raise ValueError(f"No front-end sources: {folder}")
    return files


def report(sources: dict[str, str]) -> dict:
    """Isolation for fixtures. Node imports only the dependencies locked by control-fe."""
    result = subprocess.run(
        ["node", str(SCANNER)], input=json.dumps(sources, ensure_ascii=False),
        encoding="utf-8", capture_output=True, cwd=ROOT, check=False,
    )
    if result.returncode:
        hint = " (run npm ci in control-fe)" if "MODULE_NOT_FOUND" in result.stderr else ""
        raise RuntimeError(f"Design token AST scan failed{hint}:\n{result.stderr.strip()}")
    hits = json.loads(result.stdout)
    hits.sort(key=lambda hit: (hit["path"], hit["line"]))
    return summarize(hits, len(sources))


def summarize(hits: list[dict], file_count: int) -> dict:
    counts = Counter(hit["category"] for hit in hits)
    if counts.keys() - set(CATEGORIES):
        raise ValueError("Unknown design token rule")
    summary = {category: counts[category] for category in CATEGORIES}
    summary.update(files=len({hit["path"] for hit in hits}), total=len(hits))
    return {"summary": summary, "filesScanned": file_count, "violations": hits}


def zero_ratchet() -> dict:
    """A zero budget needs no per-file allowances, fingerprints or init command."""
    return {
        "schemaVersion": 2,
        "policy": "No exemptions or new debt. All three front-end source trees are checked.",
        "summary": dict.fromkeys((*CATEGORIES, "files", "total"), 0),
        "files": {},
    }


def check_ratchet(path: Path, prune: bool, violations: int) -> None:
    expected = json.dumps(zero_ratchet(), indent=2) + "\n"
    current = path.read_text(encoding="utf-8")
    if prune and not violations:
        path.write_text(expected, encoding="utf-8", newline="\n")
    elif current != expected:
        raise ValueError("Nonzero or modified design token budget. Fix all violations and run --prune-ratchet.")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--strict", action="store_true", help="Require a full scan with zero debt (default).")
    mode.add_argument("--prune-ratchet", action="store_true", help="Lock the budget at zero after a clean full scan.")
    mode.add_argument("--path", help="Inspect one front-end file without pruning.")
    parser.add_argument("--json", action="store_true", help="Print machine-readable findings including lines.")
    args = parser.parse_args(argv)
    try:
        data = report(read_sources(args.path))
        hits = data["violations"]
        if args.path:
            source = (ROOT / args.path).resolve().relative_to(ROOT).as_posix()
            hits = [hit for hit in hits if hit["path"] == source]
            data = summarize(hits, 1)
        if args.json:
            print(json.dumps(data, indent=2))
        else:
            for hit in hits:
                print("{path}:{line} {category} ({scope}) {property}: {value} [{detail}]".format(**hit))
            print(f"Design token scan ({data['filesScanned']} files): {data['summary']}")
        if not args.path:
            check_ratchet(RATCHET_PATH, args.prune_ratchet, len(hits))
        return int(bool(hits))
    except (OSError, RuntimeError, ValueError) as exc:
        print(exc, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
