#!/usr/bin/env python3
"""Check that production environment variables are documented in configuration.md / configuration.zh-CN.md.

Uses single-pass ASCII scanning (no regular expressions) and works in both the private
source repository (public-docs/) and the exported public repository (docs/).
Defaults to warning-only mode (exit 0) so it never blocks commits or CI unless --strict is passed.
"""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

ENV_PREFIXES = (
    "ZOOWAY_",
    "CONTROL_",
    "GATEWAY_",
    "PROTOCOL_",
    "COLLECTOR_",
    "DEEPSEEK_",
    "MOONSHOT_",
    "DASHSCOPE_",
    "ARK_",
    "OPENROUTER_",
    "BEDROCK_",
    "VERTEX_",
    "AWS_",
    "GOOGLE_",
    "BAILIAN_",
    "KIMI_",
)

# Non-prefixed standard runtime/Spring/OS env vars explicitly read by Compose or backend config.
EXACT_STANDARD_VARS = frozenset({
    "TZ",
    "JAVA_TOOL_OPTIONS",
    "LS_JAVA_OPTS",
    "SERVER_ADDRESS",
    "SERVER_PORT",
    "SERVER_HTTP2_ENABLED",
    "SERVER_TOMCAT_THREADS_MAX",
    "SPRING_REACTOR_CONTEXT_PROPAGATION",
})

# Dynamic env-var prefixes validated in code (documented with trailing '*' in configuration*.md).
DYNAMIC_PREFIX_VARS = (
    "ZOOWAY_IDP_SECRET_",
    "ZOOWAY_IDP_SECRET_SCIM_",
)

# Variables intentionally kept out of the public production env-var reference, with reasons.
IGNORED_INTERNAL_VARS: dict[str, str] = {
    "CONTROL_PAYMENTS_CREEM_ALLOW_TEST_SETTLEMENT": "Automated test hook only; must never be enabled in production.",
    "CONTROL_PRICING_SYNC_TEST_LOOPBACK": "Automated test hook allowing loopback price-sync targets.",
    "CONTROL_WALLET_ALERT_TEST_ORIGINS": "Automated test hook for webhook origin overrides.",
    "GATEWAY_CONTROL_EMBEDDED_ADDRESS": "Internal loopback bind for in-JVM embedded Control.",
    "GATEWAY_CONTROL_EMBEDDED_PORT": "Internal ephemeral port for in-JVM embedded Control.",
    "GATEWAY_SSE_GROUP_DIAGNOSTICS": "Internal verbose SSE diagnostic toggle.",
}

# Identifiers in Kotlin/Java strings that share an env-var prefix but are error codes, not env vars.
NON_ENV_ERROR_CODES = frozenset({
    "CONTROL_UNAVAILABLE",
    "GATEWAY_NOT_VERIFIED",
})


def is_env_char(ch: str) -> bool:
    code = ord(ch)
    return (65 <= code <= 90) or (48 <= code <= 57) or code == 95


def is_env_var_name(token: str, include_standard: bool = False) -> bool:
    if include_standard and token in EXACT_STANDARD_VARS:
        return True
    if len(token) < 5 or "_" not in token:
        return False
    if token.startswith("CONTROL_TEST_") or token in NON_ENV_ERROR_CODES:
        return False
    return token.startswith(ENV_PREFIXES)


def normalize_dynamic_token(token: str) -> str:
    if token in DYNAMIC_PREFIX_VARS:
        return token + "*"
    return token


def scan_uppercase_tokens(text: str, include_standard: bool = False) -> set[str]:
    """Single-pass scan extracting uppercase ASCII identifier tokens."""
    found: set[str] = set()
    n = len(text)
    i = 0
    while i < n:
        if is_env_char(text[i]):
            start = i
            while i < n and is_env_char(text[i]):
                i += 1
            token = text[start:i]
            if is_env_var_name(token, include_standard=include_standard):
                found.add(normalize_dynamic_token(token))
        else:
            i += 1
    return found


def scan_source_env_refs(text: str) -> set[str]:
    """Extract env var names referenced in double-quoted literals or ${...} placeholders."""
    found: set[str] = set()
    n = len(text)

    # Scan double-quoted string literals for exact env var names or known dynamic prefixes.
    pos = 0
    while pos < n:
        q = text.find('"', pos)
        if q < 0:
            break
        end = text.find('"', q + 1)
        if end < 0:
            break
        token = text[q + 1 : end]
        if token and all(is_env_char(ch) for ch in token) and is_env_var_name(token):
            found.add(normalize_dynamic_token(token))
        pos = end + 1

    # Scan Spring ${VAR:...} placeholders embedded inside annotations or string templates.
    pos = 0
    while pos < n:
        idx = text.find("${", pos)
        if idx < 0:
            break
        start = idx + 2
        i = start
        while i < n and is_env_char(text[i]):
            i += 1
        if i > start and i < n and text[i] in (":", "}"):
            token = text[start:i]
            if is_env_var_name(token, include_standard=True):
                found.add(normalize_dynamic_token(token))
        pos = start

    return found


def scan_backtick_tokens(markdown_text: str) -> set[str]:
    """Extract verbatim backticked env var names (including trailing * families) from Markdown."""
    found: set[str] = set()
    n = len(markdown_text)
    i = 0
    while i < n:
        tick = markdown_text.find("`", i)
        if tick < 0:
            break
        end = markdown_text.find("`", tick + 1)
        if end < 0:
            break
        span = markdown_text[tick + 1 : end]
        base = span[:-1] if span.endswith("_*") else span
        if base and all(is_env_char(ch) for ch in base) and is_env_var_name(base, include_standard=True):
            found.add(span)
        i = end + 1
    return found


def scan_http_pool_vars(path: Path) -> set[str]:
    """Discover dynamically constructed ZOOWAY_HTTP_<ROLE>_* vars from HttpClientPools.kt."""
    text = path.read_text(encoding="utf-8", errors="ignore")
    found: set[str] = set()
    marker = 'pool(environment, "'
    pos = 0
    while True:
        idx = text.find(marker, pos)
        if idx < 0:
            break
        start = idx + len(marker)
        end = text.find('"', start)
        if end < 0:
            break
        role = text[start:end].upper()
        for suffix in ("MAX_CONNECTIONS", "MAX_PENDING", "ACQUIRE_TIMEOUT", "MAX_IDLE"):
            found.add(f"ZOOWAY_HTTP_{role}_{suffix}")
        pos = end + 1
    return found


def collect_code_env_vars(repo: Path) -> dict[str, list[str]]:
    """Map each discovered env var name to the relative repo paths referencing it."""
    refs: dict[str, set[str]] = {}

    def record(names: set[str], path: Path) -> None:
        rel = path.relative_to(repo).as_posix()
        for name in names:
            refs.setdefault(name, set()).add(rel)

    declarative_files = [
        *sorted(repo.glob("deploy/standalone/*.yaml")),
        *sorted(repo.glob("deploy/cluster/*.yaml")),
        *sorted(repo.glob("deploy/monitoring/*.yaml")),
        *sorted(repo.glob("deploy/collector/*.yaml")),
        *sorted(repo.glob("deploy/collector/*.yml")),
        *sorted(repo.glob("deploy/kafka-deployment/*.yaml")),
        *sorted(repo.glob("deploy/nfs-deployment/*.yaml")),
        repo / "deploy/collector/start-logstash.sh",
        repo / "deploy/standalone/start.sh",
        repo / "deploy/standalone/start-service.sh",
        repo / "install.sh",
    ]
    for module in ("common", "control", "gateway", "protocol"):
        res_root = repo / module / "src/main/resources"
        if res_root.is_dir():
            for path in sorted(res_root.rglob("*")):
                if path.is_file() and path.suffix in (".properties", ".xml"):
                    declarative_files.append(path)

    for path in declarative_files:
        if path.is_file():
            text = path.read_text(encoding="utf-8", errors="ignore")
            record(scan_uppercase_tokens(text, include_standard=True), path)

    http_pools = repo / "common/src/main/kotlin/org/zooway/common/config/HttpClientPools.kt"
    if http_pools.is_file():
        record(scan_http_pool_vars(http_pools), http_pools)

    for module in ("common", "control", "gateway", "protocol"):
        src_root = repo / module / "src/main"
        if not src_root.is_dir():
            continue
        for path in sorted(src_root.rglob("*")):
            if path.is_file() and path.suffix in (".kt", ".java"):
                text = path.read_text(encoding="utf-8", errors="ignore")
                record(scan_source_env_refs(text), path)

    return {k: sorted(v) for k, v in sorted(refs.items())}


def resolve_doc_pair(repo: Path) -> tuple[Path, Path]:
    for folder in ("public-docs", "docs"):
        en = repo / folder / "configuration.md"
        zh = repo / folder / "configuration.zh-CN.md"
        if en.is_file() and zh.is_file():
            return en, zh
    raise FileNotFoundError("Could not find configuration.md and configuration.zh-CN.md in public-docs/ or docs/")


def emit_warning(message: str, file_path: str | None = None) -> None:
    if os.environ.get("GITHUB_ACTIONS") == "true":
        prefix = f"::warning file={file_path}::" if file_path else "::warning::"
        print(f"{prefix}{message}")
    else:
        print(f"WARNING: {message}")


def check_repo(repo: Path, strict: bool) -> int:
    try:
        en_doc, zh_doc = resolve_doc_pair(repo)
    except FileNotFoundError as exc:
        emit_warning(str(exc))
        return 1 if strict else 0

    code_refs = collect_code_env_vars(repo)
    en_vars = scan_backtick_tokens(en_doc.read_text(encoding="utf-8"))
    zh_vars = scan_backtick_tokens(zh_doc.read_text(encoding="utf-8"))

    expected = {name for name in code_refs if name not in IGNORED_INTERNAL_VARS}
    missing_en = sorted(expected - en_vars)
    missing_zh = sorted(expected - zh_vars)
    only_en = sorted(en_vars - zh_vars)
    only_zh = sorted(zh_vars - en_vars)

    issues = 0
    en_rel = en_doc.relative_to(repo).as_posix()
    zh_rel = zh_doc.relative_to(repo).as_posix()

    for name in missing_en:
        sources = ", ".join(code_refs[name][:3])
        emit_warning(f"Env var {name} (used in {sources}) is missing from {en_rel}", en_rel)
        issues += 1
    for name in missing_zh:
        sources = ", ".join(code_refs[name][:3])
        emit_warning(f"Env var {name} (used in {sources}) is missing from {zh_rel}", zh_rel)
        issues += 1
    for name in only_en:
        emit_warning(f"Env var {name} is documented in {en_rel} but missing from {zh_rel}", zh_rel)
        issues += 1
    for name in only_zh:
        emit_warning(f"Env var {name} is documented in {zh_rel} but missing from {en_rel}", en_rel)
        issues += 1

    if issues == 0:
        print(
            f"Env docs check OK: {len(expected)} scanned env vars verified across {en_rel} and {zh_rel} "
            f"({len(IGNORED_INTERNAL_VARS)} internal vars explicitly excluded)."
        )
        return 0

    mode = "strict" if strict else "warn-only"
    print(f"Env docs check finished with {issues} warning(s) ({mode} mode).")
    return 1 if strict else 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify production env vars against configuration docs.")
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parent.parent, help="Repository root")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--warn-only", action="store_true", help="Report warnings without failing (default)")
    group.add_argument("--strict", action="store_true", help="Exit 1 when undocumented env vars are found")
    args = parser.parse_args(argv)
    return check_repo(args.repo.resolve(), strict=args.strict)


if __name__ == "__main__":
    sys.exit(main())
