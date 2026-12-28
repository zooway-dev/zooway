"""Public snapshot imports and budget tests need only the Python standard library."""

from collections import Counter
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

from tools import check_design_tokens as guard


class DesignTokenRatchetTest(unittest.TestCase):
    def test_zero_budget_rejects_stale_deleted_renamed_and_raised_entries(self):
        with tempfile.TemporaryDirectory() as tmp:
            budget = Path(tmp) / "budget.json"
            raised = guard.zero_ratchet()
            raised["files"]["control-fe/src/renamed.vue"] = {"raw_color": 1}
            raised["summary"].update(raw_color=1, total=1, files=1)
            original = json.dumps(raised, indent=2) + "\n"
            budget.write_text(original, encoding="utf-8")
            with self.assertRaises(ValueError):
                guard.check_ratchet(budget, prune=False, violations=0)
            with self.assertRaises(ValueError):
                guard.check_ratchet(budget, prune=True, violations=1)
            self.assertEqual(budget.read_text(encoding="utf-8"), original)
            guard.check_ratchet(budget, prune=True, violations=0)
            guard.check_ratchet(budget, prune=False, violations=0)
            data = json.loads(budget.read_text(encoding="utf-8"))
            self.assertEqual(data["files"], {})
            self.assertEqual(list(data["summary"].values()), [0] * 11)

    def test_full_check_never_passes_or_prunes_with_debt(self):
        result = guard.summarize([{"category": "raw_color", "path": "portal-fe/src/B.vue"}], 1)
        with tempfile.TemporaryDirectory() as tmp:
            budget = Path(tmp) / "ratchet.json"
            original = json.dumps(guard.zero_ratchet(), indent=2) + "\n"
            budget.write_text(original, encoding="utf-8")
            with patch.object(guard, "RATCHET_PATH", budget), patch.object(guard, "read_sources"), \
                    patch.object(guard, "report", return_value=result), redirect_stdout(StringIO()):
                self.assertEqual(guard.main(["--strict", "--json"]), 1)
                self.assertEqual(guard.main(["--prune-ratchet", "--json"]), 1)
                self.assertEqual(guard.main(["--json"]), 1)
            self.assertEqual(budget.read_text(encoding="utf-8"), original)

    def test_missing_ast_or_unsupported_paths_cannot_silently_pass(self):
        with patch.object(guard, "read_sources", return_value={}), \
                patch.object(guard.subprocess, "run", side_effect=FileNotFoundError("node")), \
                redirect_stderr(StringIO()):
            self.assertEqual(guard.main(["--strict"]), 1)
        with self.assertRaises(ValueError):
            guard.read_sources("tools/design_tokens.mjs")
        with self.assertRaises(FileNotFoundError):
            guard.read_sources("portal-fe/src/missing-fixture.vue")

    def test_only_full_scan_can_prune_and_no_initialisation_command(self):
        for args in (["--init-ratchet"], ["--path", "control-fe/src/App.vue", "--prune-ratchet"]):
            with redirect_stderr(StringIO()), self.assertRaises(SystemExit):
                guard.main(args)


@unittest.skipUnless(shutil.which("node") and (guard.ROOT / "control-fe/node_modules").is_dir(),
                     "Vue/PostCSS cases run after npm ci in control-fe. The strict CLI always requires the AST.")
class DesignTokenAstTest(unittest.TestCase):
    @staticmethod
    def scan(path, content):
        return guard.report({path: content})["violations"]

    @staticmethod
    def categories(hits):
        return Counter(hit["category"] for hit in hits)

    def test_large_utf8_stdin_reaches_the_last_declaration(self):
        # Exercise the same Python → Node pipe as the full scan, with 6 MiB of UTF-8 before the finding.
        path = "control-fe/src/large.css"
        css = "/*" + "蓝" * (2 * 1024 * 1024) + "*/\n.tail { --尾色: #abc; }"
        hits = self.scan(path, css)
        self.assertEqual([(h["path"], h["line"], h["category"], h["property"], h["value"]) for h in hits],
                         [(path, 2, "raw_color", "--尾色", "#abc")])

    def test_token_declarations_only_in_shared_root(self):
        css = (
            ":root { --accent:#3474ad; --space-2:4px; --shadow-card: 0 1px 2px rgba(0,0,0,.1); }\n"
            ".bad { color:#fff; --accent:#333; --space-2:4px; box-shadow:0 0 2px var(--text); }\n"
            ":root { --once:#abc; --space-3:7px; --shadow-hack:0 1px 4px var(--accent); }"
        )
        common = self.scan("common-fe/src/styles/base.css", css)
        self.assertEqual(self.categories(common), {"raw_color": 3, "non_scale_px": 2, "raw_shadow": 2})
        self.assertFalse(any(hit["line"] == 1 for hit in common))
        adapter = self.scan("common-fe/src/styles/element-theme.css", css.splitlines()[0])
        self.assertEqual(self.categories(adapter), {"raw_color": 2, "non_scale_px": 1, "raw_shadow": 1})

    def test_nested_rules_multiple_blocks_comments_and_original_line_numbers(self):
        vue = (
            "<script setup>\nconst ok = a < b && c > d\nconst html = '<template>ignored</template>'\n</script>\n"
            "<template>\n  <div v-if='x < 1' style='margin-top: 10px'>{{ a < b ? 'y' : 'n' }}</div>\n</template>\n"
            "<style scoped>\n/* #abc gap: 12px */\n@media (width < 600px) {\n"
            "@supports (display:grid) { .row :deep(.cell) { color:#abc !IMPORTANT; } }\n}\n"
            "@keyframes fade { to { box-shadow: 0 1px 3px var(--text); } }\n</style>\n"
            "<style>.last { & .inner { z-index: 777 } }</style>"
        )
        hits = self.scan("control-fe/src/View.vue", vue)
        self.assertEqual([(hit["line"], hit["category"]) for hit in hits], [
            (6, "inline_layout_style"), (6, "non_scale_px"), (11, "raw_color"),
            (13, "raw_shadow"), (15, "non_standard_z_index"),
        ])

    def test_multi_value_shorthand_logical_corners_calc_and_fallbacks(self):
        css = (
            ".x { padding: 10px 14px; row-gap: 6px; margin-top:-12px; margin-inline-end: var(--hack, 8px);"
            " padding-block:calc(var(--space-2) + 3px); --foo:7px; border-radius:4px 8px / 50% 0;"
            " border-start-end-radius:2px; font: 550 12.5px/1.4 var(--font-sans); font-weight:700; font-size:14px;"
            " box-shadow: 0 2px 6px rgba(0,0,0,.1); z-index: 100; }"
        )
        hits = self.scan("portal-fe/src/styles/spacing.css", css)
        self.assertEqual(self.categories(hits), {
            "non_scale_px": 7, "non_scale_radius": 3, "non_scale_typography": 3,
            "raw_shadow": 1, "raw_color": 1, "non_standard_z_index": 1,
        })

    def test_clean_tokens_content_urls_and_dynamic_positions(self):
        vue = (
            "<template><div :style=\"{ left: cursor.x + 'px', width: progress + '%', '--depth': row.depth }\"/>"
            "<i :style=\"{ color: invalid ? 'var(--danger)' : 'var(--text)' }\"/></template>"
            "<style>.ok { content:'#bad'; background:url('a.svg#abc'); fill:url(#fff); color:var(--text);"
            " font: var(--weight-regular) var(--font-size-14)/1.5 var(--font-sans);"
            " padding:0 var(--space-5); margin:-0px; margin-inline: auto calc(-1 * var(--space-1));"
            " padding-inline-start:calc(var(--depth) * var(--space-6));"
            " border-radius:50% 0 var(--radius-sm); z-index:var(--z-base); box-shadow:var(--ring-focus); }"
            " .ok :deep(.el-button) { min-height:var(--touch-control-height) }"
            "</style>"
        )
        self.assertEqual(self.scan("common-fe/src/Chart.vue", vue), [])

    def test_dynamic_bindings_static_parts_and_svg_paint(self):
        vue = (
            "<template><svg><path stroke='#123' :fill=\"active ? '#ff0' : 'none'\"/><stop stop-color='hsl(0 0% 60%)'/></svg>"
            "<div :style=\"{ color: on ? 'oklch(0.7 0.1 40)' : 'var(--text)', gap:'8px', paddingLeft: depth * 22 + 'px' }\"/>"
            "<div v-bind=\"{ style: { display: 'flex' } }\"/><div :style=\"'margin: 9px'\"/>"
            "<span :style=\"[{color: 'var(--text)'}, { fontWeight: e ? 650 : undefined }]\"/></template>"
        )
        hits = self.scan("control-fe/src/Chart.vue", vue)
        self.assertEqual(self.categories(hits), {
            "raw_color": 4, "inline_layout_style": 4, "non_scale_px": 3, "non_scale_typography": 1,
        })

    def test_forwarded_element_plus_styles_obey_the_same_budget(self):
        hits = self.scan("control-fe/src/Forwarded.vue", (
            '<template><ElTooltip popper-style="pointer-events: none" />'
            '<ElTable :header-cell-style="{ color: \'#f00\' }" />'
            '<ElInput v-bind="{ inputStyle: { marginRight: \'7px\' } }" /></template>'
            '<script setup>const options = { popperStyle: { top: y, padding: \'6px\' } }</script>'
        ))
        self.assertEqual(self.categories(hits), {
            "inline_layout_style": 4, "raw_color": 1, "non_scale_px": 2,
        })

    def test_runtime_graph_colour_fragments_and_computed_styles(self):
        vue = """
<template>
  <div :style="{color: 'rgb(' + r + ',0,0)', background:`#${hex}`}"></div>
  <i :style="`color: rgb(${r}, 0, 0); left:${x}px; padding-block:7px`"/>
  <circle :stroke="`url(#${gradient})`"/>
  <i :style="fixed"/><i :style="size"/><i :style="options"/>
</template>
<script setup>
const fixed = 'display:flex; padding:10px'
const size = computed(() => ({paddingLeft: amount + 'px', top: y + 'px'}))
const options = ref({display:'flex'})
const seriesColors = ['#' + 'ff' + '00aa', 'red', `#${r}`, `rgba(${r}, 0, 0, 1)`]
ctx.fillStyle = 'red'
gradient.addColorStop(0.5, 'green')
const item = { color: 'rgb(' + r + ',0,0)' }
</script>
"""
        hits = self.scan("control-fe/src/Plot.vue", vue)
        self.assertEqual(self.categories(hits), {"raw_color": 10, "inline_layout_style": 2, "non_scale_px": 3})
        self.assertFalse(any(hit["line"] == 5 for hit in hits))

    def test_registered_colours_css_property_and_primitive_height_bypass(self):
        css = (
            "@property --space-3 { syntax:'<length>'; initial-value:7px; inherits:true }"
            ".x { color:var(--once,var(--ok)); background:var(--local); animation:red 1s; --ring-focus:none; }"
            ".row :deep(.el-button.primary) { height:30px }"
            ".el-button { --el-button-size:var(--form-control-height);height:var(--el-button-size) }"
        )
        hits = self.scan("common-fe/src/Unknown.css", css)
        self.assertEqual(self.categories(hits), {"raw_color": 2, "non_scale_px": 2, "raw_shadow": 1})

    def test_custom_variables_cannot_hide_design_values(self):
        css = (
            ".a { --label:#abc; --once: 0 0 4px var(--text); --radius-magic:7px; --z-magic:3;"
            " --weight-magic:450; --gap:9px; color:var(--ink,rgb(0 0 0)); --el-checkbox-font-size:10px;"
            " --el-input-height:31px; --drawer-huge:90vw }"
        )
        hits = self.scan("common-fe/src/Bad.css", css)
        self.assertEqual(self.categories(hits), {
            "raw_color": 2, "raw_shadow": 1, "non_scale_radius": 1, "non_standard_z_index": 1,
            "non_scale_typography": 2, "non_scale_px": 2, "non_standard_dialog_width": 1,
        })

    def test_shared_css_and_js_breakpoint_directions(self):
        data = guard.report({
            "portal-fe/src/Media.css": (
                "@media (width < 600px) {} @media (600px <= width < 840px) {} @media (min-width: 1200px) {}"
                "@media (prefers-reduced-motion: reduce) {} @media (max-width:599px) {} @media (min-width:768px) {}"
                "@media (width <= 840px) {} @media (min-width:1280px) {}"
            ),
            "control-fe/src/Media.js": (
                "window.matchMedia?.('(min-width:901px)'); window.matchMedia('(width < 1280px)');"
                "window.matchMedia('(max-width:900px)'); if (innerWidth >= 1440) {} if (window.innerWidth < 768) {}"
            ),
            "portal-fe/src/Media.js": "matchMedia('(min-width:901px)'); matchMedia('(width < 840px)')",
        })
        self.assertEqual(self.categories(data["violations"]), {"non_standard_breakpoint": 7})
        self.assertEqual(data["filesScanned"], 3)

    def test_local_viewport_aliases_do_not_hide_breakpoints_or_leak_to_other_scopes(self):
        data = guard.report({"portal-fe/src/support.js": (
            "const width = document.documentElement.clientWidth; const old = 654;"
            "const columns = width < 448 ? 1 : width < old ? 2 : 3;"
            "const {innerWidth: viewport} = window; if (768 > viewport) {}"
            "if (width < 600) {} function local(width) { return width < 448 }"
            "function other() { const width = card.clientWidth; return width < 654 }"
        )})
        self.assertEqual(self.categories(data["violations"]), {"non_standard_breakpoint": 3})

    def test_all_width_paths_and_wrong_primitive_props(self):
        vue = (
            "<template><ElDialog width='520px'/><el-dialog :width='590'/><ElDrawer size='640px'/>"
            "<ElDrawer :size=\"'710px'\"/><EditorDialog size='xl'/><EditorDialog width='var(--dialog-md)'/>"
            "<EditorDialog drawer size='sm'/><EditorDialog :style=\"{width:w + 'px'}\"/><ElDialog/>"
            "<component :is=\"embedded ? 'section' : EditorDialog\" class='quote-modal'/>"
            "<ElDialog width='var(--dialog-md)'/><EditorDialog size='lg'/><EditorDialog/>"
            "<ElDrawer size='min(var(--drawer-lg), calc(100vw - 32px))'/></template>"
            "<style>.quote-modal { width:min(1060px, 94vw) } :global(.zw-editor.el-dialog.modal) { width:670px }"
            ".zw-editor > .el-dialog__body { width:100% }</style>"
        )
        self.assertEqual(self.categories(self.scan("portal-fe/src/Modal.vue", vue)), {"non_standard_dialog_width": 11})

    def test_script_palette_and_styles_exclude_unrelated_numbers(self):
        script = (
            "const items = [{marginPct:17.23}, {options:{padding:6}}]; const palette = ['#ff0000', 'red'];"
            "const row = { color: 'rgba(0,0,0,.5)', fontWeight:550 }; node.style.paddingLeft='7px';"
            "node.style.setProperty('z-index', '456');"
        )
        hits = self.scan("portal-fe/src/observe.js", script)
        self.assertEqual(self.categories(hits), {
            "raw_color": 3, "non_scale_typography": 1, "non_scale_px": 1, "non_standard_z_index": 1,
        })

    def test_brand_assets_and_palette_do_not_grant_file_exemptions(self):
        sources = {
            "common-fe/src/utils/palette.js": (
                "export const CHART_COLORS = { neutral:'#666', paper:'#fff', arbitrary:'#abc' };"
                "export const CHART_PALETTE=['#eee']; const other='#abc'"
            ),
            "portal-fe/src/assets/vendors/deepseek.svg": "<svg><path fill='#987'/></svg>",
            "control-fe/src/plot.svg": "<svg><style>.s { fill:tomato }</style><path stroke='red'/></svg>",
        }
        self.assertEqual(self.categories(guard.report(sources)["violations"]), {"raw_color": 6})

    def test_existing_brand_original_must_match_both_name_and_content(self):
        path = "portal-fe/src/assets/vendors/deepseek.svg"
        image = (guard.ROOT / path).read_text(encoding="utf-8")
        changed = image.replace("</svg>", "<path stroke='#abc'/></svg>")
        result = guard.report({path: image, path.replace("portal-", "control-"): changed,
                               path.replace("deepseek", "renamed"): image})
        affected = {hit["path"] for hit in result["violations"] if hit["category"] == "raw_color"}
        self.assertEqual(affected, {path.replace("portal-", "control-"), path.replace("deepseek", "renamed")})

    def test_syntax_errors_fail_closed(self):
        for path, text in (
            ("control-fe/src/Bad.vue", "<template><div></template>"),
            ("common-fe/src/Bad.css", ".a { margin: 7px;"),
            ("portal-fe/src/Bad.js", "const x = ;"),
        ):
            with self.subTest(path=path), self.assertRaises(RuntimeError) as error:
                self.scan(path, text)
            self.assertIn(path, str(error.exception))


if __name__ == "__main__":
    unittest.main()
