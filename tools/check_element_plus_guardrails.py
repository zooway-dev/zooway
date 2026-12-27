#!/usr/bin/env python3
"""Element Plus component guardrails for control-fe, portal-fe and common-fe.

Zero-tolerance checks (Tier 1 & Tier 2) across all three source directories:
  - No raw <select>, <details>, <summary>, or <textarea>
  - No raw <input> for text/password/search/url/email/number/tel/date/datetime-local/time/checkbox (or untyped <input>)
  - No hand-rolled .alert, .badge, .tab-bar, .segmented classes
  - No data-tip= hover tooltips (use <ElTooltip>)
  - Both apps use the shared ElPagination component in common-fe
  - No CSS rules zeroing out horizontal padding on .el-collapse-item__header

The portal and shared layer also forbid all raw buttons and inputs.
Tier 3 has zero exceptions. Native dialogs, tables and .btn buttons must use
ElDialog, ElTable and ElButton. The checked-in zero baseline cannot grant exemptions.
"""

from __future__ import annotations

import argparse
import json
import sys
from html.parser import HTMLParser
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE_ROOTS = tuple(ROOT / name / "src" for name in ("control-fe", "portal-fe", "common-fe"))
RATCHET_PATH = ROOT / "tools" / "element_plus_tier3_ratchet.json"

BANNED_TAGS = {"select", "details", "summary", "textarea"}
ALLOWED_NATIVE_INPUT_TYPES = {"file", "hidden", "color", "radio"}
BANNED_CLASSES = {"alert", "badge", "tab-bar", "segmented"}
TIER3 = {"dialog": "ElDialog", "table": "ElTable", "button": "ElButton"}
JS_QUOTES = ("'", '"', "`")
EMPTY_RATCHET = {
    "schemaVersion": 1,
    "policy": "No native Tier-3 exceptions in control-fe/src, portal-fe/src or common-fe/src. Use ElDialog, ElTable and ElButton.",
    "summary": {"dialog": 0, "table": 0, "button": 0, "files": 0},
    "files": {},
}


def split_sfc_blocks(source: str) -> tuple[tuple[str, int] | None, list[tuple[str, int]]]:
    """Extract top-level <template> and <style> blocks with 1-based start lines via string scanning."""
    template_block = None
    style_blocks: list[tuple[str, int]] = []
    pos = 0
    length = len(source)

    while pos < length:
        lt = source.find("<", pos)
        if lt < 0:
            break
        if source.startswith("<!--", lt):
            end_comment = source.find("-->", lt + 4)
            pos = length if end_comment < 0 else end_comment + 3
            continue

        if source.startswith("<template", lt) and (lt + 9 == length or source[lt + 9] in " \t\r\n>"):
            gt = source.find(">", lt + 9)
            if gt < 0:
                break
            depth = 1
            scan = gt + 1
            while scan < length and depth > 0:
                nxt = source.find("<", scan)
                if nxt < 0:
                    break
                if source.startswith("<!--", nxt):
                    ec = source.find("-->", nxt + 4)
                    scan = length if ec < 0 else ec + 3
                    continue
                if source.startswith("<template", nxt) and (nxt + 9 == length or source[nxt + 9] in " \t\r\n>"):
                    depth += 1
                    scan = nxt + 9
                elif source.startswith("</template>", nxt):
                    depth -= 1
                    if depth == 0:
                        start_line = source.count("\n", 0, gt + 1) + 1
                        template_block = (source[gt + 1:nxt], start_line)
                        pos = nxt + 11
                        break
                    scan = nxt + 11
                else:
                    scan = nxt + 1
            else:
                pos = gt + 1
            continue

        if source.startswith("<style", lt) and (lt + 6 == length or source[lt + 6] in " \t\r\n>"):
            gt = source.find(">", lt + 6)
            if gt < 0:
                break
            close = source.find("</style>", gt + 1)
            if close < 0:
                break
            start_line = source.count("\n", 0, gt + 1) + 1
            style_blocks.append((source[gt + 1:close], start_line))
            pos = close + 8
            continue

        pos = lt + 1

    return template_block, style_blocks


def class_tokens(raw: str | None) -> set[str]:
    if not raw:
        return set()
    return set(raw.split())


def dynamic_class_mentions_banned(raw: str | None) -> list[str]:
    if not raw:
        return []
    found: list[str] = []
    for token in sorted(BANNED_CLASSES):
        for quote in ("'", '"'):
            if f"{quote}{token}{quote}" in raw or f"{quote}{token} " in raw or f" {token}{quote}" in raw or f" {token} " in raw:
                found.append(token)
                break
    return found


def bound_class(raw: str, token: str) -> bool:
    # Class-list strings and shorthand Vue object keys such as { btn: enabled }.
    for quote in JS_QUOTES:
        if any(token in part.split() for part in raw.split(quote)[1::2]):
            return True
    compact = "".join(raw.split())
    return any(prefix + token + ":" in compact for prefix in ("{", ","))


class TemplateInspector(HTMLParser):
    def __init__(self, base_line: int, rel_path: str) -> None:
        super().__init__(convert_charrefs=False)
        self.base_line = base_line
        self.rel_path = rel_path
        self.all_controls = rel_path.startswith(("portal-fe/", "common-fe/"))
        self.errors: list[str] = []

    def _abs_line(self) -> int:
        return self.base_line + self.getpos()[0] - 1

    def _check_attrs(self, tag: str, attrs: list[tuple[str, str | None]], abs_line: int) -> dict[str, str | None]:
        attr_map: dict[str, str | None] = {}
        for k, v in attrs:
            attr_map[k] = v
            if k in ("data-tip", ":data-tip", "v-bind:data-tip"):
                self.errors.append(
                    f"{self.rel_path}:{abs_line}: raw `{k}` tooltip is forbidden; use <ElTooltip> from ui.js"
                )
        static_classes = class_tokens(attr_map.get("class"))
        for bad in sorted(static_classes & BANNED_CLASSES):
            replacement = {
                "alert": "<ElAlert>",
                "badge": "<ElTag>",
                "tab-bar": "<ElSegmented>",
                "segmented": "<ElSegmented>",
            }[bad]
            self.errors.append(
                f"{self.rel_path}:{abs_line}: hand-rolled `.{bad}` class is forbidden; use {replacement}"
            )
        for dyn_key in (":class", "v-bind:class"):
            for bad in dynamic_class_mentions_banned(attr_map.get(dyn_key)):
                replacement = {
                    "alert": "<ElAlert>",
                    "badge": "<ElTag>",
                    "tab-bar": "<ElSegmented>",
                    "segmented": "<ElSegmented>",
                }[bad]
                self.errors.append(
                    f"{self.rel_path}:{abs_line}: dynamic `{dyn_key}` references banned `.{bad}`; use {replacement}"
                )
        return attr_map

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        lower = tag.lower()
        abs_line = self._abs_line()
        attr_map = self._check_attrs(lower, attrs, abs_line)

        if lower in BANNED_TAGS:
            replacement = {
                "select": "<ElSelect>",
                "details": "<ElDisclosure> / <ElCollapse>",
                "summary": "<ElDisclosure> / <ElCollapseItem>",
                "textarea": '<ElInput type="textarea">',
            }[lower]
            self.errors.append(
                f"{self.rel_path}:{abs_line}: raw `<{lower}>` is forbidden; use {replacement}"
            )
        elif lower == "input":
            input_type = (attr_map.get("type") or "text").strip().lower()
            if self.all_controls or input_type not in ALLOWED_NATIVE_INPUT_TYPES:
                replacement = "<ElCheckbox>" if input_type == "checkbox" else "<ElDatePicker>" if input_type in ("date", "datetime-local", "time") else "<ElInput>"
                self.errors.append(
                    f"{self.rel_path}:{abs_line}: raw `<input type=\"{input_type}\">` is forbidden; use {replacement}"
                )

        # A conditional <component :is="..."> can also emit a native element.
        tags = {lower}
        if lower == "component":
            tags.add((attr_map.get("is") or "").lower())
            expression = attr_map.get(":is") or attr_map.get("v-bind:is") or ""
            for quote in JS_QUOTES:
                tags.update(part.lower() for part in expression.split(quote)[1::2])
        if lower == "component":
            for candidate in sorted(tags & (BANNED_TAGS | {"input"})):
                self.errors.append(f"{self.rel_path}:{abs_line}: native `<{candidate}>` via component is forbidden")
        for native, target in TIER3.items():
            if native not in tags:
                continue
            if native == "button" and not self.all_controls and "btn" not in class_tokens(attr_map.get("class")):
                if not bound_class(attr_map.get(":class") or attr_map.get("v-bind:class") or "", "btn"):
                    continue
            self.errors.append(f"{self.rel_path}:{abs_line}: native Tier-3 `<{native}>` is forbidden; use <{target}>")


def check_collapse_css(style_text: str, base_line: int, rel_path: str) -> list[str]:
    """Ensure no component CSS zeroes horizontal padding on Element Plus collapse headers."""
    errors: list[str] = []
    pos = 0
    while True:
        hit = style_text.find(".el-collapse-item__header", pos)
        if hit < 0:
            break
        open_brace = style_text.find("{", hit)
        close_brace = style_text.find("}", open_brace + 1) if open_brace >= 0 else -1
        if open_brace < 0 or close_brace < 0:
            break
        body = style_text[open_brace + 1:close_brace]
        line = base_line + style_text.count("\n", 0, hit)
        for decl in body.split(";"):
            parts = decl.split(":", 1)
            if len(parts) != 2:
                continue
            prop = parts[0].strip().lower()
            val = parts[1].strip().lower()
            tokens = val.replace("!important", "").split()
            zero_x = False
            if prop in ("padding-left", "padding-right", "padding-inline", "padding-inline-start", "padding-inline-end"):
                zero_x = any(t in ("0", "0px") for t in tokens)
            elif prop == "padding":
                if len(tokens) == 1 and tokens[0] in ("0", "0px"):
                    zero_x = True
                elif len(tokens) in (2, 3) and tokens[1] in ("0", "0px"):
                    zero_x = True
                elif len(tokens) == 4 and (tokens[1] in ("0", "0px") or tokens[3] in ("0", "0px")):
                    zero_x = True
            if zero_x:
                errors.append(
                    f"{rel_path}:{line}: `{prop}: {val}` zeroes horizontal padding on `.el-collapse-item__header`; keep Element Plus default padding"
                )
        pos = close_brace + 1
    return errors


def check_search_input_css(style_text: str, base_line: int, rel_path: str) -> list[str]:
    """Ensure `.search-input` never adds outer left padding/margin to Element Plus `.el-input` wrappers."""
    errors: list[str] = []
    pos = 0
    while True:
        hit = style_text.find(".search-input", pos)
        if hit < 0:
            break
        open_brace = style_text.find("{", hit)
        close_brace = style_text.find("}", open_brace + 1) if open_brace >= 0 else -1
        if open_brace < 0 or close_brace < 0:
            break
        stmt_start = max(style_text.rfind("}", 0, hit), style_text.rfind(";", 0, hit)) + 1
        selector = style_text[stmt_start:open_brace].strip()
        # Native input selectors do not apply to an ElInput wrapper.
        parts_sel = [part.strip() for part in selector.split(",")]
        targets_wrapper = any(
            ".search-input" in part
            and not any(token.startswith("input.search-input") for token in part.split())
            for part in parts_sel
        )
        if targets_wrapper:
            body = style_text[open_brace + 1:close_brace]
            line = base_line + style_text.count("\n", 0, hit)
            for decl in body.split(";"):
                parts = decl.split(":", 1)
                if len(parts) != 2:
                    continue
                prop = parts[0].strip().lower()
                val = parts[1].strip().lower()
                tokens = val.replace("!important", "").split()
                if prop in ("padding-left", "padding-inline-start", "margin-left", "margin-inline-start"):
                    if tokens and not all(t in ("0", "0px") for t in tokens):
                        errors.append(
                            f"{rel_path}:{line}: `{prop}: {val}` on `{selector}` indents ElInput `.search-input` wrappers away from list left edge; use ElInput `#prefix`"
                        )
        pos = close_brace + 1
    return errors


def scan_sources(src: Path) -> list[str]:
    errors: list[str] = []
    if not src.is_dir():
        return [f"Source directory missing: {src}"]

    for path in sorted(src.rglob("*.vue")):
        rel = path.relative_to(ROOT).as_posix()
        source = path.read_text(encoding="utf-8")

        if path.name == "PaginationBar.vue" and (src.parent.name != "common-fe" or "<ElPagination" not in source):
            errors.append(f"{rel}: use the shared Element Plus PaginationBar")

        tpl, styles = split_sfc_blocks(source)
        if tpl is not None:
            tpl_text, base_line = tpl
            inspector = TemplateInspector(base_line, rel)
            inspector.feed(tpl_text)
            inspector.close()
            errors.extend(inspector.errors)

        for style_text, base_line in styles:
            errors.extend(check_collapse_css(style_text, base_line, rel))
            errors.extend(check_search_input_css(style_text, base_line, rel))

    for css_path in sorted(src.rglob("*.css")):
        rel = css_path.relative_to(ROOT).as_posix()
        text = css_path.read_text(encoding="utf-8")
        errors.extend(check_collapse_css(text, 1, rel))
        errors.extend(check_search_input_css(text, 1, rel))

    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prune-ratchet", "--init-ratchet", action="store_true",
                        help="Write the empty baseline only after all three tiers pass.")
    args = parser.parse_args()
    errors = [error for src in SOURCE_ROOTS for error in scan_sources(src)]
    if not args.prune_ratchet:
        if not RATCHET_PATH.is_file() or json.loads(RATCHET_PATH.read_text(encoding="utf-8")) != EMPTY_RATCHET:
            errors.append("The Tier-3 baseline must contain zero exceptions. Run --prune-ratchet after migration.")

    if errors:
        print(f"Element Plus guardrail failed with {len(errors)} violation(s):", file=sys.stderr)
        for err in errors[:120]:
            print("  -", err, file=sys.stderr)
        if len(errors) > 120:
            print(f"  ... and {len(errors) - 120} more", file=sys.stderr)
        return 1

    if args.prune_ratchet:
        RATCHET_PATH.write_text(json.dumps(EMPTY_RATCHET, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print("Element Plus guardrails passed for control-fe, portal-fe and common-fe (0 Tier 1/2 violations; Tier 3: 0 dialogs, 0 tables, 0 buttons, 0 exceptions)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
