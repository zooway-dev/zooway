"""Check bilingual layouts on the real, locally built Demo pages in headless Chromium."""
import argparse
import json
import os
import secrets
import traceback
from pathlib import Path
from time import monotonic
from urllib.parse import urlsplit

from ui_continuity import check_delivery_step, check_icon_tip, check_probes, leave_for, marked, observe, same_dialog

HEX_CHARS = set('0123456789abcdefABCDEF')
LAYOUT_TIMEOUT_MS = 6000


def observe_layout(page):
    """Keep measurements separate from the uninterrupted interaction observer."""
    page.set_default_timeout(LAYOUT_TIMEOUT_MS)
    page.add_init_script("""(() => {
        let pointer, sample, lastClick
        addEventListener('pointermove', e => { pointer = [e.clientX, e.clientY] }, true)
        const name = el => el && [el.localName, el.id, el.getAttribute('class')].filter(Boolean).join(' ').slice(0, 120)
        addEventListener('click', e => {
            if (e.target instanceof Element) lastClick = name(e.target.closest('button,[role=button]') || e.target)
        }, true)
        const state = el => {
            if (!el) return null
            const r = el.getBoundingClientRect(), css = getComputedStyle(el)
            return { node: name(el), box: [r.x, r.y, r.width, r.height], opacity: css.opacity,
                visibility: css.visibility, hidden: el.getAttribute('aria-hidden'),
                expanded: el.getAttribute('aria-expanded'), options: el.querySelectorAll('[role=option]').length }
        }
        function context() {
            const dialog = [...document.querySelectorAll('dialog[open], .zw-editor[data-editor-open]')].at(-1)
            const inside = document.documentElement.matches(':hover')
            return { route: location.hash.split('?')[0], focus: name(document.activeElement),
                focusBox: state(document.activeElement), lastPointer: pointer, lastClick,
                hit: inside && pointer ? name(document.elementFromPoint(...pointer)) : null, dialog: name(dialog),
                disabled: dialog && [...dialog.querySelectorAll('button:disabled')].map(name),
                alerts: dialog?.querySelectorAll('[role=alert]').length,
                control: state((dialog || document).querySelector('[role=combobox][aria-expanded=true]')) }
        }
        function moving(animation, root) {
            const effect = animation.effect, node = effect?.target
            if (!node || !(node.contains(root) || root.contains(node))) return false
            if (!animation.pending && animation.playState !== 'running') return false
            if (!Number.isFinite(effect.getComputedTiming().endTime)) return false
            // Only presentation transitions, never wait for a width or alignment defect to disappear.
            return effect.getKeyframes().some(key => 'opacity' in key || 'transform' in key ||
                'translate' in key || 'scale' in key || 'visibility' in key)
        }
        // Vue applies the initial frame before the browser has a CSS transition to report.
        const starting = ['enter', 'appear', 'leave'].map(phase =>
            '[class*="-' + phase + '-from"][class*="-' + phase + '-active"]').join(',')
        function settled(root) {
            if (root.closest(starting) || root.querySelector(starting)) return false
            return !document.getAnimations().some(animation => moving(animation, root))
        }
        const hoverTips = new Set()
        function rememberTips(owner) {
            for (const id of owner.getAttribute?.('aria-describedby')?.split(' ') || []) {
                if (document.getElementById(id)?.matches('[role=tooltip]')) hoverTips.add(id)
            }
        }
        function neutralScan(root) {
            if (root !== document.body) return false
            hoverTips.clear()
            document.querySelectorAll('[aria-describedby]:hover').forEach(rememberTips)
            return true
        }
        // A delayed tooltip can be attached between the snapshot and Playwright moving off page.
        // Capture just the actual exit path, never hide or exempt unrelated overlays.
        addEventListener('mouseout', e => {
            if (!e.relatedTarget) e.composedPath().forEach(rememberTips)
        }, true)
        function ready(root) {
            if (!root.isConnected) return 'detached'
            if (root === document.body && [...hoverTips].some(id => document.getElementById(id)?.getClientRects().length)) return false
            // A save notification may still be fading above the list. Never re-run a text assertion.
            const toast = document.querySelector('.toast[role=status]')?.getBoundingClientRect()
            if (toast?.width && toast.height) {
                const box = root.getBoundingClientRect()
                if (toast.left < box.right && toast.right > box.left &&
                    toast.top < box.bottom && toast.bottom > box.top) return false
            }
            if (!settled(root)) return false
            const surface = root.closest('.el-popper, .zw-editor, dialog[open]')
            if (!surface) return 'ready'
            const r = surface.getBoundingClientRect()
            const hit = document.elementFromPoint(r.left + r.width / 2, r.top + Math.min(28, r.height / 2))
            if (!root.checkVisibility({opacityProperty: true, visibilityProperty: true}) ||
                root.closest('[aria-hidden=true]') || !r.width || !r.height ||
                (surface.matches('.el-popper') && !surface.contains(hit))) {
                return { surface: state(surface), target: state(root), hit: name(hit) }
            }
            return 'ready'
        }
        window.__layout = {
            ready, settled, neutralScan,
            reset() { sample = lastClick = undefined },
            record(root, checked, obstruction) {
                sample = { ...context(), root: state(root), popper: state(root.closest('.el-popper')), checked, obstruction }
            },
            report() { return { sample, current: context() } }
        }
    })()""")


def layout_deadline():
    return monotonic() + LAYOUT_TIMEOUT_MS / 1000

def remaining(deadline):
    ms = int((deadline - monotonic()) * 1000)
    assert ms > 0, 'Layout preparation exceeded the original 6000ms budget'
    return ms


def prepare_measurement(root, *, opening=False, deadline=None):
    """One deadline for visibility, replacement and presentation. Never poll an assertion."""
    page = root.page
    if deadline is None:
        deadline = layout_deadline()

    # Only whole-page scans are neutral. Never reset the pointer in hover, focus or Esc checks.
    if not opening and root.evaluate('el => window.__layout.neutralScan(el)', timeout=remaining(deadline)):
        page.mouse.move(-1, -1)
    while True:
        if opening:
            root.wait_for(state='visible', timeout=remaining(deadline))
        target = root.element_handle(timeout=remaining(deadline))
        try:
            status = page.wait_for_function('el => window.__layout.ready(el)', arg=target, timeout=remaining(deadline))
            result = status.json_value()
            status.dispose()
        finally:
            target.dispose()
        if result != 'detached':
            assert result == 'ready', f'Hidden or obstructed layout surface: {result}'
            return


def focus_control(control):
    """Wait before initiating keyboard input, never refocus a lost target."""
    deadline = layout_deadline()
    prepare_measurement(control, opening=True, deadline=deadline)
    control.focus(timeout=remaining(deadline))


def wait_for_tip(tip):
    """Passive hints must paint, but unlike interactive poppers they need not receive pointer events."""
    deadline = layout_deadline()
    tip.wait_for(state='visible', timeout=remaining(deadline))
    target = tip.element_handle(timeout=remaining(deadline))
    try:
        tip.page.wait_for_function('el => window.__layout.settled(el)', arg=target, timeout=remaining(deadline))
        assert target.evaluate('el => el.isConnected && el.checkVisibility({opacityProperty: true, visibilityProperty: true})')
    finally:
        target.dispose()


def layout_failure(page, error):
    # Bare asserts have no message. Keep the original call chain and the actual measurement frame.
    frames = traceback.extract_tb(error.__traceback__)
    where = '\n'.join(f'{Path(f.filename).name}:{f.lineno} {f.name}: {f.line}' for f in frames)
    try:
        snapshot = page.evaluate('window.__layout?.report()')
    except Exception as diagnostic_error:
        snapshot = f'Layout context unavailable: {type(diagnostic_error).__name__}'
    return f'{type(error).__name__}: {error}\n{where}\n{json.dumps(snapshot, ensure_ascii=False)}'


def has_uuid(text):
    """Linear scan for an 8-4-4-4-12 UUID substring without regex backtracking."""
    s = str(text or '')
    n = len(s)
    for i in range(0, n - 35):
        if (s[i + 8] == '-' and s[i + 13] == '-' and s[i + 18] == '-' and s[i + 23] == '-'
                and all(s[i + k] in HEX_CHARS for k in (*range(0, 8), *range(9, 13), *range(14, 18), *range(19, 23), *range(24, 36)))):
            return True
    return False


def check_page_head_desktop(page):
    """Ensure desktop .page-head action buttons never wrap onto multiple lines or overflow."""
    if page.viewport_size['width'] < 1280:
        return
    result = page.evaluate("""() => {
        const head = document.querySelector('main .page-head')
        if (!head) return { ok: true }
        const btns = [...head.querySelectorAll('button.btn')].filter(b => b.offsetParent && b.getClientRects().length)
        const tops = btns.map(b => Math.round(b.getBoundingClientRect().top))
        const wrapped = tops.length > 1 && Math.max(...tops) - Math.min(...tops) > 4
        const overflow = head.scrollWidth > head.clientWidth + 1
        return { ok: !wrapped && !overflow, wrapped, overflow, tops, labels: btns.map(b => b.innerText.trim()) }
    }""")
    assert result['ok'], f'Desktop .page-head layout regression: {result}'


def check_form_proportions(page):
    """Enforce desktop proportions across all views: segmented bounds, filter width cap, submit order, details spacing, typography scale and zero ETag leaks."""
    if page.viewport_size['width'] < 1280:
        return
    issues = page.evaluate("""() => {
        const bad = []
        const visible = el => Boolean(el && el.offsetParent && el.getClientRects().length)
        // 1. Segmented controls and date pickers must stay compact.
        for (const seg of document.querySelectorAll('main .el-segmented:not(.el-segmented--block)')) {
            if (!visible(seg)) continue
            const w = Math.round(seg.getBoundingClientRect().width)
            const opts = Math.max(1, seg.querySelectorAll('.el-segmented__item').length)
            if (w > 480 || (w / opts) > 200) bad.push(`oversized ElSegmented (${w}px for ${opts} opts)`)
        }
        for (const inp of document.querySelectorAll('main input[type="date"], main .el-date-editor')) {
            if (!visible(inp)) continue
            const w = Math.round(inp.getBoundingClientRect().width)
            if (w > 260) bad.push(`oversized date input (${w}px)`)
        }
        // 2. Filter controls inside multi-field filter panels must not sprawl edge-to-edge.
        const filterSel = '.filter-panel, .filter-bar, .triage-grid, .audit-filter-panel, .cost-filters, .cleanup .inputs, .pricing-filter-bar'
        for (const box of document.querySelectorAll(`main :is(${filterSel})`)) {
            if (!visible(box)) continue
            for (const ctrl of box.querySelectorAll('input:not([type=hidden]):not([type=checkbox]):not([type=radio]):not(.el-select__input):not(.el-input__inner), select, .el-select, .el-date-editor')) {
                if (!visible(ctrl) || ctrl.closest('.trp-group')) continue
                const w = Math.round(ctrl.getBoundingClientRect().width)
                if (w > 340) bad.push(`sprawling filter control (${w}px: ${ctrl.placeholder || ctrl.className})`)
            }
        }
        // 3. Submit buttons inside a <form> must not sit strictly above lower input rows.
        for (const form of document.querySelectorAll('main form')) {
            if (!visible(form) || form.closest('dialog, .zw-editor')) continue
            const fields = [...form.querySelectorAll('input:not([type=hidden]):not([type=checkbox]):not([type=radio]):not(.el-select__input), select, textarea, .el-select, .el-date-editor')].filter(visible)
            const submits = [...form.querySelectorAll('button[type="submit"]')].filter(visible)
            if (!fields.length || !submits.length) continue
            const maxFieldTop = Math.max(...fields.map(el => el.getBoundingClientRect().top))
            for (const btn of submits) {
                const br = btn.getBoundingClientRect()
                if (br.bottom < maxFieldTop - 4) {
                    bad.push(`submit "${btn.innerText.trim()}" (${Math.round(br.bottom)}px) sits above lower form fields (${Math.round(maxFieldTop)}px)`)
                }
            }
        }
        // 4. Element Plus collapse headers must keep generous horizontal padding (>= 12px) and expanded bodies top breathing room.
        for (const hdr of document.querySelectorAll('main .el-collapse-item__header, :is(dialog[open],.zw-editor[data-editor-open]) .el-collapse-item__header')) {
            if (!visible(hdr)) continue
            const hcss = getComputedStyle(hdr)
            const padL = parseFloat(hcss.paddingLeft) || 0
            const padR = parseFloat(hcss.paddingRight) || 0
            if (padL < 12 || padR < 12) {
                bad.push(`cramped collapse header padding (left=${padL}px, right=${padR}px on "${(hdr.innerText || '').trim().slice(0, 24)}")`)
            }
        }
        for (const body of document.querySelectorAll('main .el-collapse-item.is-active .el-collapse-item__content, :is(dialog[open],.zw-editor[data-editor-open]) .el-collapse-item.is-active .el-collapse-item__content')) {
            if (!visible(body)) continue
            const padTop = parseFloat(getComputedStyle(body).paddingTop) || 0
            if (padTop < 6) bad.push(`cramped expanded collapse content (paddingTop=${padTop}px)`)
        }
        for (const det of document.querySelectorAll('main details[open]')) {
            if (!visible(det)) continue
            const sum = det.querySelector(':scope > summary')
            const body = [...det.children].find(el => el !== sum && visible(el))
            if (!sum || !body) continue
            const style = getComputedStyle(body)
            const padTop = parseFloat(style.paddingTop) || 0
            const gap = body.getBoundingClientRect().top - sum.getBoundingClientRect().bottom
            if (padTop < 6 && gap < 6) bad.push(`cramped <details[open]> body (paddingTop=${padTop}px, gap=${Math.round(gap)}px)`)
        }
        // 5. Typography hierarchy, text-box padding and single-line control height bounds.
        const h1s = [...document.querySelectorAll('main h1')].filter(visible)
        const h2s = [...document.querySelectorAll('main h2')].filter(visible)
        const minH1 = h1s.length ? Math.min(...h1s.map(el => parseFloat(getComputedStyle(el).fontSize))) : 0
        const maxH2 = h2s.length ? Math.max(...h2s.map(el => parseFloat(getComputedStyle(el).fontSize))) : 0
        if (minH1 && maxH2 && minH1 <= maxH2) bad.push(`heading scale inverted: h1=${minH1}px <= h2=${maxH2}px`)
        for (const h of [...h1s, ...h2s, ...[...document.querySelectorAll('main h3')].filter(visible)]) {
            const css = getComputedStyle(h)
            const fs = parseFloat(css.fontSize) || 13
            const lh = parseFloat(css.lineHeight) || fs * 1.25
            if (lh < fs * 1.15) bad.push(`cramped heading line-height (${lh.toFixed(1)}px for ${fs}px ${h.tagName})`)
        }
        for (const box of document.querySelectorAll('main .diagnosis-body, main .el-alert, main .alert, main .sub-box')) {
            if (!visible(box)) continue
            // ElDisclosure owns the padding around the diagnosis grid.
            const css = getComputedStyle(box.closest('.request-diagnosis .el-collapse-item__content') || box)
            if ((parseFloat(css.paddingTop) || 0) < 6 || (parseFloat(css.paddingBottom) || 0) < 6) {
                bad.push(`cramped text box padding (${css.paddingTop}/${css.paddingBottom} on .${box.className.split(' ')[0]})`)
            }
        }
        for (const ctrl of document.querySelectorAll('main .input:not(textarea), main .el-input__wrapper, main select.select, main .el-select__wrapper, main .el-date-editor')) {
            if (!visible(ctrl) || ctrl.closest('table, .trp-group')) continue
            const h = Math.round(ctrl.getBoundingClientRect().height)
            if (h < 28 || h > 44) bad.push(`abnormal control height (${h}px on ${ctrl.className})`)
        }
        // 6. Compact tab bars (<= 3 tabs) inside <main> must not stretch across >75% of <main> width.
        const mainEl = document.querySelector('main')
        const mainW = mainEl ? mainEl.getBoundingClientRect().width : 0
        if (mainW > 0) {
            for (const bar of document.querySelectorAll('main .tabs')) {
                if (!visible(bar) || bar.closest('dialog, .zw-editor')) continue
                const btns = [...bar.querySelectorAll(':scope > .tab-btn')].filter(visible)
                if (btns.length >= 1 && btns.length <= 3) {
                    const barW = bar.getBoundingClientRect().width
                    if (barW > mainW * 0.75) {
                        bad.push(`stretched compact .tabs bar (${Math.round(barW)}px / ${Math.round(mainW)}px for ${btns.length} tabs)`)
                    }
                }
            }
        }
        // 7. Horizontal flex rows must not cram a single-line checkbox/label beside a tall stacked .field.
        for (const row of document.querySelectorAll('main form, main div, :is(dialog[open],.zw-editor[data-editor-open]) form, :is(dialog[open],.zw-editor[data-editor-open]) div')) {
            if (!visible(row)) continue
            const css = getComputedStyle(row)
            if (!css.display.includes('flex') || css.flexDirection !== 'row') continue
            const kids = [...row.children].filter(visible)
            const fields = kids.filter(el => el.classList.contains('field') && el.getBoundingClientRect().height >= 50)
            const singles = kids.filter(el => ((el.tagName === 'LABEL' && !el.classList.contains('field')) || el.classList.contains('inline-check')) && el.getBoundingClientRect().height <= 32)
            for (const f of fields) {
                const fr = f.getBoundingClientRect()
                for (const s of singles) {
                    const sr = s.getBoundingClientRect()
                    if (Math.abs(fr.top - sr.top) < Math.min(fr.height, sr.height) && (fr.height - sr.height) >= 20) {
                        bad.push(`mixed single-line label (${Math.round(sr.height)}px) beside multi-line .field (${Math.round(fr.height)}px) in .${row.className.split(' ')[0] || row.tagName}`)
                    }
                }
            }
        }
        // 8. Filter bar selects & single-line inputs must keep compact semantic widths (<= 240px) even on wide screens.
        for (const ctrl of document.querySelectorAll('.triage-grid .el-select, .entity-filter-group .el-select, .entity-filter-group .input, .pricing-filter-bar .el-select, .pricing-filter-bar .input, .filter-panel .el-select, .filter-panel .input, .cost-filters .el-select, .cost-filters .input, .audit-filter-grid .el-select, .audit-filter-grid .input, .cleanup .inputs .el-select, .cleanup .inputs .el-date-editor')) {
            if (!visible(ctrl) || ctrl.closest('table, dialog, .zw-editor')) continue
            const w = Math.round(ctrl.getBoundingClientRect().width)
            if (w > 240) bad.push(`oversized filter control (${w}px > 240px on ${ctrl.className})`)
        }
        // 9. Visible input placeholders must not truncate inside their input box, and field labels must stay free of parentheses.
        const canvas = document.createElement('canvas')
        const ctx = canvas.getContext('2d')
        for (const inp of document.querySelectorAll('main input[placeholder]:not([type=hidden]):not(.el-select__input), :is(dialog[open],.zw-editor[data-editor-open]) input[placeholder]:not([type=hidden]):not(.el-select__input)')) {
            if (!visible(inp) || inp.closest('table') || inp.value) continue
            const ph = (inp.getAttribute('placeholder') || '').trim()
            if (!ph) continue
            const css = getComputedStyle(inp)
            ctx.font = `${css.fontWeight} ${css.fontSize} ${css.fontFamily}`
            const textW = ctx.measureText(ph).width
            const availW = inp.clientWidth - (parseFloat(css.paddingLeft) || 0) - (parseFloat(css.paddingRight) || 0)
            if (availW > 20 && textW > availW + 6) {
                bad.push(`truncated placeholder ("${ph}" needs ${Math.round(textW)}px > ${Math.round(availW)}px)`)
            }
        }
        for (const lbl of document.querySelectorAll('main .field > label:first-child, :is(dialog[open],.zw-editor[data-editor-open]) .field > label:first-child')) {
            if (!visible(lbl) || lbl.querySelector('input[type=checkbox], .el-switch')) continue
            const text = (lbl.innerText || '').trim()
            if (text.includes('(') || text.includes('（')) {
                bad.push(`parenthetical field label ("${text}")`)
            }
        }
        // 10. Disclosure summaries must not stack a CSS ::after chevron on top of a Lucide chevron SVG.
        for (const sum of document.querySelectorAll('main details > summary, :is(dialog[open],.zw-editor[data-editor-open]) details > summary')) {
            if (!visible(sum)) continue
            const hasSvg = Boolean(sum.querySelector('.adv-chevron, svg.lucide-chevron-down'))
            const afterContent = getComputedStyle(sum, '::after').content
            if (hasSvg && afterContent && afterContent !== 'none' && afterContent !== 'normal') {
                bad.push(`duplicate chevron on <summary> ("${(sum.innerText || '').trim().slice(0, 24)}")`)
            }
        }
        // 11. Horizontal form label columns must stay flush-left and shrink-wrap to their column's longest label
        // (no bloated global fixed label column leaving wide dead air before controls).
        const range = document.createRange()
        const fieldCols = new Map()
        for (const field of document.querySelectorAll('main .field, :is(dialog[open],.zw-editor[data-editor-open]) .field')) {
            if (!visible(field) || field.closest('table, .inspector-fields')) continue
            const lbl = field.querySelector(':scope > label:first-child')
            const ctrl = [...field.children].find(el => el !== lbl && !el.classList.contains('field-focus-tip') && !el.classList.contains('hint') && visible(el))
            if (!lbl || !ctrl || !visible(lbl)) continue
            const lr = lbl.getBoundingClientRect()
            const cr = ctrl.getBoundingClientRect()
            if (cr.left < lr.right - 2 || Math.abs(lr.top - cr.top) > Math.max(lr.height, cr.height)) continue
            range.selectNodeContents(lbl)
            const tr = range.getBoundingClientRect()
            if (!tr.width) continue
            const fr = field.getBoundingClientRect()
            if (tr.left - fr.left > 6) {
                bad.push(`indented left label ("${(lbl.innerText || '').trim()}" offset ${Math.round(tr.left - fr.left)}px)`)
            }
            const group = field.closest('.form-grid, .form-grid-3, .form-stack, .filter-grid') || field
            const colKey = `${group.tagName}:${Math.round(group.getBoundingClientRect().top)}:${Math.round(fr.left / 4)}`
            const gap = Math.round(cr.left - tr.right)
            const cur = fieldCols.get(colKey)
            if (!cur || gap < cur.minGap) fieldCols.set(colKey, { minGap: gap, label: (lbl.innerText || '').trim() })
        }
        for (const col of fieldCols.values()) {
            if (col.minGap > 18) {
                bad.push(`bloated label column gap (${col.minGap}px > 18px on "${col.label}")`)
            }
        }
        // 12. Every visible table header row must keep one uniform text-align direction (never mixing left & right/center).
        for (const tbl of document.querySelectorAll('main table, :is(dialog[open],.zw-editor[data-editor-open]) table')) {
            if (!visible(tbl)) continue
            for (const row of tbl.querySelectorAll('thead > tr')) {
                const ths = [...row.querySelectorAll(':scope > th')].filter(visible)
                if (ths.length < 2) continue
                const aligns = new Set(ths.map(th => {
                    const a = getComputedStyle(th).textAlign
                    if (a === 'start') return 'left'
                    if (a === 'end') return 'right'
                    return a
                }))
                if (aligns.size > 1) {
                    bad.push(`mixed table header alignments (${[...aligns].join(', ')}) in "${ths.map(t => t.innerText.trim()).slice(0, 4).join(' | ')}"`)
                }
            }
        }
        // 13. Horizontal desktop filters retain their left labels. The editor
        // and grid counterparts must pass the inverse geometry check below.
        for (const ctrl of document.querySelectorAll('main :is(.el-select, .catalog-picker, .history-filter), :is(dialog[open],.zw-editor[data-editor-open]) :is(.el-select, .catalog-picker, .history-filter)')) {
            if (!visible(ctrl) || ctrl.closest('table, .quick-connect, .el-pagination, .rail-preset-select')) continue
            if (ctrl.classList.contains('el-select') && ctrl.closest('.history-filter')) continue
            const wrap = ctrl.closest('.field, .target, .fp-field, .scope')
            if (!wrap || !visible(wrap)) continue
            if (wrap.closest('dialog, .zw-editor, .form-grid, .form-grid-3')) continue
            const lbl = wrap.tagName === 'LABEL'
                ? wrap
                : [...wrap.children].find(el => el !== ctrl && visible(el) && (el.tagName === 'LABEL' || (el.tagName === 'SPAN' && !el.classList.contains('badge') && !el.classList.contains('sub') && !el.classList.contains('hint') && !el.classList.contains('field-focus-tip'))))
            if (!lbl) continue
            let lr = lbl.getBoundingClientRect()
            if (lbl === wrap) {
                const textNode = [...lbl.childNodes].find(n => n.nodeType === Node.TEXT_NODE && n.textContent.trim())
                if (!textNode) continue
                range.selectNodeContents(textNode)
                lr = range.getBoundingClientRect()
            }
            const cr = ctrl.getBoundingClientRect()
            if (lr.width > 0 && lr.bottom <= cr.top + 2) {
                bad.push(`stacked dropdown label ("${(lbl.innerText || '').trim().slice(0, 24)}" sits ${Math.round(cr.top - lr.bottom)}px above control)`)
            }
        }
        // 14. ElSelect must never carry the legacy native .select class (which draws a double border and double chevron).
        for (const sel of document.querySelectorAll('main .el-select.select, :is(dialog[open],.zw-editor[data-editor-open]) .el-select.select')) {
            if (visible(sel)) bad.push(`double-styled ElSelect carrying legacy .select class (${sel.id || sel.className})`)
        }
        // 15. Normal table cells must not contain block .alert boxes or multi-line wrapped .badge/.el-tag pills.
        for (const td of document.querySelectorAll('main :is(table.data-table,.zw-table) tbody td, :is(dialog[open],.zw-editor[data-editor-open]) :is(table.data-table,.zw-table) tbody td')) {
            if (!visible(td) || td.colSpan > 1) continue
            for (const al of td.querySelectorAll('.alert')) {
                if (visible(al)) bad.push(`block .alert inside table cell ("${(al.innerText || '').trim().slice(0, 28)}")`)
            }
            for (const badge of td.querySelectorAll('.badge, .el-tag')) {
                if (!visible(badge)) continue
                const h = Math.round(badge.getBoundingClientRect().height)
                if (h > 34) bad.push(`multi-line wrapped badge in table cell (${h}px > 34px: "${(badge.innerText || '').trim().slice(0, 28)}")`)
            }
        }
        // 15. Standalone list search ElInputs without a left label must align flush-left with their list card (no phantom left padding).
        for (const sf of document.querySelectorAll('main .search-field .el-input')) {
            if (!visible(sf) || sf.closest('table, dialog, .zw-editor')) continue
            const wrap = sf.querySelector('.el-input__wrapper')
            if (!wrap || !visible(wrap)) continue
            const sr = sf.getBoundingClientRect()
            const wr = wrap.getBoundingClientRect()
            if (wr.left - sr.left > 4) {
                bad.push(`search ElInput indented ${Math.round(wr.left - sr.left)}px inside .search-field`)
            }
            const bar = sf.closest('.catalog-actions, .toolbar, .card-header')
            const card = bar?.nextElementSibling?.classList?.contains('card')
                ? bar.nextElementSibling
                : document.querySelector('main .card')
            if (bar && card && visible(card)) {
                const siblingsBefore = [...bar.children].filter(el => visible(el) && el.getBoundingClientRect().right <= sr.left + 2)
                if (!siblingsBefore.length) {
                    const delta = Math.round(wr.left - card.getBoundingClientRect().left)
                    if (Math.abs(delta) > 4) {
                        bad.push(`standalone list search input misaligned with list card left edge (delta ${delta}px)`)
                    }
                }
            }
        }
        // 16. Editor and filter grids have the same row height and control alignment limits.
        for (const grid of document.querySelectorAll(':is(main,dialog[open],.zw-editor[data-editor-open]) :is(.form-grid,.form-grid-3,.filter-grid)')) {
            if (!visible(grid)) continue
            const fields = [...grid.children].filter(el => visible(el) && el.classList.contains('field'))
            const rows = []
            for (const f of fields) {
                const fr = f.getBoundingClientRect()
                const ctrl = f.querySelector(':scope > .el-input .el-input__wrapper, :scope > .el-select .el-select__wrapper, :scope > .catalog-picker, :scope > .el-date-editor .el-input__wrapper')
                const cr = ctrl && visible(ctrl) ? ctrl.getBoundingClientRect() : null
                const bucket = rows.find(r => Math.abs(r.top - fr.top) < 16)
                const item = { f, fr, cr, label: (f.querySelector(':scope > label:first-child')?.innerText || '').trim() }
                if (bucket) bucket.items.push(item)
                else rows.push({ top: fr.top, items: [item] })
            }
            for (const row of rows) {
                if (row.items.length < 2) continue
                const heights = row.items.map(it => Math.round(it.fr.height))
                if (Math.max(...heights) - Math.min(...heights) > 8) {
                    bad.push(`mixed single/multi-line .field heights in .form-grid row (${row.items.map(it => `${it.label}:${Math.round(it.fr.height)}px`).join(', ')})`)
                }
                const withCtrl = row.items.filter(it => it.cr)
                if (withCtrl.length >= 2) {
                    const tops = withCtrl.map(it => Math.round(it.cr.top))
                    if (Math.max(...tops) - Math.min(...tops) > 3) {
                        bad.push(`misaligned sibling controls in .form-grid row (${withCtrl.map(it => `${it.label}:y=${Math.round(it.cr.top)}`).join(', ')})`)
                    }
                }
            }
        }
        const mainText = document.querySelector('main')?.innerText || ''
        if (mainText.includes('ETag:')) bad.push('raw HTTP ETag exposed in page UI')
        return bad
    }""")
    assert not issues, f'Desktop form/typography guardrail violation: {issues}'


def check_field_geometry(root):
    """Test the declared form layout against the painted label and its own control."""
    result = root.evaluate("""root => {
        const issues = [], checked = { labels: 0, topLabels: 0, primaryInputs: 0 }
        const rect = el => el.getBoundingClientRect()
        const middle = r => (r.top + r.bottom) / 2
        const visible = el => el?.getClientRects().length && el.offsetWidth && el.offsetHeight
            && getComputedStyle(el).visibility !== 'hidden' && !el.closest('[aria-hidden="true"]')
        const name = el => el.innerText.trim().slice(0, 50)
        const editor = 'dialog, .zw-editor, .el-drawer'
        const top = editor + ', .form-grid, .form-grid-3, .el-form--label-top'
        const previous = new Map()
        // Test independent fields, not suffix selectors (units, currency),
        // page sizes or the short per-row numbers inside pricing tables.
        const input = '.el-input__wrapper, .el-select__wrapper, .el-textarea__inner, .picker-trigger'
        if (innerWidth >= 1200) for (const control of root.querySelectorAll(input)) {
            if (!visible(control) || !control.closest(editor) || control.closest('table, .el-popper, .el-pagination')) continue
            const field = control.closest('.field')
            if (!field) continue
            const amount = field.querySelector('.budget-inputs .el-input__wrapper:has(input[inputmode=decimal])')
            if ((amount || field.querySelector(input)) !== control) continue
            checked.primaryInputs++
            if (rect(control).width < 140)
                issues.push('narrow primary input: ' + name(field) + ' ' + rect(control).width + 'px')
        }
        // Measure actual text fragments. A nowrap rule alone can still clip a label
        // or paint its last character on top of the next control.
        for (const label of root.querySelectorAll('.field > label, label.field')) {
            if (!visible(label)) continue
            const wrapped = label.classList.contains('field')
            const field = wrapped ? label : label.parentElement
            const sibling = [...field.children].find(el => el !== label && visible(el)
                && !el.matches('.hint,.field-focus-tip,.sub'))
            if (!sibling) continue
            let box = rect(label)
            const next = rect(sibling)
            const walker = document.createTreeWalker(label, NodeFilter.SHOW_TEXT)
            const range = document.createRange(), fragments = []
            while (walker.nextNode()) {
                if (!walker.currentNode.textContent.trim()) continue
                if (wrapped && walker.currentNode.parentElement !== label) continue
                range.selectNodeContents(walker.currentNode)
                fragments.push(...[...range.getClientRects()].filter(r => r.width && r.height))
            }
            if (!fragments.length) continue
            const owner = field.closest(top)
            if (owner && (wrapped || label === field.firstElementChild)) {
                // A wrapping <label> creates anonymous text rows before the
                // input. Use their line boxes, not the entire enclosing label.
                if (wrapped) {
                    const line = parseFloat(getComputedStyle(label).lineHeight)
                    const lines = new Set(fragments.map(r => Math.round(middle(r))))
                    box = { left: fragments[0].left, right: box.right, top: box.top, bottom: box.top + lines.size * line }
                }
                checked.topLabels++
                const gap = next.top - box.bottom
                if (Math.abs(gap - 4) > 0.5 || Math.abs(next.left - box.left) > 2)
                    issues.push('misplaced top label: ' + name(label) + ' gap ' + gap + 'px, x ' + (next.left - box.left))
                if (fragments.some(r => r.left < box.left - 1 || r.right > box.right + 1 || r.bottom > box.bottom + 1))
                    issues.push('clipped top label: ' + name(label))
                const above = previous.get(owner) || []
                if (above.some(r => r.left < next.right && r.right > next.left && r.top < box.top && box.top - r.bottom <= gap))
                    issues.push('top label closer to previous field: ' + name(label))
                above.push(next)
                previous.set(owner, above)
                continue
            }
            if (wrapped || innerWidth < 600 || next.left <= box.left || next.top >= box.bottom || next.bottom <= box.top) continue
            checked.labels++
            const gap = next.left - Math.max(...fragments.map(r => r.right))
            if (gap > 48) issues.push('excess horizontal gap: ' + name(label) + ' ' + gap + 'px')
            if (fragments.some(r => Math.abs(middle(r) - middle(fragments[0])) > fragments[0].height / 2
                    || r.right > Math.min(box.right, next.left) + 1 || r.left < box.left - 1))
                issues.push('wrapped or clipped horizontal label: ' + name(label))
        }
        return { issues, checked }
    }""")
    assert not result['issues'], f'Form geometry violation: {result["issues"]}'
    return result['checked']


def check_text_geometry(root, *, prepared=False):
    """Check actual text runs against the boxes that can clip them, not the CSS ellipsis flag."""
    if not prepared:
        prepare_measurement(root)
    measure = """root => {
        const types = {
            selected: '.el-select__placeholder:not(.is-transparent)',
            options: '.el-select-dropdown__item',
            actions: '.el-button, .el-segmented__item, .tab-btn',
            status: '.el-tag, .badge',
            amounts: '.num, .amount'
        }
        const issues = [], checked = {}
        let obstruction
        const visible = el => el?.getClientRects().length && el.offsetWidth && el.offsetHeight
            && el.checkVisibility({ opacityProperty: true, visibilityProperty: true })
            && !el.closest('[aria-hidden="true"]')
        const modal = [...document.querySelectorAll('dialog[open], .zw-editor[data-editor-open]')].filter(visible).at(-1)
        const shown = el => visible(el) && (!modal || modal.contains(el))
        const range = document.createRange()
        function disclosedName(text, clip) {
            // These controls display user-controlled names, not fixed action
            // labels. A keyboard-reachable trigger must expose the full value.
            const el = text.parentElement.closest('.entity-tag .entity-code, .picker-trigger, .mc-id-btn, .mc-open, .req-id-head')
            if (!el || !el.contains(clip) || el.tabIndex !== 0 || el.disabled) return false
            const tip = el.closest('[data-el-tooltip]')?.getAttribute('data-el-tooltip')
            return tip?.includes(el.innerText.trim())
        }
        function clips(text, box) {
            let x = true, y = true
            for (let p = text.parentElement; p && (x || y); p = p.parentElement) {
                const css = getComputedStyle(p)
                if (css.display === 'inline' || css.display === 'contents') continue
                // A table or dialog can scroll as a whole. The content may
                // still be lost at an inner cell, tag, or select wrapper.
                if (['auto', 'scroll'].includes(css.overflowX)) x = false
                if (['auto', 'scroll'].includes(css.overflowY)) y = false
                if (css.overflowX === 'visible' && css.overflowY === 'visible') continue
                const r = p.getBoundingClientRect()
                if (x && css.overflowX !== 'visible' && (box.left < r.left - 1 || box.right > r.right + 1)) {
                    if (!disclosedName(text, p)) return true
                    x = false
                }
                if (y && css.overflowY !== 'visible' && (box.top < r.top - 1 || box.bottom > r.bottom + 1)) return true
            }
            return false
        }
        function readableBelowHeader(el, hit, x, y) {
            // The page can be partway down a list after an interaction. Prove
            // that the same point is readable by scrolling the sticky header
            // away, then restore the user's position before checking the rest.
            const header = hit.closest('header')
            if (!header || !scrollY || getComputedStyle(header).position !== 'sticky') return false
            const top = scrollY, before = el.getBoundingClientRect().top
            try {
                window.scrollBy({ top: y - innerHeight / 2, behavior: 'instant' })
                const shift = el.getBoundingClientRect().top - before
                return shift > 0 && el.contains(document.elementFromPoint(x, y + shift))
            } finally {
                window.scrollTo({ top, behavior: 'instant' })
            }
        }
        function covered(el, box) {
            if (box.left < 0 || box.right > innerWidth || box.top < 0 || box.bottom > innerHeight) return false
            if (getComputedStyle(el).pointerEvents === 'none') return false
            const y = (box.top + box.bottom) / 2
            for (const x of [box.left + 1, box.right - 1]) {
                const stack = document.elementsFromPoint(x, y)
                if (!stack.includes(el)) continue  // outside the scrolling viewport
                const hit = stack[0]
                // Filterable ElSelect overlays its transparent text input on
                // the current label. Both must belong to the same selection.
                if (hit.matches('.el-select__input') && !hit.value &&
                    el.closest('.el-select__selection')?.contains(hit)) continue
                if (!el.contains(hit) && !hit.contains(el)) {
                    if (readableBelowHeader(el, hit, x, y)) continue
                    obstruction ??= { x, y, tag: hit.localName, classes: hit.getAttribute('class') }
                    return true
                }
            }
            return false
        }
        function issue(el) {
            const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT)
            while (walker.nextNode()) {
                const node = walker.currentNode
                if (!node.textContent.trim() || node.parentElement.closest('svg, [aria-hidden="true"]')) continue
                range.selectNodeContents(node)
                for (const box of range.getClientRects()) {
                    if (!box.width || !box.height) continue
                    if (clips(node, box)) return 'clipped'
                    if (covered(el, box)) return 'covered'
                }
            }
        }
        for (const [type, selector] of Object.entries(types)) {
            checked[type] = 0
            for (const el of root.querySelectorAll(selector)) {
                if (!shown(el) || !el.innerText.trim()) continue
                checked[type]++
                const overflow = type === 'selected' && el.scrollWidth > el.clientWidth + 1
                const reason = overflow ? 'clipped' : issue(el)
                if (reason) issues.push(`${reason} ${type}: ${el.innerText.trim().slice(0, 60)}`)
            }
        }
        window.__layout.record(root, checked, obstruction)
        return { issues: [...new Set(issues)], checked }
    }"""
    result = root.evaluate(measure)
    assert not result['issues'], f'Critical text lost at {root.page.viewport_size}: {result["issues"]}'
    return result['checked']


def check_alignment(root, *, require=(), prepared=False):
    """Measure the painted controls, including nested EP wrappers, in both applications."""
    if not prepared:
        prepare_measurement(root)
    result = root.evaluate("""root => {
        const issues = [], checked = { columns: 0, rows: 0, tags: 0, searches: 0 }
        const visible = el => el?.getClientRects().length && el.offsetWidth && el.offsetHeight
            && getComputedStyle(el).visibility !== 'hidden' && !el.closest('[aria-hidden="true"]')
        const all = (el, selector) => [...el.querySelectorAll(selector)].filter(visible)
        const control = '.el-input__wrapper, .el-select__wrapper, .el-segmented, .picker-trigger, .el-switch'
        const rect = el => el.getBoundingClientRect()
        const middle = r => (r.top + r.bottom) / 2
        const name = el => (el.innerText || el.getAttribute('aria-label') || el.className)
            .trim().split('\\n')[0].slice(0, 26)
        function check(type, label, numbers) {
            if (numbers.length < 2) return
            checked[type]++
            if (Math.max(...numbers) - Math.min(...numbers) > 2)
                issues.push(`${type} ${label} [${numbers.map(n => n.toFixed(2)).join(', ')}]`)
        }
        const groups = new Map()
        for (const field of all(root, '.field')) {
            const input = all(field, control + ', .el-textarea__inner').find(el => el.closest('.field') === field)
            if (!input || field.closest('table, .el-popper')) continue
            // A titled, inset panel has its own alignment grid. Adjacent rows
            // in one form must agree even if split across several wrapper divs.
            const owner = field.closest('.sub-box, .modal-body, .el-collapse-item__content, .card-body, .gate-card, form, .card') || field.parentElement
            if (!groups.has(owner)) groups.set(owner, [])
            groups.get(owner).push({ field, input, x: rect(field).x })
        }
        for (const fields of groups.values()) {
            for (const {field, x} of fields) {
                const column = fields.filter(item => Math.abs(item.x - x) <= 2)
                if (column[0].field !== field) continue
                check('columns', column.map(item => name(item.field)).join(' / '), column.map(item => rect(item.input).x))
            }
        }
        const tools = '.form-grid, .form-grid-3, .filter-grid, .form-stack, .token-limit, .rule-builder-row, .inline-pair, .chip-grid, .catalog-actions, .topbar-status, .topbar-right, .filter-bar, .filter-actions, .pricing-filter-bar, .cost-filters, .audit-filter-grid, .entity-filter-group, .row-actions, .pool-row-actions, .pricing-row-actions, .growth-row-actions'
        for (const group of all(root, tools)) {
            const rows = []
            const buttons = '.el-button:not(.is-link,.ctip-btn,.is-text), .chip-toggle, .el-checkbox, .portal-link, .language-switch, .trp-group'
            for (const item of all(group, control + ', ' + buttons)) {
                if (item.closest(tools) !== group || item.closest('.el-popper, .el-pagination, .trp-popover')) continue
                if (item.parentElement.closest('.el-input, .el-select, .trp-group') && !item.matches(control)) continue
                const r = rect(item)
                const row = rows.find(row => Math.abs(middle(row[0].r) - middle(r)) < Math.min(row[0].r.height, r.height) / 2)
                if (row) row.push({ item, r })
                else rows.push([{ item, r }])
            }
            for (const row of rows) {
                if (row.length < 2) continue
                const label = group.className + ' ' + row.map(({item}) => name(item)).join('/')
                check('rows', 'center ' + label, row.map(({r}) => middle(r)))
                // The switch track is smaller than the button. Its center is
                // compared above, and the containing field is checked in §16.
                check('rows', 'height ' + label, row.filter(({item}) => !item.matches('.el-switch')).map(({r}) => r.height))
            }
        }
        for (const title of all(root, 'h1,h2,h3,h4,.el-collapse-item__title,.modal-title,.section-title')) {
            const tags = all(title, ':scope > .el-tag')
            if (!tags.length) continue
            const text = [...title.childNodes].find(n => n.nodeType === Node.TEXT_NODE
                ? n.textContent.trim() : n.matches?.('span:not(.el-tag,.el-icon), strong') && n.textContent.trim())
            if (!text) continue
            const range = document.createRange()
            range.selectNodeContents(text.querySelector?.(':scope > span') || text)
            const line = range.getBoundingClientRect()
            check('tags', name(title), [middle(line), ...tags.map(tag => middle(rect(tag)))])
        }
        for (const bar of all(root, '.catalog-actions, .table-filters')) {
            const search = all(bar, '.search-field .el-input__wrapper, .audit-actor .el-select__wrapper, :scope > .el-input .el-input__wrapper')[0]
            if (!search) continue
            const table = all(bar.closest('.card, main') || root, '.el-table').find(t => rect(t).top >= rect(bar).bottom - 1)
            if (table) check('searches', bar.className, [rect(search).left, rect(table).left])
        }
        return { issues, checked }
    }""")
    assert not result['issues'], f'Alignment exceeds 2 CSS pixels: {result["issues"]}'
    result['checked'].update(check_field_geometry(root))
    result['checked'].update(check_text_geometry(root, prepared=True))
    for kind in require:
        assert result['checked'][kind], (kind, result['checked'])
    return result['checked']


def check_hint_target(sample):
    moved = sample.evaluate("""sample => {
        const input = sample.querySelector('input')
        const button = sample.querySelector('button')
        const before = document.activeElement
        input.focus({ preventScroll: true })
        const down = button.getBoundingClientRect()
        button.focus({ preventScroll: true })
        const up = button.getBoundingClientRect()
        before?.focus({ preventScroll: true })
        return Math.max(Math.abs(down.top - up.top), Math.abs(down.left - up.left))
    }""")
    assert moved <= 2, f'Focus hint moved the submit button by {moved}px'


def check_shared_hint(page, lang):
    # The portal has no permanent focus hints today. Exercise both compiled
    # stylesheets with the same field structure and prove an overlap is caught.
    page.evaluate("""text => {
        const form = document.createElement('div')
        form.id = 'focus-hint-probe'
        form.className = 'form-stack'
        form.style.cssText = 'position:fixed;left:0;top:0;width:340px'
        form.innerHTML = '<div class="field"><label>Key</label><div class="el-input__wrapper"><input></div>'
            + '<span class="field-focus-tip"></span></div><div class="hint"></div><button type="button">OK</button>'
        form.querySelector('.field-focus-tip').textContent = text
        form.querySelector('.hint').textContent = text
        document.body.append(form)
    }""", 'The previous setting remains active.' if lang == 'en' else '保留原有设置。')
    sample = page.locator('#focus-hint-probe')
    try:
        if page.viewport_size['width'] >= 1200:
            label = sample.locator('.field > label')
            label.evaluate("(el, text) => el.textContent = text",
                           'Undelivered requests' if lang == 'en' else '未交付请求收费策略')
            check_alignment(sample, require=['labels'])
            assert_geometry_guard(sample, '.el-input__wrapper', 'position:relative;left:56px',
                                  check_field_geometry, 'excess horizontal gap')
            label.evaluate("el => el.style.cssText = 'white-space:normal;width:48px;overflow-wrap:anywhere'")
            try:
                check_alignment(sample)
            except AssertionError as error:
                assert 'wrapped or clipped horizontal label' in str(error), error
            else:
                raise AssertionError('A deliberately wrapped desktop label escaped detection')
            label.evaluate("el => { el.removeAttribute('style'); el.textContent = 'Key' }")
        assert check_focus_tips(sample) == 1
        check_hint_target(sample)
        unstable = page.add_style_tag(content='#focus-hint-probe .field:not(:focus-within) > .field-focus-tip {display:none}')
        try:
            expect_violation(sample, check_hint_target, 'moved the submit button')
        finally:
            unstable.evaluate('el => el.remove()')
        sample.locator('.field-focus-tip').evaluate("tip => tip.style.cssText = 'position:absolute;inset:0'")
        try:
            check_focus_tips(sample)
        except AssertionError as error:
            assert ' covers ' in str(error), error
        else:
            raise AssertionError('An intentionally overlapping hint escaped detection')
    finally:
        sample.evaluate('el => el.remove()')


def expect_violation(sample, check, expected):
    try:
        check(sample)
    except AssertionError as error:
        assert expected in str(error), (expected, str(error))
    else:
        raise AssertionError(f'Undetected geometry regression: {expected}')


def assert_geometry_guard(sample, selector, style, check, expected):
    target = sample.locator(selector)
    old = target.evaluate("""(el, style) => {
        const old = el.style.cssText
        el.style.cssText += ';transition:none!important;' + style
        return old
    }""", style)
    try:
        expect_violation(sample, check, expected)
    finally:
        target.evaluate('(el, old) => el.style.cssText = old', old)


def check_measurement_probes(browser):
    """Prove that settling presentation cannot turn a bad layout or a blocked click into a pass."""
    page = browser.new_page(reduced_motion='reduce')
    observe_layout(page)
    page.route('**/*', lambda r: r.fulfill(content_type='text/html', body="""
        <style>
          #menu, #choices { min-height: 36px }
          .probe-enter-from { opacity: 0 }
          .el-select-dropdown__item, .badge { display: block; line-height: 32px }
          section { position: relative }
          #tip { display: none; position: absolute; inset: 0 0 auto; height: 32px; background: white }
          #trigger:hover + #tip { display: block }
          #mask { position: fixed; inset: 0; background: white }
          #peer { position: relative; top: 2px }
        </style>
        <div class="el-popper" id="menu"><div id="choices" role="listbox">
          <div role="option" class="el-select-dropdown__item">Option</div>
        </div></div>
        <section id="drawer"><span class="badge">Ready</span>
          <button id="trigger" aria-describedby="tip">Show</button><span role="tooltip" id="tip">Hint</span>
        </section>
        <div class="row-actions"><button class="el-button">One</button><button id="peer" class="el-button">Two</button></div>
        <span id="spinner" aria-hidden="true" style="display:block;width:8px;height:8px"></span>
        <div id="mask" hidden></div>"""))
    try:
        page.goto('https://ui.test/measure')
        body = page.locator('body')
        choices = page.locator('#choices')
        # The parent can already be mounted while getAnimations() is still empty.
        assert choices.evaluate("""el => {
            const panel = el.parentElement
            panel.classList.add('probe-enter-from', 'probe-enter-active')
            const staged = !panel.getAnimations().length && getComputedStyle(panel).opacity === '0'
            requestAnimationFrame(() => requestAnimationFrame(() =>
                panel.classList.remove('probe-enter-from', 'probe-enter-active')))
            return staged && !window.__layout.settled(el)
        }""")
        assert check_text_geometry(choices)['options'] == 1
        # The list has dimensions before its ancestor paints. An unrelated spinner must never block it.
        assert page.locator('#menu').evaluate("""el => {
            el.animate([{opacity:0},{opacity:1}], {duration:40, delay:80, fill:'backwards'})
            document.querySelector('#spinner').animate({transform:['rotate(0deg)', 'rotate(360deg)']},
                {duration:1000, iterations:Infinity})
            return el.offsetHeight > 0 && getComputedStyle(el).opacity === '0'
        }""")
        assert check_text_geometry(choices)['options'] == 1
        assert_geometry_guard(body, '#menu', 'opacity:0', lambda _: check_text_geometry(choices), 'Hidden or obstructed')
        choices.locator('[role=option]').evaluate('el => el.remove()')
        try:
            assert check_text_geometry(choices)['options']  # Exercise a bare assert and its captured frame.
        except AssertionError as error:
            message = layout_failure(page, error)
            assert 'ui_layout_test.py:' in message and 'assert check_text_geometry' in message and '"options": 0' in message
        else:
            raise AssertionError('An empty list passed the option check')

        page.keyboard.press('Tab')
        check_focus(page, '#trigger')
        check_focus_motion(page, body)
        page.locator('#trigger').hover()
        expect_violation(page.locator('section'), check_text_geometry, 'covered status')
        assert check_text_geometry(body)['status'] == 1
        check_focus(page, '#trigger')
        # Mimic a delayed tooltip linked only as the pointer exits, before the mouseout handler.
        trigger = page.locator('#trigger')
        trigger.hover()
        trigger.evaluate("""button => {
            const tip = document.getElementById('tip')
            button.removeAttribute('aria-describedby')
            button.addEventListener('pointerout', () => {
                button.setAttribute('aria-describedby', 'tip')
                tip.style.display = 'block'
                tip.animate({}, 150).finished.then(() => { tip.style.display = '' })
            }, { once: true })
        }""")
        assert check_text_geometry(body)['status'] == 1
        assert trigger.get_attribute('aria-describedby') == 'tip'
        assert_geometry_guard(body, '#tip', 'display:block', check_text_geometry, 'covered status')
        page.locator('#trigger').blur()
        expect_violation(page, lambda p: check_focus(p, '#trigger'), 'Hidden or lost focus')
        assert check_alignment(body, require=['rows'])['rows']
        assert_geometry_guard(body, '#peer', 'top:3px', check_alignment, 'Alignment exceeds 2 CSS pixels')

        # Never let Playwright's auto-wait hide a closing overlay that eats the first physical click.
        page.evaluate("""() => {
            const trigger = document.querySelector('#trigger'), mask = document.querySelector('#mask')
            trigger.onclick = () => { trigger.dataset.clicked = 'yes' }
            addEventListener('keydown', e => { if (e.key === 'Escape') mask.hidden = false })
        }""")
        expect_violation(page, check_immediate_click, 'blocked first click')
        page.locator('#mask').evaluate("el => { el.style.pointerEvents = 'none'; el.hidden = true }")
        check_immediate_click(page)
    finally:
        page.close()


def check_focus_motion(page, body):
    # Focus belongs to the drawer immediately, even while its ancestor is off screen.
    assert page.locator('#drawer').evaluate("""drawer => {
        drawer.animate({ transform: ['translateX(110vw)', 'translateX(0)'] },
            { duration: 80, delay: 60, fill: 'backwards' })
        return drawer.contains(document.activeElement) && document.activeElement.getBoundingClientRect().left >= innerWidth
    }""")
    check_focus(page, '#drawer')
    for style in ('transform:translateX(110vw)', 'opacity:0'):
        assert_geometry_guard(body, '#drawer', style, lambda _: check_focus(page, '#drawer'), 'Hidden or lost focus')
        assert page.locator('#trigger').evaluate('el => el === document.activeElement')
    # On a fresh opening, the very first focus event must follow the container's entrance.
    button = page.locator('#trigger')
    button.evaluate("""el => {
        el.blur()
        const motion = el.parentElement.animate({ opacity: [0, 1] }, { duration: 80, delay: 60, fill: 'backwards' })
        el.addEventListener('focus', () => { el.dataset.onFocus = motion.playState }, { once: true })
    }""")
    focus_control(button)
    assert button.get_attribute('data-on-focus') == 'finished', 'Focused a control during its entrance'


def check_immediate_click(page):
    button = page.locator('#trigger')
    box = button.bounding_box()
    page.keyboard.press('Escape')
    page.mouse.click(box['x'] + box['width'] / 2, box['y'] + box['height'] / 2)
    assert button.get_attribute('data-clicked') == 'yes', 'Closing overlay blocked first click'


def check_design_probes(page, lang):
    """Require both a passing rendering and an independent bad sample for each new rule."""
    page.evaluate("""en => {
        const panel = document.createElement('dialog')
        panel.id = 'design-probe'
        panel.style.cssText = 'width:420px;max-width:90vw;padding:16px'
        panel.innerHTML = '<div class="form-grid"><div class="field form-wide">'
            + '<label for="design-probe-select"></label><div class="el-select" id="design-probe-select">'
            + '<div class="el-select__wrapper"><span class="el-select__placeholder"></span></div></div></div></div>'
            + '<div class="el-select-dropdown__item"></div><button class="el-button"></button>'
            + '<div class="badge"></div><div class="num" id="exact-amount">¥ 123,456.000000000001</div>'
            + '<div class="num">0.00</div><div class="num">—</div><div id="sample-overlap"></div>'
            + '<div class="el-tag el-tag--small entity-tag"><span class="el-tag__content">1.'
            + '<span class="entity-code" tabindex="0" style="width:48px" data-el-tooltip="upstream-model-name">'
            + 'upstream-model-name</span><span id="sample-quote">Public quote</span></span></div>'
        const labels = en ? ['Undelivered requests', 'Customer price', 'Purchase cost', 'Confirm changes', 'Pending review']
                          : ['未交付请求收费策略', '对客售价', '采购成本', '确认修改', '等待核对']
        const nodes = panel.querySelectorAll('label,.el-select__placeholder,.el-select-dropdown__item,button,.badge')
        nodes.forEach((node, i) => {
            node.style.cssText = 'position:static;display:block;line-height:24px;white-space:nowrap'
            node.textContent = labels[i]
        })
        document.body.append(panel)
        panel.showModal()
    }""", lang == 'en')
    sample = page.locator('#design-probe')
    try:
        counts = check_alignment(sample, require=['topLabels', 'primaryInputs', 'selected', 'options', 'actions', 'status'])
        assert counts['amounts'] == 3
        assert_geometry_guard(sample, 'label', 'position:relative;top:-16px', check_field_geometry, 'misplaced top label')
        assert_geometry_guard(sample, '.el-select__wrapper', 'width:139px', check_field_geometry, 'narrow primary input')
        clip = 'width:8px;max-width:8px;min-width:0;overflow:hidden;flex:none;padding:0;white-space:nowrap'
        for selector, name in [('.el-select__placeholder', 'selected'), ('.el-select-dropdown__item', 'options'),
                               ('button', 'actions'), ('.badge', 'status'), ('#exact-amount', 'amounts')]:
            assert_geometry_guard(sample, selector, clip, check_text_geometry, 'clipped ' + name)
        code = sample.locator('.entity-code')
        assert code.evaluate('el => el.scrollWidth > el.clientWidth + 1')
        for attr in ('tabindex', 'data-el-tooltip'):
            old = code.get_attribute(attr)
            code.evaluate('(el, key) => el.removeAttribute(key)', attr)
            expect_violation(sample, check_text_geometry, 'clipped status')
            code.evaluate('(el, pair) => el.setAttribute(...pair)', [attr, old])
        assert_geometry_guard(sample, '#sample-quote', clip, check_text_geometry, 'clipped status')
        assert_geometry_guard(sample, '#sample-overlap', 'position:absolute;inset:0;background:white;z-index:1',
                              check_text_geometry, 'covered actions')
    finally:
        sample.evaluate('el => { el.close(); el.remove() }')


def check_focus_tips(root):
    """Activate each focus hint and check all visible labels, help and controls around it."""
    result = root.evaluate("""async (root, budget) => {
        const deadline = performance.now() + budget
        const controls = '.el-input__wrapper, .el-select__wrapper, .picker-trigger, .el-textarea__inner, .el-segmented, .el-switch, label, .hint, .sub, .field-focus-tip'
        const previous = document.activeElement
        let count = 0
        const issues = []
        for (const tip of root.querySelectorAll('.field-focus-tip')) {
            const field = tip.closest('.field')
            const input = field?.querySelector('input:not(:disabled):not([type=hidden]),textarea:not(:disabled)')
            if (!input?.getClientRects().length || input.closest('[inert], [aria-hidden="true"]')) continue
            input.focus({ preventScroll: true })
            do {
                await new Promise(resolve => requestAnimationFrame(resolve))
                if (performance.now() >= deadline) throw Error('Focus hint presentation timed out')
            } while (!window.__layout.settled(tip))
            const a = tip.getBoundingClientRect()
            count++
            if (!tip.checkVisibility({ visibilityProperty: true, opacityProperty: true }) ||
                !a.height || !a.width || tip.scrollWidth > tip.clientWidth + 1) issues.push('missing or clipped: ' + tip.innerText)
            for (const other of root.querySelectorAll(controls)) {
                if (other.contains(tip) || tip.contains(other) || !other.getClientRects().length) continue
                const b = other.getBoundingClientRect()
                if (Math.min(a.bottom, b.bottom) > Math.max(a.top, b.top)
                    && Math.min(a.right, b.right) > Math.max(a.left, b.left))
                    issues.push(tip.innerText + ' covers ' + (other.innerText || other.className).slice(0, 30))
            }
            input.blur()
        }
        previous?.focus({ preventScroll: true })
        return { issues, count }
    }""", LAYOUT_TIMEOUT_MS)
    assert not result['issues'], result['issues']
    return result['count']


def check_dialog_geometry(dialog):
    """Verify open dialogs have no giant blank void below the footer, align solo actions right, and avoid duplicate primary buttons."""
    prepare_measurement(dialog)
    info = dialog.evaluate("""dlg => {
        const dr = dlg.getBoundingClientRect()
        const footer = [...dlg.querySelectorAll('.modal-footer, .actions')].filter(el => el.offsetParent && el.getClientRects().length).at(-1)
        const voidBelow = footer ? Math.round(dr.bottom - footer.getBoundingClientRect().bottom) : 0
        let soloLeft = false
        if (footer) {
            const fbtns = [...footer.querySelectorAll('button')].filter(b => b.offsetParent && b.getClientRects().length)
            if (fbtns.length === 1) {
                const fr = footer.getBoundingClientRect()
                const br = fbtns[0].getBoundingClientRect()
                soloLeft = (br.left + br.width / 2) < (fr.left + fr.width / 2)
            }
        }
        const labels = [...dlg.querySelectorAll('button:not(.btn-icon)')]
            .filter(b => b.offsetParent && b.getClientRects().length && !b.closest('table, .table-wrap, .chip-grid'))
            .map(b => b.innerText.trim())
            .filter(Boolean)
        const seen = new Set()
        const duplicates = []
        for (const text of labels) {
            if (seen.has(text)) duplicates.push(text)
            seen.add(text)
        }
        const mixedRows = []
        for (const row of dlg.querySelectorAll('form, div')) {
            if (!row.offsetParent || !row.getClientRects().length) continue
            const css = getComputedStyle(row)
            if (!css.display.includes('flex') || css.flexDirection !== 'row') continue
            const kids = [...row.children].filter(el => el.offsetParent && el.getClientRects().length)
            const fields = kids.filter(el => el.classList.contains('field') && el.getBoundingClientRect().height >= 50)
            const singles = kids.filter(el => ((el.tagName === 'LABEL' && !el.classList.contains('field')) || el.classList.contains('inline-check')) && el.getBoundingClientRect().height <= 32)
            for (const f of fields) {
                const fr = f.getBoundingClientRect()
                for (const s of singles) {
                    const sr = s.getBoundingClientRect()
                    if (Math.abs(fr.top - sr.top) < Math.min(fr.height, sr.height) && (fr.height - sr.height) >= 20) {
                        mixedRows.push(`${Math.round(sr.height)}px vs ${Math.round(fr.height)}px`)
                    }
                }
            }
        }
        const header = [...dlg.querySelectorAll('header, .modal-header, .guide-head')].filter(el => el.offsetParent && el.getClientRects().length)[0]
        const collapsedBody = Boolean(header && footer && (footer.getBoundingClientRect().top - header.getBoundingClientRect().bottom) < 40)
        return { voidBelow, soloLeft, duplicates, mixedRows, collapsedBody }
    }""")
    assert info['voidBelow'] <= 48, f'Excessive blank void ({info["voidBelow"]}px) below modal footer'
    assert not info['soloLeft'], 'Solo dialog footer button must align right instead of left'
    assert not info['duplicates'], f'Duplicate action buttons inside dialog: {info["duplicates"]}'
    assert not info['mixedRows'], f'Mixed single-line and multi-line form row inside dialog: {info["mixedRows"]}'
    check_alignment(dialog, prepared=True)
    assert not info['collapsedBody'], 'Modal dialog opened collapsed with no visible body between header and footer'


def check_dialog_tier(dialog, expected):
    prepare_measurement(dialog)
    width = dialog.evaluate('el => el.getBoundingClientRect().width')
    assert abs(width - expected) <= 2, (expected, width, 'Unexpected desktop dialog width')


def check_dialog_interactive_poppers(page, dialog):
    """Actually click visible ElSelect and ElDatePicker controls inside an open <dialog> and prove their poppers
    render visibly ON TOP OF the dialog (via elementsFromPoint) and close cleanly on Escape without closing the dialog."""
    selects = dialog.locator('.el-select:visible')
    if selects.count():
        target = selects.last
        target.locator('.el-select__wrapper').click()
        popper = dialog.locator('.el-select__popper:visible').first
        prepare_measurement(popper, opening=True)
        hit = popper.evaluate("""el => {
            const r = el.getBoundingClientRect()
            const cx = r.left + r.width / 2
            const cy = r.top + Math.min(28, r.height / 2)
            const top = document.elementsFromPoint(cx, cy)[0]
            return {
                w: Math.round(r.width),
                h: Math.round(r.height),
                inDialog: Boolean(el.closest(':is(dialog[open],.zw-editor[data-editor-open])')),
                hitTop: Boolean(top && (el === top || el.contains(top))),
                topTag: top ? `${top.tagName}.${top.className}` : 'none',
            }
        }""")
        assert hit['inDialog'] and hit['w'] > 80 and hit['h'] > 30 and hit['hitTop'], f'Dialog ElSelect popper hidden/clipped: {hit}'
        check_text_geometry(popper, prepared=True)
        page.keyboard.press('Escape')
        popper.wait_for(state='hidden')
        assert dialog.evaluate("d => d.matches(':is(dialog[open],.zw-editor[data-editor-open])')"), 'Escape on open ElSelect closed the enclosing <dialog>'

    pickers = dialog.locator('.el-date-editor:visible')
    if pickers.count():
        pickers.first.click()
        popper = dialog.locator('.el-picker__popper:visible').first
        prepare_measurement(popper, opening=True)
        hit = popper.evaluate("""el => {
            const r = el.getBoundingClientRect()
            const cx = r.left + r.width / 2
            const cy = r.top + Math.min(80, r.height / 2)
            const top = document.elementsFromPoint(cx, cy)[0]
            return {
                w: Math.round(r.width),
                h: Math.round(r.height),
                inDialog: Boolean(el.closest(':is(dialog[open],.zw-editor[data-editor-open])')),
                hitTop: Boolean(top && (el === top || el.contains(top))),
                topTag: top ? `${top.tagName}.${top.className}` : 'none',
            }
        }""")
        assert hit['inDialog'] and hit['w'] > 200 and hit['h'] > 200 and hit['hitTop'], f'Dialog ElDatePicker popper hidden/clipped: {hit}'
        # A midpoint may be usable while the bottom confirmation button is
        # unreachable. Check its location without auto-scrolling the overlay.
        bottom = popper.locator('.el-picker-panel__footer .el-button:visible').last
        if bottom.count():
            bottom.page.wait_for_function("""el => {
                const r = el.getBoundingClientRect()
                if (r.bottom > innerHeight || r.right > innerWidth || r.left < 0 || r.top < 0) return false
                const top = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)
                return !!top && el.contains(top)
            }""", arg=bottom.element_handle())
        page.keyboard.press('Escape')
        popper.wait_for(state='hidden')
        assert dialog.evaluate("d => d.matches(':is(dialog[open],.zw-editor[data-editor-open])')"), 'Escape on open ElDatePicker closed the enclosing <dialog>'


def check_button_borders(page, include_defaults=False):
    issues = page.evaluate("""includeDefaults => {
        const sample = document.createElement('div')
        sample.hidden = true
        sample.style.border = '1px solid var(--border)'
        // Check the bare controls once per viewport, even if every current page overrides the defaults.
        if (includeDefaults) {
            sample.append(document.createElement('button'), document.createElement('button'))
            sample.lastChild.className = 'badge'
        }
        document.body.append(sample)
        const expected = getComputedStyle(sample).borderTop
        const bad = []
        for (const button of document.querySelectorAll('button')) {
            const css = getComputedStyle(button)
            for (const side of ['borderTop', 'borderRight', 'borderBottom', 'borderLeft']) {
                const bevel = ['inset', 'outset', 'groove', 'ridge'].includes(css[side + 'Style'])
                if (bevel || (button.classList.contains('badge') && css[side] !== expected)) {
                    bad.push([button.id || button.className || 'button', side, css[side]])
                    break
                }
            }
        }
        sample.remove()
        return bad
    }""", include_defaults)
    assert not issues, f'Unexpected button border: {issues}'


def sidebar(page, zh, en):
    label = en if page.locator('html').get_attribute('lang') == 'en' else zh
    item = page.locator('.rail-nav').get_by_role('button', name=label, exact=True)
    item.click()
    page.locator('.rail-item.active').get_by_text(label, exact=True).wait_for()
    assert not page.locator('main .tabs:visible, main .task-links:visible, #operator-guide').count()


def check_alert_channels(page, lang):
    page.locator('.alerts-history-table').wait_for()
    assert not page.locator('.alerts-tabs, .alerts-rules-table, .ch-card').count()
    window = page.get_by_role('radiogroup', name='Time window' if lang == 'en' else '时间窗口')
    options = window.locator('.el-segmented__item')
    assert options.all_inner_texts() == (['Last 24h', 'Last 7d', 'All'] if lang == 'en' else ['近 24 小时', '近 7 天', '全部'])
    assert 'is-selected' in options.first.get_attribute('class')
    for index in (1, 2, 0):
        options.nth(index).click()
        assert 'is-selected' in options.nth(index).get_attribute('class')
    sidebar(page, '告警规则', 'Alert rules')
    edit = page.locator('.alerts-rules-table tbody tr').first.get_by_role(
        'button', name='Edit' if lang == 'en' else '编辑', exact=True
    )
    edit.wait_for()
    assert not page.locator('.alerts-tabs, .ch-card').count()
    sidebar(page, '通知渠道', 'Notification channels')
    cards = page.locator('.ch-card')
    cards.first.wait_for()
    assert cards.count() == 2, f'Expected 2 realistic alert channels, got {cards.count()}'
    cards_text = '\n'.join(cards.all_inner_texts())
    assert 'open.feishu.cn' in cards_text and 'alerts.internal.acme.cn' in cards_text, (
        f'Expected ch-feishu-ops and ch-webhook-custom channels, got: {cards_text!r}'
    )
    # Verify Add Notification Channel modal on Channels tab has no duplicate primary action button or blank bottom void.
    page.locator('.page-head .el-button--primary').click()
    add_dlg = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    add_dlg.wait_for()
    check_dialog_geometry(add_dlg)
    page.keyboard.press('Escape')
    add_dlg.wait_for(state='hidden')
    # Switch back to rules tab before running the rule-editor modal checks.
    sidebar(page, '告警规则', 'Alert rules')
    edit.wait_for()
    assert page.locator('.ch-card').count() == 0, 'Rules tab must hide .ch-card elements after switching back'
    edit.click()
    chip = page.locator(':is(dialog[open],.zw-editor[data-editor-open]) button.channel-chip').first
    chip.wait_for()
    page.mouse.move(0, 0)
    check_button_borders(page)
    color = chip.evaluate('el => getComputedStyle(el).color')
    chip.hover()
    # Reduced motion still leaves a short CSS transition in the browser.
    chip.evaluate('el => Promise.all(el.getAnimations().map(animation => animation.finished))')
    assert chip.evaluate('el => getComputedStyle(el).color') != color, 'Missing channel removal hover state'
    chip.press('Shift+Tab')
    page.keyboard.press('Tab')
    assert chip.evaluate("""el => {
        const css = getComputedStyle(el)
        return el.matches(':focus-visible') && css.outlineStyle !== 'none' && parseFloat(css.outlineWidth) >= 2
    }"""), 'Selected alert channel lost its keyboard focus indicator'
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    with same_dialog(page, dialog):
        check_alignment(dialog, require=['rows'])
        threshold = dialog.locator('#edit-alert-rule .num input').first
        threshold.fill('9.75')
        create = dialog.locator('.rule-channel-row > button[aria-expanded]')
        create.click()
        channel = dialog.locator('#edit-alert-channel')
        channel.wait_for()
        page.keyboard.press('Escape')
        channel.wait_for(state='hidden')
        assert threshold.input_value() == '9.75' and chip.is_visible()
        assert create.evaluate('el => document.activeElement === el')
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def clipped_labels(field):
    # Native controls and Element Plus selects can clip a selected option or placeholder even when scrollWidth is unchanged.
    return field.evaluate("""el => {
        if (el.classList.contains('el-select')) {
            const label = el.querySelector('.el-select__placeholder')
            if (!label) return []
            const text = label.innerText.trim()
            if (!text) return []
            const css = getComputedStyle(label)
            const ctx = document.createElement('canvas').getContext('2d')
            ctx.font = [css.fontStyle, css.fontWeight, css.fontSize, css.fontFamily].join(' ')
            return ctx.measureText(text).width > label.clientWidth + 0.5 ? [text] : []
        }
        const css = getComputedStyle(el)
        // Some Chromium versions already exclude input padding from clientWidth.
        const room = el.offsetWidth - parseFloat(css.borderLeftWidth) - parseFloat(css.borderRightWidth)
            - parseFloat(css.paddingLeft) - parseFloat(css.paddingRight)
        const options = el.options ? [...el.options].map(o => o.text) : [el.placeholder]
        const style = el.options ? css : getComputedStyle(el, '::placeholder')
        const ctx = document.createElement('canvas').getContext('2d')
        ctx.font = [style.fontStyle, style.fontWeight, style.fontSize, style.fontFamily].join(' ')
        return options.filter(text => ctx.measureText(text).width > room + 0.5)
    }""")


def open_el_select(page, select):
    select.locator('.el-select__wrapper').click()
    listbox_id = select.locator('input[role="combobox"]').get_attribute('aria-controls')
    listbox = page.locator(f'#{listbox_id}') if listbox_id else page.locator('.zw-select-popper:visible')
    prepare_measurement(listbox, opening=True)
    check_text_geometry(listbox, prepared=True)
    return listbox


def select_el_option(page, select, label):
    listbox = open_el_select(page, select)
    listbox.get_by_role('option', name=label, exact=True).click()
    listbox.wait_for(state='hidden')


def check_pricing_preview(page, lang):
    title = 'Access and pricing preview' if lang == 'en' else '生效权限与报价试算'
    preview = page.locator('.pricing-head-actions').get_by_role('button', name=title, exact=True)
    preview.click()
    quote = page.locator('.quote-modal[data-editor-open]')
    team = quote.locator('.quote-grid .history-filter .el-select').first
    team.wait_for()
    check_dialog_tier(quote, 860)
    # A shared team name can identify multiple accounts. The compact value
    # shows the name, but the keyboard-accessible list must expose the full ID.
    options = open_el_select(page, team)
    search = team.get_by_role('combobox')
    search.fill(DEMO_TEAM)
    item = options.locator('.zw-opt-row').filter(has_text=DEMO_TEAM).first
    item.wait_for()
    name = 'Acme Engineering' if lang == 'en' else 'Acme 研发中心'
    assert item.locator('.zw-opt-title').inner_text().strip() == name
    assert item.locator('.zw-opt-sub').inner_text().strip() == DEMO_TEAM
    assert check_text_geometry(options)['options']
    item.click()
    options.wait_for(state='hidden')
    assert team.inner_text().strip() == name and not clipped_labels(team)
    search.press('ArrowDown')
    prepare_measurement(options, opening=True)
    selected = options.locator('[aria-selected=true] .zw-opt-sub')
    assert selected.inner_text().strip() == DEMO_TEAM
    search.press('Escape')
    options.wait_for(state='hidden')
    check_alignment(quote, require=['topLabels', 'primaryInputs', 'rows', 'selected'])
    check_dialog_interactive_poppers(page, quote)
    page.keyboard.press('Escape')
    quote.wait_for(state='hidden')


def change_site_preset(page, select, label, *, cancel_first=False):
    before = select.inner_text()
    confirm = page.locator('.zw-editor[data-editor-open]:has(#preset-title)')
    select_el_option(page, select, label)
    confirm.wait_for()
    if cancel_first:
        page.keyboard.press('Escape')
        confirm.wait_for(state='hidden')
        assert select.inner_text() == before
        select_el_option(page, select, label)
    confirm.locator('.modal-footer .btn-primary').click()
    confirm.wait_for(state='hidden')
    assert label in select.inner_text()


def check_field_text(fields):
    fields.first.wait_for()
    clipped = [text for field in fields.all() for text in clipped_labels(field)]
    assert not clipped, f'Local clipping in selects or placeholders: {clipped}'


def check_portal_expiry(page, dialog, lang):
    expiry = dialog.locator('.expiry-options .el-select')
    preset = expiry.inner_text()
    select_el_option(page, expiry, 'Specific date and time' if lang == 'en' else '指定到期时间')
    field = dialog.locator('.expiry-field .el-date-editor')
    field.wait_for()
    check_dialog_interactive_poppers(page, dialog)
    field.click()
    panel = dialog.locator('.el-picker__popper:visible')
    panel.locator('button.arrow-right').click()
    panel.locator('td.available').get_by_text('15', exact=True).click()
    panel.locator('.el-picker-panel__footer .el-button').last.click()
    panel.wait_for(state='hidden')
    assert field.locator('input').input_value() and not dialog.locator('.expiry-error').count()
    field.hover()
    field.locator('.clear-icon').click()
    assert not field.locator('input').input_value() and dialog.is_visible()
    select_el_option(page, expiry, preset)
    assert not field.count()


def check_budget(dialog):
    row = dialog.locator('.budget-inputs')
    row.wait_for()
    check_alignment(dialog, require=['columns'])
    fields = row.locator('.el-select, input[inputmode=decimal]')
    assert fields.count() == 3, 'Missing budget fields'
    # Native options were visible to clipped_labels all at once. Check both
    # choices on each actual ElSelect, including the unselected translation.
    periods = ('Daily', 'Monthly') if dialog.page.locator('html').get_attribute('lang') == 'en' else ('每日', '每月')
    for field, choices in zip(row.locator('.el-select').all(), (periods, ('CNY', 'USD')), strict=True):
        original = field.inner_text().strip()
        assert original in choices
        alternate = next(option for option in choices if option != original)
        select_el_option(dialog.page, field, alternate)
        assert field.inner_text().strip() == alternate and not clipped_labels(field), alternate
        select_el_option(dialog.page, field, original)
        assert field.inner_text().strip() == original
    clipped = [text for field in fields.all() for text in clipped_labels(field)]
    assert not clipped, f'Clipped budget text: {clipped}'
    assert row.evaluate('e => e.scrollWidth <= e.clientWidth'), 'Budget overflows'


def check_donut(page):
    # A label below the centre has less space than the diameter. Test its farthest corner.
    gap = page.locator('.dn-center span').evaluate("""label => {
        const circle = label.closest('.dn-box').querySelector('circle')
        const radius = circle.r.baseVal.value - parseFloat(getComputedStyle(circle).strokeWidth) / 2
        const {x, y, width, height} = circle.getBoundingClientRect()
        const box = label.getBoundingClientRect()
        const dx = Math.max(x + width/2 - box.left, box.right - x - width/2)
        const dy = Math.max(y + height/2 - box.top, box.bottom - y - height/2)
        return radius - Math.hypot(dx, dy)
    }""")
    assert gap >= 0, f'Donut label overlaps the ring by {-gap:.1f}px'


def check_grants(dialog, lang):
    search = dialog.locator('.member-search-input input')
    clipped = clipped_labels(search)
    save = dialog.get_by_role('button', name='Save grants' if lang == 'en' else '保存授权', exact=True)
    lines = save.locator('span').evaluate("""label => {
        // Element Plus puts the SVG and text inside the same span. Count
        // text fragments only and check the icon against the actual text.
        const node = [...label.childNodes].find(child => child.nodeType === Node.TEXT_NODE && child.textContent.trim())
        const range = document.createRange()
        range.selectNodeContents(node)
        const icon = label.querySelector('svg').getBoundingClientRect()
        const text = range.getBoundingClientRect()
        if (icon.right > text.left || Math.abs((icon.top + icon.bottom - text.top - text.bottom) / 2) > 2)
            throw Error('Misaligned grant action icon')
        return range.getClientRects().length
    }""")
    assert not clipped and lines == 1, f'Clipped member search: {clipped}, save button lines: {lines}'


def check_bill_scope(page, lang):
    assert not page.locator('.billing-ops-tabs, .billing-sub-tabs, main .tabs, main .task-links').count()
    tabs = page.get_by_role('radiogroup', name='Bill scope' if lang == 'en' else '账单范围')
    tabs.wait_for()
    layout = tabs.evaluate("""bar => {
        const btns = [...bar.querySelectorAll('.el-segmented__item')]
        const main = document.querySelector('main')
        const mainW = main ? main.getBoundingClientRect().width : innerWidth
        const barW = bar.getBoundingClientRect().width
        return {
            count: btns.length,
            rows: new Set(btns.map(t => t.offsetTop)).size,
            overflow: bar.scrollWidth - bar.clientWidth,
            ratio: mainW ? barW / mainW : 1,
            labels: btns.map(t => t.innerText.trim()),
        }
    }""")
    assert [layout['count'], layout['rows'], layout['overflow']] == [2, 1, 0], f'Bill scope count, rows and overflow: {layout}'
    assert layout['ratio'] <= 0.60, f'Billing sub-tabs stretched too wide ({layout["ratio"]:.2%} of <main>): {layout}'
    expected = ('All', 'Needs review') if lang == 'en' else ('全部', '仅看待核异常')
    assert all(label.startswith(prefix) for label, prefix in zip(layout['labels'], expected)), (
        f'Unexpected bill scope labels: {layout["labels"]}'
    )
    return tabs.locator('.el-segmented__item')


def check_quick_start(page):
    panel = page.locator('.first-request-panel')
    head = panel.locator(':scope > .el-collapse-item > .el-collapse-item__header')
    assert panel.count() == 1 and page.locator('.example-model').count() == page.locator('#guide-model').count() == 1
    sample = panel.locator('.sample pre')
    assert head.get_attribute('aria-expanded') == 'true' and sample.is_visible(), 'The code should be visible on first visit'
    check_alignment(panel, require=['rows'])
    guide = panel.locator('.quickstart-guide')
    assert guide.count() == 2 and guide.first.locator('.guide-value').inner_text() in sample.inner_text()
    assert guide.last.locator('.sample pre').is_visible() and 'X-Business-Id' not in sample.inner_text()
    head.click()
    sample.wait_for(state='hidden')
    assert head.get_attribute('aria-expanded') == 'false' and not panel.locator('.example-model').is_visible()
    head.click()
    sample.wait_for()
    assert head.get_attribute('aria-expanded') == 'true' and 'deepseek-flash' in sample.inner_text()
    assert sample.inner_text().rstrip().endswith("}'")
    assert sample.evaluate("pre => pre.scrollHeight <= pre.clientHeight + 1"), 'Default curl sample is cut off'
    tools = page.locator('.example-tools')
    rows = tools.evaluate("""bar => {
        const center = el => el.getBoundingClientRect().top + el.offsetHeight / 2
        const actions = [...bar.querySelectorAll('.btn')]
        const choices = [...bar.querySelectorAll('.example-model, .tabs')]
        return { actions: actions.map(center), choices: choices.map(center),
                 overflow: [bar, ...actions, ...choices].some(el => el.scrollWidth > el.clientWidth + 1) }
    }""")
    assert len(rows['actions']) == len(rows['choices']) == 2 and not rows['overflow'], rows
    positions = rows['actions']
    if page.viewport_size['width'] >= 1280:
        positions += rows['choices']
    assert max(positions) - min(positions) <= 1, f'Quick start controls split across rows: {positions}'
    tools.locator('.example-actions button').last.click()
    drawer = page.locator('.client-drawer[data-editor-open]')
    assert drawer.locator('.selected-model').inner_text() == 'deepseek-flash'
    assert 'deepseek-flash' in drawer.locator('pre').first.inner_text()
    with same_dialog(page, drawer):
        check_issue_in_place(page, drawer)
    page.keyboard.press('Escape')
    drawer.wait_for(state='hidden')
    tools.locator('.example-actions button').first.click()
    page.locator('.pg-input-bar textarea').wait_for()
    assert 'deepseek-flash' in page.locator('.el-select:has(#playground-model)').inner_text()
    assert page.locator('.pg-debug .el-collapse-item__header').get_attribute('aria-expanded') == 'false'
    assert not page.locator('.msg-bubble').count()


def check_issue_in_place(page, drawer):
    # Keep the real clipboard untouched. The probe returns only whether the reviewed
    # configuration contained this one-time value. No plaintext leaves the page.
    page.evaluate("""() => {
        window.writes = []
        Object.defineProperty(navigator, 'clipboard', { configurable:true, value: {
            writeText: async text => {
                const secret = document.querySelector('.secret-box code')?.textContent
                window.writes.push(Boolean(secret && text.includes(secret) && text.includes('deepseek-flash')))
            }
        }})
    }""")
    drawer.locator('.clients button').filter(has_text='OpenCode').first.click()
    create = drawer.locator('.key-choice button.btn-soft')
    create.click()
    assert 'deepseek-flash' in drawer.locator('.target-line').inner_text()
    page.keyboard.press('Escape')
    create.wait_for()
    assert create.evaluate('el => document.activeElement === el')
    create.click()
    drawer.locator('#new-key-name').fill('temporary client')
    drawer.locator('.modal-footer [type=submit]').click()
    drawer.locator('.issued-result .secret-box').wait_for()
    approve = drawer.locator('.confirm-config').get_by_role('checkbox')
    copy = drawer.locator('.issued-setup .btn-soft')
    drawer.locator('.confirm-config').wait_for()
    assert not approve.is_checked() and copy.is_disabled()
    assert page.evaluate('window.writes') == []
    marked(drawer.locator('.modal-footer .btn-primary'), 'Copy and try' if page.locator('html').get_attribute('lang') == 'en' else '复制并去试调')
    drawer.locator('.confirm-config').click()
    assert approve.is_checked() and copy.is_enabled()
    copy.click()
    assert page.evaluate('window.writes') == [True]
    assert not approve.is_checked() and copy.is_disabled()
    drawer.locator('.issued-setup [role=status][tabindex="-1"]').wait_for()
    assert drawer.evaluate('el => el.contains(document.activeElement)')
    back_label = 'Back to setup' if page.locator('html').get_attribute('lang') == 'en' else '返回接入配置'
    drawer.get_by_role('button', name=back_label, exact=True).click()
    drawer.locator('.issue-confirm').wait_for()
    page.keyboard.press('Escape')
    assert drawer.locator('.issued-result .secret-box').is_visible()
    drawer.get_by_role('button', name=back_label, exact=True).click()
    drawer.locator('.issue-confirm .btn-primary').click()
    drawer.locator('.setup-panel:visible pre').first.wait_for()
    assert not drawer.locator('.secret-box').count()
    blocks = drawer.locator('pre').all_inner_texts()
    assert '<YOUR_API_KEY>' in blocks[0]
    assert 'deepseek-flash' in blocks[1] and '{env:ZOOWAY_API_KEY}' in blocks[1]
    assert page.evaluate('window.writes') == [True]


def check_panel(panel, section):
    assert panel.count() == 1 and panel.is_visible(), section
    prepare_measurement(panel)
    check_delivery_step(panel, section)
    assert panel.evaluate("""(el, section) => {
        const area = el.closest('.quick-delivery')
        if (area.querySelectorAll(':is(dialog[open],.zw-editor[data-editor-open])').length || document.querySelectorAll(':is(dialog[open],.zw-editor[data-editor-open])').length !== 1) return false
        const availability = area.querySelector('.availability')
        const beforeScope = el.compareDocumentPosition(availability) & Node.DOCUMENT_POSITION_FOLLOWING
        const setup = ['specs', 'purchase', 'sale', 'diagnostic', 'probe'].includes(section)
        if (Boolean(beforeScope) !== setup) return false
        if (setup) {
            const trigger = area.querySelector(`.probe-setup [aria-controls="${el.id}"][aria-expanded="true"]`)
            const row = section === 'probe' ? trigger?.closest('.probe-setup') : trigger?.closest('.pending-bar')
            if (!row || row !== el.previousElementSibling) return false
        }
        const body = el.closest('.modal-body')
        const visible = el.getBoundingClientRect()
        const frame = body.getBoundingClientRect()
        const bottom = area.querySelector(':scope > .actions').getBoundingClientRect().top
        const scroll = node => node.clientHeight > 0 && node.scrollHeight > node.clientHeight + 1 &&
            ['auto','scroll'].includes(getComputedStyle(node).overflowY)
        return visible.top < Math.min(bottom, frame.bottom) && visible.bottom > frame.top &&
            !(scroll(body) && [el, ...el.querySelectorAll('section, form, div')].some(scroll))
    }""", section), 'Misplaced, hidden or nested panel: ' + section


def delivery_demo(page, action='read'):
    # Edit only the in-memory Demo in this isolated tab. No debug globals in either bundle.
    return page.evaluate("""async action => {
        for (const record of performance.getEntriesByType('resource')) {
            if (!record.name.endsWith('.js')) continue
            const entry = Object.values(await import(record.name)).find(value => value?.demo?.teams && value?.demo?.pricing)
            if (!entry) continue
            const demo = entry.demo
            const name = 'deepseek-v4-pro'
            const team = demo.teams.find(t => t.diagnostic)
            const publication = demo.publications.find(m => m.publicModel === name)
            if (action === 'deny') team.deniedModels = [name]
            if (action === 'prepare') {
                team.deniedModels = []
                team.wallet.available = '0'
                demo.models.find(m => m.id === name).contextWindow = 0
                demo.pricing.endpoints = demo.pricing.endpoints.filter(r => r.endpoint_id !== 'ds-pro' || r.purpose !== 'PURCHASE')
                demo.pricing.models = demo.pricing.models.filter(r => r.public_model !== name)
            }
            const customer = demo.teams.find(t => t.name === 'Recovery studio')
            return { diagnostic: team.id, hidden: team.deniedModels.includes(name), granted: team.models.includes(name),
                open: !!publication.openToAllTeams, probe: demo.endpointProbes['ds-pro'].requestId,
                customer: customer?.id, internal: !!customer?.internalUse, billing: customer?.billingMode,
                trials: demo.trials?.length || 0 }
        }
        throw Error('Missing demo session')
    }""", action)


def check_preparation(page, lang, internal=False):
    connect = page.locator('.page-head [data-guide="connect"]')
    connect.wait_for()
    excluded = delivery_demo(page, 'deny')
    english = lang == 'en'
    connect.click()
    wizard = page.locator(':is(dialog[open],.zw-editor[data-editor-open]).quick-dialog')
    with same_dialog(page, wizard):
        # The dashboard check selected an endpoint. Pick another supplier without
        # discarding the guide's target or reaching through Vue internals.
        change = wizard.get_by_role('button', name='Providers' if english else '供应商列表', exact=True)
        change.or_(wizard.locator('.provider-option')).first.wait_for()
        if change.is_visible():
            change.click()
        wizard.locator('.provider-option').first.wait_for()
        check_dialog_geometry(wizard)
        wizard.locator('.provider-option').filter(has_text='deepseek-official').click()
        wizard.locator('.quick-options button').filter(has_text='ds-pro').first.click()
        wizard.locator('.quick-connect .summary').filter(has_text='ds-pro').wait_for()
        wizard.locator('.actions .el-button--primary').click()
        delivery = wizard.locator('.quick-delivery')
        panel = delivery.locator('.delivery-panel:visible')
        if internal:
            assert not delivery.locator('.probe-setup').count()
            delivery.locator('[data-action=show-checkup]').click()
        trial = 'Open test console' if english else '去试调'
        blocked = 'Manage diagnostic team' if english else '管理诊断团队'
        link = delivery.get_by_role('link', name=blocked, exact=True)
        link.wait_for()
        marked(link, blocked, 'accounts', teamId=excluded['diagnostic'])
        assert delivery.get_by_role('button', name=trial, exact=True).is_disabled()
        assert delivery.locator('.probe-setup button.disclosure').is_disabled()
        assert not delivery.locator('[data-prepare=diagnostic]').count()
        assert delivery_demo(page) == excluded
        delivery.locator(':scope > .actions button').first.click()
        wizard.locator('.quick-connect .summary').filter(has_text='ds-pro').wait_for()
        # Restore implicit diagnostic access without writing an individual grant.
        restored = delivery_demo(page, 'prepare')
        assert not restored['hidden'] and not restored['granted']
        wizard.locator('.actions .el-button--primary').click()
        if internal:
            delivery.locator('[data-action=show-checkup]').click()
        create = 'Create internal department' if english else '创建内部部门'
        if not internal:
            create = 'New team' if english else '新建团队'
        new = delivery.get_by_role('button', name=create, exact=True)
        specs = delivery.locator('.probe-setup [data-prepare=specs]')
        specs.click()
        panel.locator('.prepare-limits:visible').wait_for()
        check_panel(panel, 'specs')
        new.click()
        team_name = panel.locator('input[maxlength="120"]')
        team_name.fill('keep draft')
        check_panel(panel, 'team')
        assert panel.locator('form .el-segmented:visible').count() == (0 if internal else 1)
        delivery.locator('[data-prepare=purchase]').click()
        panel.locator('.pricing-preparation:visible').wait_for()
        check_panel(panel, 'purchase')
        assert not team_name.is_visible()
        pricing = 'Open full pricing' if english else '打开完整定价'
        marked(panel.get_by_role('link', name=pricing), pricing, 'pricing', tab='endpoints', endpointId='ds-pro')
        # Exercise the actual options row. A correct field order alone doesn't
        # catch a CSS reorder or an insertion that pushes the trigger down.
        more = panel.locator('.rate-options .el-collapse-item__header')
        create_price = panel.locator('.el-select:has(#preparation-card) + button')
        more.or_(create_price).first.wait_for()
        if create_price.is_visible():
            create_price.click()
        more.click()
        panel.locator('.rate-options[data-open="true"] .form-grid').wait_for()
        issues = page.evaluate('window.__taskTrace.issues()')
        assert not issues, issues
        more.click()
        panel.locator('.rate-options .form-grid').wait_for(state='hidden')
        delivery.locator('[data-prepare=diagnostic]').click()
        panel.locator('.diagnostic-setup:visible').wait_for()
        check_panel(panel, 'diagnostic')
        assert delivery.get_by_role('button', name=trial, exact=True).is_enabled()
        new.click()
        assert team_name.input_value() == 'keep draft'
        team_name.fill('')
        page.keyboard.press('Escape')
        panel.wait_for(state='hidden')
        assert new.evaluate('el => el === document.activeElement')
        assert 'DeepSeek' in delivery.locator('.path').inner_text()
        assert not delivery.locator(':is(.pricing-preparation,.diagnostic-setup,.prepare-limits):visible').count()
        # Repeated Escape must collapse only the active panel, even from an input.
        for _ in range(2):
            new.click()
            team_name.fill('')
            page.keyboard.press('Escape')
            panel.wait_for(state='hidden')
            assert new.evaluate('el => el === document.activeElement')
        new.click()
        team_name.fill('Recovery studio')
        panel.locator('form [type=submit]:visible').click()
        panel.wait_for(state='hidden')
        grant = delivery.get_by_role('button', name='Grant team access' if english else '给团队授权', exact=True)
        grant.click()
        panel.locator('.grant-controls:visible').wait_for()
        check_panel(panel, 'grant')
        page.keyboard.press('Escape')
        panel.wait_for(state='hidden')
        created = delivery_demo(page)
        team_id = created['customer']
        assert team_id and created['internal'] == internal
        assert created['billing'] == ('POSTPAID' if internal else 'PREPAID')
        labels = ['Manage team', 'Manage team funds'] if english else ['管理团队', '管理团队资金']
        marked(delivery.get_by_role('link', name=labels[0], exact=True), labels[0], 'accounts',
               teamId=team_id, model='deepseek-v4-pro', tab='members')
        funds = delivery.get_by_role('link', name=labels[1], exact=True)
        if internal:
            assert not funds.count(), 'Internal departments must not have a wallet action'
        else:
            marked(funds, labels[1], 'accounts', teamId=team_id, model='deepseek-v4-pro', tab='wallet')
    leave_for(delivery.get_by_role('button', name=trial), trial, 'playground',
              {'endpointId': 'ds-pro', 'model': 'deepseek-v4-pro', 'protocol': 'openai-chat'})
    wizard.wait_for(state='hidden')


def check_delivery_scope(page, delivery):
    original = delivery_demo(page)
    assert not original['open'] and not original['hidden'] and not original['granted']
    option = delivery.locator('.scope-options button')
    assert option.first.get_attribute('aria-pressed') == 'true'
    for target, value in [(option.last, True), (option.first, False)]:
        target.click()
        if value:
            confirm = delivery.locator('[data-action=confirm-all-teams]')
            confirm.wait_for()
            assert delivery_demo(page) == original and option.first.get_attribute('aria-pressed') == 'true'
            page.keyboard.press('Escape')
            confirm.wait_for(state='hidden')
            assert delivery_demo(page) == original and option.first.is_visible()
            target.click()
            confirm.click()
            confirm.wait_for(state='hidden')
        delivery.locator('[aria-busy=false].probe-setup').wait_for()
        assert delivery_demo(page) == dict(original, open=value)
        assert target.get_attribute('aria-pressed') == 'true'
        assert delivery.locator('.scope-warn').count() == (1 if value else 0)


def check_internal_menu(page):
    items = page.locator('.rail-nav .rail-item')
    items.nth(10).wait_for()
    assert items.count() == 11, items.all_inner_texts()
    assert page.locator('.rail-group-title').count() == 5
    assert not page.locator('#rail-group-commercial_extra, #rail-group-billing_commerce, #rail-group-pricing').count()
    for group, count in [('monitor', 1), ('cost_center', 2), ('model_access', 4), ('accounts', 2), ('system_settings', 1)]:
        assert page.locator(f'#rail-group-{group} .rail-item').count() == count, group
    assert items.last.inner_text().strip() in ('扩展能力', 'Extensions')


def check_first_model(page):
    form = page.locator('.first-model[aria-busy=false]')
    kimi_card = form.locator('.provider-card').filter(has_text='Kimi').first
    kimi_card.wait_for()
    assert not page.locator('#ops-rail, .kpi-grid, .guide-strip, .scenario, #first-provider-key').count()
    kimi_card.click()
    choice = form.locator('.model-suggestions button').filter(has_text='kimi-k3.1-pro').first
    choice.wait_for()
    choice.click()
    assert form.locator('#first-model-name').input_value() == 'kimi-k3.1-pro'
    # Optional test connection succeeds cleanly without a scary cost warning tag.
    form.locator('.fm-footer-left .tooltip-wrap button').click()
    form.locator('.trial-result .trial-reply').wait_for()
    assert form.locator('.trial-result .trial-reply').inner_text().strip()
    assert not form.locator('.trial-result .el-tag--warning').count()
    form.locator('.fm-next').click()
    options = page.locator('.choices.welcome')
    options.wait_for()
    choices = options.locator('[name=site-preset]').evaluate_all('items => items.map(item => item.value)')
    assert sorted(choices) == ['b2b', 'b2c', 'internal'], choices
    options.locator('label:has(input[value=internal])').click()
    page.locator('.scenario footer .el-button--primary').click()
    page.locator('.kpi-grid.internal').wait_for()
    page.locator('.recent-trial').filter(has_text='kimi-k3.1-pro').wait_for()
    assert not page.locator('.kpi-card.money, .guide-strip, .readiness').count()
    check_internal_menu(page)
    page.locator('.rail-item').last.click()
    rows = page.locator('.package-row')
    rows.first.wait_for()
    assert rows.count() == 5
    assert not page.locator('.arrange-links[data-open="true"]').count()
    for row in rows.all():
        toggle = row.get_by_role('switch')
        assert toggle.get_attribute('aria-checked') == 'false'
        row.locator('.el-switch__core').click()
        assert toggle.get_attribute('aria-checked') == 'true'
        row.locator('.el-switch__core').click()
        row.locator('.package-note').wait_for()
        assert toggle.get_attribute('aria-checked') == 'false'
    check_internal_menu(page)
    # Exercise advanced routing and price controls in the subsequent preparation scenario.
    for key in ('routing', 'contracts'):
        page.locator(f'[data-package="{key}"] .el-switch__core').click()
    page.locator('.arrange-links .el-collapse-item__header').click()
    page.locator('.arrange-links button[data-pin]').first.wait_for()
    page.locator('.arrange-links .el-collapse-item__header').click()


def check_skipped_trial(page, lang, preset):
    english = lang == 'en'
    form = page.locator('.first-model[aria-busy=false]')
    form.locator('.provider-card').filter(has_text='dashscope.aliyuncs.com').click()
    form.locator('.model-suggestions button').filter(has_text='qwen4-max').first.click()
    assert form.locator('#first-model-name').input_value() == 'qwen4-max'
    form.locator('.fm-next').click()
    page.locator(f'.choices.welcome label:has(input[value={preset}])').click()
    page.locator('.scenario footer .el-button--primary').click()
    summary = page.locator('.recent-trial')
    summary.filter(has_text='qwen4-max').wait_for()
    assert ('Selected' if english else '已选择') in summary.inner_text() and 'bailian-beijing' in summary.inner_text()
    summary.locator('[data-guide=connect]').click()
    wizard = page.locator(':is(dialog[open],.zw-editor[data-editor-open]).quick-dialog')
    delivery = wizard.locator('.quick-delivery')
    delivery.locator('[data-action=show-checkup]').wait_for()
    assert not delivery.locator('.probe-setup').count() and not delivery_demo(page)['trials']
    assert 'qwen4-max' in delivery.inner_text()
    if preset == 'internal':
        page.context.grant_permissions(['clipboard-read', 'clipboard-write'])
        with same_dialog(page, wizard):
            check_employee(page, delivery, english)
        page.keyboard.press('Escape')
        wizard.wait_for(state='hidden')
        summary.locator('[data-guide=connect]').click()
        delivery.locator('.delivery-team .picker-trigger').filter(has_text='Example dept').wait_for()
        page.keyboard.press('Escape')
        wizard.wait_for(state='hidden')
        return
    checks = delivery.locator('.readiness')
    proof = checks.locator('.first-paid')
    proof.get_by_text('Unconfirmed' if english else '未确认', exact=True).wait_for()
    titles = checks.locator('.items strong').all_inner_texts()
    assert titles[:2] == (['Personal wallet pricing', 'Signup models'] if english else ['个人钱包报价', '注册默认模型'])
    assert titles[2:] == (['New user pricing check', 'Online top-up', 'Signup & sign-in'] if english else
                           ['新用户实际试算', '在线充值', '注册与登录']), titles
    checks.locator('.hint button').click()
    checks.locator('.summary').click()
    proof.wait_for(state='hidden')
    checks.locator('.summary').click()
    proof.wait_for()
    checks.get_by_role('button', name='Default grants' if english else '默认授权', exact=True).click()
    search = page.locator('.defaults-filter input')
    assert search.input_value() == 'qwen4-max'
    checkbox = page.locator('.defaults-choice').filter(has_text='qwen4-max')
    assert not checkbox.locator('input').is_checked()
    checkbox.click()
    save = page.get_by_role('button', name='Save selection' if english else '保存选择', exact=True)
    save.click()
    assert save.is_disabled() and checkbox.locator('input').is_checked()
    assert not delivery_demo(page)['trials']


def check_employee(page, delivery, english):
    team = delivery.locator('.delivery-team')
    panel = delivery.locator('#delivery-team')
    def button(root, en, zh):
        return root.get_by_role('button', name=en if english else zh, exact=True)

    button(team, 'Create internal department', '创建内部部门').click()
    panel.locator('input[maxlength="120"]').fill('Example dept')
    panel.locator('form button[type=submit]').click()
    button(team, 'Grant team access', '给团队授权').click()
    panel.locator('.grant-controls button').first.click()
    instructions = button(team, 'Member instructions', '成员接入说明')
    instructions.wait_for()
    button(team, 'Add member', '添加成员').click()
    add = button(panel, 'Create employee account', '新建员工账号')
    add.click()
    form = panel.locator('.new-portal-user')
    form.locator('input').first.fill('discard')
    page.keyboard.press('Escape')
    form.wait_for(state='hidden')
    assert panel.is_visible() and add.evaluate('el => el === document.activeElement')
    add.click()
    assert form.locator('input').first.input_value() == ''
    form.locator('input').first.fill('example-employee')
    form.locator('input[type=password]').fill(secrets.token_urlsafe(24))
    form.locator('button[type=submit]').click()
    form.wait_for(state='hidden')
    panel.locator('.picker-trigger').filter(has_text='example-employee').wait_for()
    assert not panel.locator('.el-tag').filter(has_text='example-employee').count()
    button(panel, 'Add member', '添加成员').click()
    panel.get_by_text('Member added.' if english else '成员已加入团队', exact=True).wait_for()
    page.keyboard.press('Escape')
    panel.wait_for(state='hidden')
    instructions.click()
    text = panel.locator('.instructions').inner_text()
    assert 'Example dept' in text and 'qwen4-max' in text and ('department' if english else '部门') in text
    button(team, 'Copy instructions', '复制说明').click()
    team.get_by_text('Copied' if english else '已复制', exact=True).wait_for()
    assert page.evaluate('navigator.clipboard.readText()') == text
    page.keyboard.press('Escape')
    panel.wait_for(state='hidden')


def check_operator_guide(page):
    page.locator('.first-connection .page-head button').click()
    guide = page.locator('.guide-strip')
    guide.locator('[data-guide=connect]').wait_for()
    guide.locator('[data-guide=connect]').click()
    wizard = page.locator(':is(dialog[open],.zw-editor[data-editor-open]).quick-dialog')
    with same_dialog(page, wizard):
        wizard.locator('.provider-option').filter(has_text='deepseek-official').click()
        wizard.locator('.quick-options button').filter(has_text='ds-pro').first.click()
        wizard.locator('.quick-connect .summary').filter(has_text='ds-pro').wait_for()
        assert not wizard.locator('#quick-key, #quick-new-id').count()
        wizard.locator('.actions .el-button--primary').click()
        delivery = wizard.locator('.quick-delivery')
        delivery.locator('.step strong').filter(has_text='deepseek-v4-pro').first.wait_for()
        assert 'DeepSeek' in delivery.locator('.path').inner_text()
        assert delivery.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        assert wizard.locator('.modal-header button').is_enabled()
        assert not delivery.locator('#delivery-name').count()
        picker = delivery.locator('.probe-setup .el-select')
        assert picker.locator('.el-select__placeholder').inner_text().strip() == 'openai-chat'
        listbox = open_el_select(page, picker)
        assert listbox.locator('.el-select-dropdown__item').all_inner_texts() == ['openai-chat', 'openai-responses', 'anthropic-messages']
        picker.locator('.el-select__wrapper').click()
        listbox.wait_for(state='hidden')
        preview = delivery.locator('.probe-setup button[aria-expanded]:not([data-prepare])')
        preview.click()
        delivery.locator('.confirmation').wait_for()
        check_panel(delivery.locator('.delivery-panel:visible'), 'probe')
        page.keyboard.press('Escape')
        delivery.locator('.confirmation').wait_for(state='hidden')
        assert preview.evaluate('el => el === document.activeElement')
        assert preview.get_attribute('aria-expanded') == 'false'
        assert not preview.evaluate("el => el.classList.contains('btn-primary')")
        select_el_option(page, picker, 'openai-responses')
        preview.click()
        delivery.locator('.confirmation').filter(has_text='openai-responses').wait_for()
        select_el_option(page, picker, 'openai-chat')
        delivery.locator('.confirmation').wait_for(state='hidden')
        check_delivery_scope(page, delivery)
    page.keyboard.press('Escape')
    wizard.wait_for(state='detached')
    toggle = guide.locator('[data-guide=target]')
    assert toggle.get_attribute('aria-expanded') == 'false' and not guide.locator('[data-field]').count()
    toggle.click()
    assert guide.locator('[data-field]').count() == 5
    english = page.locator('html').get_attribute('lang') == 'en'
    select_el_option(page, guide.locator('.scope-select'), 'Business customers (B2B)' if english else '企业供货（B2B）')

    def choose(field, term):
        guide.locator(f'[data-field="{field}"] .picker-trigger').click()
        panel = page.locator('.picker-panel:popover-open')
        panel.get_by_role('combobox').fill(term)
        panel.get_by_role('option').filter(has_text=term).first.click()
        panel.wait_for(state='hidden')

    choose('modelId', 'deepseek-v4-pro')
    choose('publicModel', 'deepseek-v4-pro')
    choose('endpointId', 'ds-pro')
    choose('teamId', '3f6a82d1-9c44-4c9a-9f11-2a0e18a00101')
    guide.locator('[data-step=usage][data-status=done]').wait_for()
    assert guide.locator('[data-step=probe]').get_attribute('data-status') == 'done'
    toggle.click()
    summary = guide.locator('[data-guide=summary]')
    assert toggle.inner_text().strip() in ('查看进度', 'View progress')
    assert 'openai-chat' in summary.inner_text() and not guide.locator('[data-field]').count()
    assert summary.evaluate('e => new Set([...e.children].map(item => item.offsetTop)).size === 1')
    line, action = summary.bounding_box(), toggle.bounding_box()
    assert line['x'] + line['width'] <= action['x']
    assert abs(line['y'] + line['height'] / 2 - action['y'] - action['height'] / 2) <= 1
    toggle.click()
    choose('endpointId', 'bl-deepseek-v4-pro-0813')
    guide.locator('.guide-body[aria-busy=false]').wait_for()
    for step in ('probe', 'usage'):
        assert guide.locator(f'[data-step="{step}"]').get_attribute('data-status') != 'done'
    # The same wizard entered from the header must reuse the guide dialog and open expanded on the 4-step roadmap.
    assert not page.locator('#operator-guide').count()
    sidebar(page, '模型发布', 'Model publishing')
    preset = page.locator('.rail-preset-select')
    change_site_preset(page, preset, 'Internal platform' if english else '企业内部自建', cancel_first=True)
    page.locator('main .next-step .link-btn').click()
    help_dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open]).guide-dialog')
    with same_dialog(page, help_dialog):
        help_dialog.locator('.modal-body').wait_for()
        help_dialog.locator('[data-guide=journey]').wait_for()
        assert help_dialog.locator('[data-guide=target]').count() == 0
        assert help_dialog.locator('[data-field]').count() == 0
        assert help_dialog.locator('[data-guide=audit-toggle]').count() == 0
        check_dialog_tier(help_dialog, 860)
        check_dialog_geometry(help_dialog)
        shortcut = help_dialog.locator('[data-guide=connect]')
        shortcut.click()
        help_dialog.locator('.quick-connect').wait_for()
        page.keyboard.press('Escape')
        shortcut.wait_for()
        page.wait_for_function("() => document.activeElement.matches(':is(dialog[open],.zw-editor[data-editor-open]) [data-guide=connect]')")
    page.keyboard.press('Escape')
    help_dialog.wait_for(state='hidden')


def check_model_units(page, editor):
    field = editor.locator('.token-limit').first
    value = field.locator('.el-input__inner')
    units = field.locator('.el-select')
    value.fill('128001')
    menu = open_el_select(page, units)
    option = menu.locator('[role=option]').filter(has_text='K Token')
    assert '1024' in option.inner_text()
    option.click()
    menu.wait_for(state='hidden')
    assert value.input_value() == '125.0009765625'
    value.fill('0.1')
    field.get_by_role('alert').wait_for()
    assert units.locator('.el-select__wrapper').evaluate("el => el.classList.contains('is-disabled')")
    value.fill('125.0009765625')
    select_el_option(page, units, 'Token')
    assert value.input_value() == '128001'
    assert not field.get_by_role('alert').count()
    other = editor.locator('.token-limit').last
    other.locator('.el-input__inner').fill('384')
    open_el_select(page, other.locator('.el-select')).locator('[role=option]').filter(has_text='K Token').click()
    other.locator('.el-input__inner').fill('384')
    select_el_option(page, other.locator('.el-select'), 'Token')
    assert other.locator('.el-input__inner').input_value() == '393216'

    editor.locator('[data-advanced="model"] .el-collapse-item__header').first.click()
    license_input = editor.locator('#model-license')
    license_input.wait_for()
    license_select = editor.locator('.el-select:has(#model-license)')
    options = open_el_select(page, license_select)
    choices = options.get_by_role('option')
    assert choices.count() == 5
    choices.filter(has_text='Apache-2.0').click()
    options.wait_for(state='hidden')
    assert 'Apache-2.0' in license_select.inner_text()
    license_select.hover()
    license_select.locator('.el-select__clear').click()
    license_input.click()
    license_input.fill('Custom-1')
    license_input.press('Enter')
    options.wait_for(state='hidden')
    assert 'Custom-1' in license_select.inner_text()
    check_alignment(editor, require=['columns', 'rows'])


def check_row_confirmation(page):
    rows = page.locator('main tbody tr:visible')
    row = rows.first
    count = rows.count()
    name = row.locator('td').first.inner_text().strip()
    delete = row.locator('button.el-button--danger')
    prompt = page.locator('.el-popconfirm:visible')
    for action in ('Escape', 'cancel', 'confirm'):
        delete.click()
        prepare_measurement(prompt, opening=True)
        assert name and name in prompt.inner_text()
        assert prompt.locator('button').count() == 2
        handle = delete.element_handle()
        page.wait_for_function("""([el, button]) => {
            const r = el.getBoundingClientRect()
            const b = button.getBoundingClientRect()
            const box = el.closest('.el-popper').getBoundingClientRect()
            const actions = button.closest('td').querySelectorAll('button')
            const header = button.closest('.el-table').querySelector('thead')
            if ([header, ...actions].some(item => {
                const t = item.getBoundingClientRect()
                return t.width && t.height && box.left < t.right && t.left < box.right && box.top < t.bottom && t.top < box.bottom
            })) return false
            return r.left >= 0 && r.right <= innerWidth && r.top >= 0 && r.bottom <= innerHeight
                && Math.max(r.left - b.right, b.left - r.right, r.top - b.bottom, b.top - r.bottom) <= 32
                && [...el.querySelectorAll('button')].every(item => {
                    const t = item.getBoundingClientRect()
                    return item.contains(document.elementFromPoint(t.left + t.width / 2, t.top + t.height / 2))
                })
        }""", arg=[prompt.element_handle(), handle])
        if action == 'Escape':
            page.keyboard.press('Escape')
        elif action == 'cancel':
            prompt.locator('button').first.click()
        else:
            prompt.locator('button.el-button--danger').click()
        prompt.wait_for(state='hidden')
        if action == 'confirm':
            rows.filter(has_text=name).first.wait_for(state='hidden')
            assert rows.count() == count - 1
        else:
            assert rows.count() == count and row.locator('td').first.inner_text().strip() == name
            if action == 'Escape':
                assert delete.evaluate('el => el === document.activeElement')


def check_catalog(page, lang):
    actions = page.locator('.catalog-actions')
    # The language switch survives hash navigation. Wait for the lazy view before counting its toolbars.
    actions.first.wait_for()
    assert page.locator('.catalog-tabs').count() == 0, 'Legacy .catalog-tabs must be removed'
    assert actions.count() == 1, 'No tab-specific toolbar'
    entities = [
        ('publications', 'Add Public model' if lang == 'en' else '新增公开模型'),
        ('endpoints', 'Add Connected models' if lang == 'en' else '新增接入模型'),
        ('models', 'Add Model' if lang == 'en' else '新增模型型号'),
        ('providers', 'Add Provider' if lang == 'en' else '新增供应商'),
        ('vendors', 'Add Vendor' if lang == 'en' else '新增模型厂商'),
    ]
    for tab_id, name in entities:
        page.goto(f'https://ui.test/#/catalog?tab={tab_id}')
        actions.get_by_role('button', name=name, exact=True).wait_for()
        assert page.locator('.catalog-tabs').count() == 0, f'Legacy .catalog-tabs appeared on {tab_id}'
        assert actions.count() == 1, f'Expected single toolbar on {tab_id}'
        page.locator('main tbody tr:visible').first.wait_for()
        h1_text = page.locator('main h1').inner_text().strip()
        assert h1_text and not page.locator('main h1 .head-count').count()
        assert not (h1_text.endswith(')') and h1_text.rpartition('(')[2][:-1].isdigit()), h1_text
        check_alignment(page.locator('body'), require=['searches'])
        if tab_id == 'publications':
            code = page.locator('.entity-tag .entity-code').filter(has_text='bl-deepseek-v4-pro-0813').first
            assert code.get_attribute('tabindex') == '0'
            tip = page.locator('.el-popper:visible').filter(has_text=code.inner_text())
            focus_control(code)
            page.keyboard.press('Shift+Tab')
            page.keyboard.press('Tab')
            assert code.evaluate('el => el === document.activeElement && el.matches(":focus-visible")')
            wait_for_tip(tip)
            assert tip.inner_text().strip() == code.inner_text().strip()
            page.keyboard.press('Escape')
            tip.wait_for(state='hidden')
        actions.get_by_role('button', name=name, exact=True).click()
        editor = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
        editor.get_by_role('heading', name=name, exact=True).wait_for()
        check_alignment(editor)
        if tab_id == 'models':
            check_model_units(page, editor)
        if tab_id in ('endpoints', 'providers'):
            assert check_focus_tips(editor), f'No focus hints inspected in {tab_id}'
        page.keyboard.press('Escape')
        page.locator(':is(dialog[open],.zw-editor[data-editor-open])').wait_for(state='hidden')

    # Fully isolated demo vendor table. Closing the prompt must never delete a row.
    check_row_confirmation(page)

    # Channel health: plain-language statuses and zero raw CLOSED / epoch pills.
    page.goto('https://ui.test/#/catalog?tab=health')
    health_table = page.locator('main :is(table.data-table,.zw-table)')
    health_table.locator('tbody tr').first.wait_for()
    assert actions.locator('input, .btn-primary').count() == 0
    healthy_label = 'Healthy' if lang == 'en' else '正常服务'
    health_table.locator('tbody').get_by_text(healthy_label, exact=True).first.wait_for()
    badges = [b.strip() for b in health_table.locator('tbody .el-tag').all_inner_texts()]
    assert healthy_label in badges, f'Missing plain-language healthy status: {badges}'
    assert not any('CLOSED' in b or 'OPEN' in b or 'epoch' in b.lower() for b in badges), (
        f'Raw circuit-breaker state or epoch pill exposed in channel health: {badges}'
    )
    assert 'epoch' not in health_table.locator('thead').inner_text().lower(), 'Raw Epoch header exposed in channel health'

    # Bulk import & Kimi prepaid Batch: zero search inputs or primary action buttons in .catalog-actions.
    page.goto('https://ui.test/#/catalog?tab=import')
    page.locator('.import-fields').wait_for()
    assert actions.locator('input, .btn-primary').count() == 0
    page.goto('https://ui.test/#/catalog?tab=prepaidBatch')
    page.get_by_text('Only prepaid teams using official Kimi' if lang == 'en' else '仅预付团队使用 Kimi 官方').wait_for()
    assert actions.locator('input, .btn-primary').count() == 0


def check_related_creation(page):
    # Only the isolated Demo exercises Save. Never submit the parent publication.
    if 'tab=publications' not in page.url:
        page.goto('https://ui.test/#/catalog?tab=publications')
    page.locator('.catalog-actions .btn-primary').wait_for()
    page.locator('.catalog-actions .btn-primary').click()
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    with same_dialog(page, dialog):
        check_icon_tip(dialog.locator('.catalog-inline-editor .modal-header .btn-icon:visible').last)
        edit_relations(page, dialog)
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def edit_relations(page, dialog):
    lang = page.locator('html').get_attribute('lang')
    pub_adv = dialog.locator('[data-advanced="publication"]')
    pub_adv.wait_for()
    assert pub_adv.get_attribute('data-open') != 'true', 'Publication advanced settings must be collapsed on New Publication'
    draft = dialog.locator('.form-grid input').first
    draft.fill('draft/public-model')
    picker = dialog.locator('.form-grid .picker-trigger').first
    original = picker.inner_text()
    search = dialog.locator('.picker-panel:popover-open [role="combobox"]:focus')
    picker.click()
    search.fill('no-such-option')
    search.press('Enter')
    dialog.locator('.picker-empty').wait_for()
    search.press('Escape')
    assert picker.inner_text() == original and draft.input_value() == 'draft/public-model'

    picker.click()
    search.fill('QWEN 4 Max')
    search.press('Enter')
    assert 'qwen4-max' in picker.inner_text()
    dialog.locator('.candidate-heading .catalog-picker button').click()
    search.fill('BAILIAN')
    search.press('Enter')
    rows = dialog.locator('.ep-order-row')
    assert rows.count() == 1 and 'bl-qwen4-max' in rows.first.inner_text()
    quote = rows.first.locator('.quote-check-wrap .el-checkbox')
    assert not quote.count(), 'Single-candidate quote setting should start collapsed'
    access = dialog.locator('.pub-active-control .el-segmented__item')
    assert 'is-selected' in access.nth(1).get_attribute('class')
    access.first.click()
    consent = dialog.locator('.pub-active-control .el-checkbox:not(.model-badge-choice)')
    consent.click()
    assert consent.get_by_role('checkbox').is_checked()
    draft.fill('draft/changed-model')
    assert not consent.get_by_role('checkbox').is_checked()
    draft.fill('draft/public-model')
    access.nth(1).click()
    assert not consent.count()
    guest = dialog.locator('.el-switch:has(input[id$="-pub-guest"])')
    assert not guest.get_by_role('switch').is_checked()
    guest.click()
    price = guest.locator('xpath=../following-sibling::div[1]').locator('.el-select')
    select_el_option(page, price, 'MIN · Lowest (from ¥xx)' if lang == 'en' else 'MIN · 最低价（前台展示「¥xx 起」）')
    pub_adv.locator('.el-collapse-item__header').click()
    quote.wait_for()
    assert not quote.get_by_role('checkbox').is_checked()
    pub_adv.locator('.el-collapse-item__header').click()
    quote.wait_for(state='hidden')

    dialog.locator('[data-create="models"]').click()
    dialog.locator('#model-display-name').wait_for()
    # Verify progressive disclosure on Models editor.
    assert not dialog.locator('textarea#model-description').is_visible()
    model_adv = dialog.locator('[data-advanced="model"]')
    model_adv.wait_for()
    assert model_adv.get_attribute('data-open') != 'true', 'Model advanced settings must be collapsed by default'
    model_adv.locator('.el-collapse-item__header').click()
    model_adv.locator('textarea#model-description').wait_for()
    model_chips = [c.strip() for c in dialog.locator('.sub-box .chip-toggle').all_inner_texts()]
    expected_mod = 'Text' if lang == 'en' else '文本'
    expected_cap = 'Streaming' if lang == 'en' else '流式输出'
    assert expected_mod in model_chips and expected_cap in model_chips, f'Expected localized modality/capability chips, got {model_chips}'
    assert not any(raw in model_chips for raw in ('tool-calling', 'prompt-caching', 'realtime-websocket')), (
        f'Raw capability codes exposed in Models editor: {model_chips}'
    )
    dialog.locator('#model-display-name').fill('Draft model')
    dialog.locator('[data-create="vendors"]').click()
    dialog.locator('#vendor-name').wait_for()
    page.keyboard.press('Escape')
    assert dialog.locator('#model-display-name').input_value() == 'Draft model'
    dialog.locator('.editor-back').click()
    assert 'qwen4-max' in picker.inner_text()
    dialog.locator('[data-create="endpoints"]').click()
    dialog.locator('[data-create="providers"]').wait_for()
    # Verify progressive disclosure on Endpoints editor: compact protocols + +N expand pill and collapsed advanced section.
    ep_adv = dialog.locator('[data-advanced="endpoint"]')
    ep_adv.wait_for()
    assert not ep_adv.evaluate('el => el.open'), 'Endpoint advanced settings must be collapsed by default'
    proto_chips = dialog.locator('.sub-box .chip-toggle:not(.chip-more)')
    more_pill = dialog.locator('.sub-box .chip-toggle.chip-more')
    more_pill.wait_for()
    compact_count = proto_chips.count()
    assert compact_count <= 5 and more_pill.inner_text().strip().startswith('+'), (
        f'Expected compact protocol chips with +N pill, got count={compact_count}, pill={more_pill.inner_text()!r}'
    )
    more_pill.click()
    assert proto_chips.count() > compact_count, 'Clicking +N pill must expand full protocol list'
    more_pill.click()
    assert proto_chips.count() == compact_count, 'Clicking collapse pill must restore compact protocol list'
    assert 'qwen4-max' in dialog.locator('.picker-trigger:disabled').inner_text()
    assert dialog.locator('.modal-body').evaluate('el => el.scrollWidth <= el.clientWidth')
    dialog.locator('.form-grid input').first.fill('new-endpoint')
    dialog.locator('.modal-footer .btn-primary').click()
    dialog.locator('.candidate-heading').wait_for()
    assert rows.count() == 2 and 'new-endpoint' in rows.last.inner_text()
    check_overrides(page, dialog)
    assert draft.input_value() == 'draft/public-model'


def pick(page, trigger, term):
    trigger.click()
    panel = page.locator('.picker-panel:popover-open')
    search = panel.locator('[role="combobox"]:focus')
    search.fill(term)
    panel.get_by_role('option').filter(has_text=term).first.wait_for()
    prepare_measurement(panel)
    assert panel.evaluate('e => e.getBoundingClientRect().left >= 0 && e.getBoundingClientRect().right <= innerWidth')
    search.press('Enter')
    panel.wait_for(state='hidden')
    assert trigger.evaluate('e => document.activeElement === e'), 'Picker lost keyboard focus'


def check_allowlist(dialog):
    restriction = dialog.locator('[aria-describedby="new-key-scope"], [aria-describedby="edit-key-scope"]')
    if not restriction.locator('input').is_checked():
        restriction.click()
    assert restriction.locator('input').is_checked()
    scope = dialog.locator('.model-allowlist')
    search = scope.locator('input[type="search"]')
    clear = scope.locator('.allowlist-tools button').last
    submit = dialog.locator('button[type="submit"]')
    if clear.is_enabled():
        clear.click()
    assert submit.is_disabled(), 'An empty allowlist would grant access to all models'
    for model in ('deepseek-flash', 'qwen4-max'):
        search.fill(model)
        scope.locator('.allowlist-tools button').first.click()
    search.press('Escape')
    assert not search.input_value() and dialog.is_visible()
    scope.locator('.allowlist-tools .el-checkbox').click()
    assert scope.locator('.allowlist-tools input').is_checked()
    assert scope.locator('.allowlist-models input:checked').count() == 2
    assert submit.is_enabled()
    clear.click()
    assert submit.is_disabled()


def check_copy_model(page, lang):
    page.evaluate("""() => Object.defineProperty(navigator, 'clipboard', {
        value: { writeText: async value => { window.copiedId = value } }
    })""")
    card = page.locator('.model-card').first
    model = card.locator('.mc-id-btn').inner_text().strip()
    card.locator('.mc-open').click()
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    copy = dialog.get_by_role('button', name='Copy model name' if lang == 'en' else '复制模型名', exact=True)
    copy.click()
    done = dialog.locator('.modal-footer').get_by_role('button', name='Copied' if lang == 'en' else '已复制', exact=True)
    done.locator('svg.lucide-check').wait_for()
    assert page.evaluate('window.copiedId') == model
    copy.wait_for()
    with same_dialog(page, dialog):
        issue = dialog.locator('.modal-footer button:has(.lucide-key-round)')
        issue.click()
        dialog.locator('#new-key-name').wait_for()
        assert model in dialog.locator('.target-line').inner_text()
        page.keyboard.press('Escape')
        issue.wait_for()
        assert issue.evaluate('el => document.activeElement === el')
        trial = dialog.locator('.modal-footer button.btn-primary')
        if trial.count():
            marked(trial, 'Playground' if lang == 'en' else '在线体验')
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def open_navigation(page, drawer, workspace):
    trigger = page.locator('header .mobile-only[aria-expanded]:visible').first
    trigger.click()
    deadline = layout_deadline()
    page.wait_for_function("s => document.querySelector(s).contains(document.activeElement)",
                           arg=drawer, timeout=remaining(deadline))
    assert page.locator(workspace).evaluate('el => el.inert')
    assert page.locator('.mobile-scrim:visible').count() == 1
    assert not page.locator(':is(dialog[open],.zw-editor[data-editor-open])').count()
    # Vue hands off focus before the drawer has slid into the viewport.
    check_focus(page, drawer, deadline=deadline)
    return trigger


def pick_portal(page, select, term):
    options = open_el_select(page, select)
    search = select.get_by_role('combobox')
    assert search.evaluate('el => el === document.activeElement')
    search.fill(term)
    choice = options.get_by_role('option').filter(has_text=term).first
    prepare_measurement(choice, opening=True)
    assert choice.evaluate("""el => {
        const box = el.closest('.portal-entity-options.el-popper').getBoundingClientRect()
        const r = el.getBoundingClientRect()
        return box.left >= 0 && box.right <= innerWidth &&
            el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2))
    }"""), 'Search results hidden or clipped'
    search.press('ArrowDown')
    assert search.get_attribute('aria-activedescendant') == choice.get_attribute('id')
    search.press('Enter')
    options.wait_for(state='hidden')
    assert term in select.inner_text()
    assert search.evaluate('el => el === document.activeElement'), 'Portal selector lost keyboard focus'


def check_teams(page):
    trigger = page.locator('.top-team-select')
    if page.viewport_size['width'] < 1200:
        assert not trigger.is_visible(), 'Desktop team selector in mobile header'
        menu = open_navigation(page, '.mobile-drawer', '.portal-main')
        trigger = page.locator('.el-select:has(#mobile-active-team)')
    listbox = open_el_select(page, trigger)
    panel = page.locator('.portal-entity-options.el-popper:visible')
    search = trigger.get_by_role('combobox')
    assert search.evaluate('el => el === document.activeElement')
    search.fill('NO-SUCH-TEAM')
    search.press('Enter')
    panel.locator('.el-select-dropdown__empty').wait_for()
    search.fill('ACME')
    options = listbox.get_by_role('option')
    assert options.count() == 2 and panel.locator('.el-tag').count() == 2
    search.press('Escape')
    panel.wait_for(state='hidden')
    assert search.evaluate('e => e === document.activeElement')
    if page.viewport_size['width'] < 1200:
        assert menu.get_attribute('aria-expanded') == 'true'
        page.keyboard.press('Escape')
        assert menu.evaluate('el => el === document.activeElement && el.ariaExpanded === "false"')


def check_playground(page):
    prompt = page.locator('.pg-input-bar textarea')
    prompt.fill('Keep my draft')
    if page.viewport_size['width'] == 390:
        menu = open_navigation(page, 'aside.sidebar', '.main-col')
        page.keyboard.press('Escape')
        assert menu.evaluate('el => el === document.activeElement && el.ariaExpanded === "false"')
    pick_portal(page, page.locator('.el-select:has(#playground-model)'), 'deepseek-flash')
    advanced = page.locator('.pg-options .el-collapse-item__header')
    advanced.click()
    page.locator('#playground-max-tokens').wait_for()
    advanced.click()
    page.locator('#playground-max-tokens').wait_for(state='hidden')
    page.locator('.pg-debug .el-collapse-item__header').click()
    options = open_el_select(page, page.locator('.el-select:has(#playground-demo-key)'))
    search = page.locator('#playground-demo-key:focus')
    search.press('Escape')
    options.wait_for(state='hidden')
    assert prompt.input_value() == 'Keep my draft'


def check_right_drawer(dialog, width):
    # Wait for the transition, never for the right edge to pass its assertion.
    prepare_measurement(dialog, opening=True)
    assert dialog.evaluate("""(el, width) => {
        const r = el.getBoundingClientRect()
        return el.classList.contains('el-drawer') && Math.abs(r.width - Math.min(width, innerWidth)) <= 2
            && Math.abs(r.right - innerWidth) <= 2
    }""", width), f'Expected a {width}px right-side drawer after teleport'


def check_setup(page, lang):
    row = page.locator('table tbody tr').first
    trigger = row.get_by_role('button', name='Set up' if lang == 'en' else '接入向导', exact=True)
    trigger.click()
    dialog = page.locator('.el-drawer.client-drawer[data-editor-open]')
    check_icon_tip(dialog.locator('.btn-icon:visible').first)
    check_right_drawer(dialog, 640)
    check_dialog_interactive_poppers(page, dialog)
    pick_portal(page, dialog.locator('.field .el-select'), 'deepseek-flash')
    assert 'deepseek-flash' in dialog.locator('pre').first.inner_text()
    check_alignment(dialog, require=['topLabels', 'selected'])
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    assert trigger.evaluate('el => el === document.activeElement'), 'Client setup lost the opening button'


def check_import(page):
    if 'tab=import' not in page.url:
        page.goto('https://ui.test/#/catalog?tab=import')
    fields = page.locator('.import-fields')
    fields.wait_for()
    pick(page, fields.locator('.picker-trigger').first, 'bailian-beijing')
    pick(page, fields.locator('.picker-trigger').last, 'qwen4-max')
    generator = fields.locator('..')
    keys = generator.locator('textarea')
    keys.fill('example-placeholder')
    for kind in ('providers', 'models'):
        add = fields.locator(f'[data-create="{kind}"]')
        add.click()
        page.locator(':is(dialog[open],.zw-editor[data-editor-open]) .modal-footer').wait_for()
        page.keyboard.press('Escape')
        page.locator(':is(dialog[open],.zw-editor[data-editor-open])').wait_for(state='hidden')
        assert add.evaluate('e => document.activeElement === e')
        assert keys.input_value() == 'example-placeholder'
    generator.locator('.btn-soft').click()
    page.locator('.import-report > .el-tag--success').wait_for()
    assert keys.input_value() == 'example-placeholder'
    page.goto('https://ui.test/#/catalog?tab=publications')
    page.locator('main .el-table').wait_for()
    page.goto('https://ui.test/#/catalog?tab=import')
    keys = page.locator('.import-fields').locator('..').locator('textarea')
    keys.wait_for()
    assert keys.input_value() == '', 'Unsaved key retained after leaving the tab'


def check_discovery(page):
    if 'tab=providers' not in page.url:
        page.goto('https://ui.test/#/catalog?tab=providers')
    provider = page.locator('table tbody tr').filter(has_text='bailian-beijing').first
    provider.wait_for()
    provider.locator('button.el-button').first.click()
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    selected = dialog.get_by_role('checkbox', name='qwen4-max', exact=True)
    selected.locator('..').click()
    assert selected.is_checked()
    add = dialog.locator('[data-create="models"]')
    with same_dialog(page, dialog):
        add.click()
        page.locator('#model-display-name').wait_for()
        page.keyboard.press('Escape')
        page.locator('#model-display-name').wait_for(state='hidden')
    assert selected.is_checked() and add.evaluate('e => document.activeElement === e')
    embedding = dialog.get_by_role('checkbox', name='text-embedding-v4', exact=True)
    embedding.locator('..').click()
    assert embedding.is_checked()
    pick(page, dialog.locator('.picker-trigger'), 'deepseek-v4-pro')
    dialog.locator('.modal-footer .btn-primary').click()
    draft = page.locator('textarea[rows="10"]')
    draft.wait_for()
    ids = [row['config']['modelId'] for row in json.loads(draft.input_value())]
    assert ids == ['qwen4-max', 'deepseek-v4-pro'], 'Use the default only for unmatched models'


def check_first_bill(page, lang):
    tip = page.locator('.first-request-tip')
    tip.locator('.guide-skip').click()
    tip.wait_for(state='hidden')
    page.locator('#portal-help').click()
    panel = page.locator('#portal-help-panel:popover-open')
    support = panel.locator('a').last
    support_label = support.inner_text()
    marked(support, 'Contact support' if lang == 'en' else '联系支持')
    assert support.get_attribute('target') == '_blank'
    assert support.locator('svg').get_attribute('aria-label') == ('New window' if lang == 'en' else '新窗口')
    suffix = '' if lang == 'en' else '.zh-CN'
    assert panel.locator('a').evaluate_all('xs => xs.map(x => x.href.split("/").pop())') == [
        f'quickstart-api{suffix}.md#{chapter}' for chapter in ('first-request', 'first-bill', 'support')] + ['support']
    panel.locator('.guide-steps .el-collapse-item__header').click()
    assert panel.locator('.guide-steps li:visible').count() == 3
    panel.locator('.guide-steps .el-collapse-item__header').click()
    panel.locator('.btn-primary').click()
    pick_portal(page, page.locator('.example-model'), 'deepseek-flash')
    # The in-place issuance above added a second eligible Key. Do not silently use either one.
    assert tip.locator('.guide-next').is_disabled()
    key_picker = tip.locator('.key-picker.el-select')
    choices = open_el_select(page, key_picker)
    assert choices.get_by_role('option').count() > 1
    search = key_picker.get_by_role('combobox')
    search.press('ArrowDown')
    after_down = search.get_attribute('aria-activedescendant')
    search.press('ArrowUp')
    assert after_down and search.get_attribute('aria-activedescendant') != after_down
    search.press('Escape')
    choices.wait_for(state='hidden')
    assert tip.locator('.guide-next').is_disabled()
    pick_portal(page, key_picker, 'temporary client')
    tip.locator('.guide-next').click()
    prompt = page.locator('.pg-input-bar textarea')
    prompt.wait_for()
    assert 'deepseek-flash' in page.locator('.el-select:has(#playground-model)').inner_text()
    assert page.locator('.pg-empty .sample-list').is_visible()
    assert page.locator('.pg-send-btn').is_enabled()
    # The Demo handler runs entirely in the page. The fixture rejects every external request.
    prompt.fill('Sample text for local simulation')
    page.locator('.pg-send-btn').click()
    tip.locator('.guide-next').click()
    receipt = page.locator('.linked-receipt')
    usage = receipt.locator('.receipt-usage').inner_text()
    assert all(count in usage for count in ('420', '168', '194'))
    assert '0.0005' in receipt.locator('[role="status"]').inner_text()
    assert 'Sample text' not in receipt.inner_text()
    assert receipt.evaluate('e => e.scrollWidth <= e.clientWidth')
    lookup = page.locator('#bill-request-id')
    lookup.fill('incomplete')
    assert page.locator('.bill-lookup [type=submit]').is_disabled()
    tip.locator('.guide-skip').click()
    page.locator('#portal-help').click()
    panel.locator('button').last.click()
    page.locator('#guide-model').wait_for()
    assert 'requestId' not in page.url
    assert support_label.strip() == ('Contact support' if lang == 'en' else '联系支持'), f'Support link reads {support_label}'


def check_history(page):
    page.locator('#monitor-key-search').fill('no-such-key')
    page.goto('https://ui.test/#/inference')
    page.get_by_role('tab').nth(1).click()
    page.locator('#archive-key-picker').wait_for()
    manual = page.locator('#archive-key-id')
    historical = '00000000-0000-4000-8000-000000000123'
    manual.fill(historical)
    assert manual.input_value() == historical
    page.goto('https://ui.test/#/audit')
    bar = page.locator('.audit-filters')
    actor = bar.locator('.audit-actor')
    search = actor.locator('#audit-actor-picker')
    search.wait_for()
    assert not page.locator('#audit-user-id').count() and actor.get_by_role('combobox').count() == 1
    check_alignment(page.locator('body'), require=['searches'])
    if page.viewport_size['width'] >= 1280:
        assert bar.evaluate('e => new Set([...e.children].map(x => x.offsetTop)).size === 1'), 'Desktop audit filters wrapped'
    rows = page.locator('.audit-table tbody tr')
    target = rows.locator('.audit-target-row').filter(has_text='pool-cs-prod')
    assert target.locator('.el-tag').inner_text() == ('Routing pool' if page.locator('html').get_attribute('lang') == 'en' else '路由池')
    assert target.evaluate("""e => e.querySelector('.audit-ell').getBoundingClientRect().left >
        e.querySelector('.el-tag').getBoundingClientRect().right"""), 'Target ID touches its tag'
    total = rows.count()
    known = rows.locator('td:nth-child(2) .audit-ell').first.inner_text()
    assert has_uuid(known)
    options = open_el_select(page, actor)
    search.fill(known[:8])
    options.get_by_role('option', name=known, exact=True).click()
    assert known in actor.inner_text() and 0 < rows.count() < total
    assert all(known in text for text in rows.locator('td:nth-child(2)').all_inner_texts())
    for value in (historical, 'incomplete'):
        # An out-of-page actor leaves no suggestions. Typing must still work.
        actor.locator('.el-select__wrapper').click()
        search.fill(value)
        options.get_by_role('option', name=value, exact=True).wait_for()
        search.press('Enter')
        assert value in actor.inner_text()
        assert bar.locator('.btn-primary').is_disabled() == (value != historical)
        assert page.locator('#audit-actor-error').is_visible() == (value != historical)
        assert not rows.count(), 'An absent actor must not return other team members’ activity'
    # Resize the real empty table across a line break. Its message must already
    # fit before Element Plus can write its measured width in ResizeObserver.
    empty = page.locator('.audit-table .el-table__empty-block')
    empty.wait_for()
    assert empty.evaluate("""async el => {
        const body = el.closest('.el-table__body-wrapper'), table = el.closest('.el-table')
        const width = table.style.width
        const fits = () => Math.abs(el.offsetWidth - body.clientWidth) <= 1
        async function resize(value) {
            table.style.width = value
            const before = fits()
            await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))
            return before && fits()
        }
        const narrow = await resize('188px') && body.clientWidth <= 188
        const restored = await resize(width)
        return narrow && restored && body.clientWidth > 188
    }"""), 'Empty message changes width during resize delivery'
    actor.hover()
    actor.locator('.el-select__clear').click()
    assert rows.count() == total and not page.locator('#audit-actor-error').count()


def check_portal_settings(page, lang):
    toggles = page.locator('section.team-options .toggle-row .el-switch:visible')
    toggles.first.wait_for()
    assert toggles.count() == 2
    grid = page.locator('.settings-grid')
    if page.viewport_size['width'] >= 840:
        cards = grid.locator(':scope > .card').evaluate_all('nodes => nodes.map(n => n.getBoundingClientRect().height)')
        assert len(cards) == 2 and abs(cards[0] - cards[1]) <= 2, cards
    assert grid.locator('.account-identity dd').count() == 3
    assert not grid.locator('form, .el-collapse').count()
    panel = page.locator('.team-models + .pool-options')
    head = panel.locator('.card-header h2')
    assert head.locator('.el-tag').inner_text() == ('Editable' if lang == 'en' else '可调整')
    assert not panel.locator('.el-collapse-item__header').count()
    check_alignment(panel, require=['tags'])
    names = panel.locator('.pool-head strong')
    names.first.wait_for()
    assert all(name.strip() and not has_uuid(name) for name in names.all_text_contents())
    pool = panel.locator('.pool-card').filter(has_text='customer-support')
    assert pool.locator('thead th').first.inner_text() == ('Candidate upstream model' if lang == 'en' else '候选接入模型')
    weight = pool.locator('tbody tr').first.locator('input').last
    weight.fill('42.5')
    editor = page.locator('.zw-editor[data-editor-open]')
    for button, target in [('Edit contact details' if lang == 'en' else '修改联系方式', '#u-email'),
                           ('Change password' if lang == 'en' else '修改登录密码', '#current-password')]:
        grid.get_by_role('button', name=button, exact=True).click()
        editor.locator(target + ':focus').wait_for()
        check_alignment(editor, require=['columns', 'topLabels'])
        page.keyboard.press('Escape')
        editor.wait_for(state='hidden')
    assert weight.input_value() == '42.5'
    pool.locator('.pool-head .btn-primary').click()
    page.goto('https://ui.test/#/audit')
    page.locator('#audit-actor-picker').wait_for()
    page.goto('https://ui.test/#/settings')
    weight.wait_for()
    assert weight.input_value() == '42.5'


def check_portal_revoke(page, lang):
    # The disposable key was issued and used by the guide in this same Demo page.
    rows = page.locator('.keys-table tbody tr')
    row = rows.filter(has_text='temporary client')
    button = row.get_by_role('button', name='Revoke API key' if lang == 'en' else '吊销 API Key', exact=True)
    button.wait_for()
    name_cells = rows.locator('td:first-child .cell > div:first-child')
    names = name_cells.all_inner_texts()
    assert len(names) > 1 and names.count('temporary client') == 1
    pop = page.locator('.el-popconfirm:visible')
    cancel = 'Cancel' if lang == 'en' else '取消'
    confirm = 'Confirm revocation' if lang == 'en' else '确认吊销'
    for action in ('escape', 'cancel', 'confirm'):
        button.click()
        prepare_measurement(pop, opening=True)
        assert 'temporary client' in pop.inner_text() and '401' in pop.inner_text()
        assert pop.evaluate("""(panel, trigger) => {
            const a = panel.getBoundingClientRect(), b = trigger.getBoundingClientRect()
            return Math.max(a.left - b.right, b.left - a.right, a.top - b.bottom, b.top - a.bottom) <= 32 &&
                trigger.contains(document.elementFromPoint(b.x + b.width / 2, b.y + b.height / 2)) &&
                panel.contains(document.elementFromPoint(a.x + a.width / 2, a.y + a.height / 2))
        }""", button.element_handle()), 'Revocation confirmation is off the row or obscured'
        if action == 'escape':
            page.keyboard.press('Escape')
        else:
            pop.get_by_role('button', name=cancel if action == 'cancel' else confirm, exact=True).click()
        pop.wait_for(state='hidden')
        if action == 'escape':
            assert button.evaluate('el => document.activeElement === el')
        if action == 'confirm':
            row.wait_for(state='detached')
            names.remove('temporary client')
        assert name_cells.all_inner_texts() == names


def choose_multiple(page, trigger, terms):
    trigger.click()
    panel = page.locator('.picker-panel:popover-open')
    search = panel.get_by_role('combobox')
    for term in terms:
        search.fill(term)
        option = panel.get_by_role('option').filter(has_text=term).first
        option.wait_for()
        option.click()
        assert panel.is_visible()
    search.press('Escape')
    panel.wait_for(state='hidden')


def check_overrides(page, dialog):
    # Changing the protocol-specific list must leave the publication's default order intact.
    lang = page.locator('html').get_attribute('lang')
    pub_adv = dialog.locator('[data-advanced="publication"]')
    if pub_adv.get_attribute('data-open') != 'true':
        pub_adv.locator('.el-collapse-item__header').click()
    assert pub_adv.get_attribute('data-open') == 'true', 'Publication advanced settings failed to expand'
    dialog.get_by_role('button', name='Add protocol override' if lang == 'en' else '添加协议覆盖', exact=True).click()
    route = dialog.locator('.protocol-controls')
    select_el_option(page, route.locator('.el-select'), 'openai-chat')
    choose_multiple(page, route.locator('.picker-trigger'), ['new-endpoint', 'bl-qwen4-max'])
    hops = dialog.locator('.protocol-hop')
    assert hops.locator('.mono').all_text_contents() == ['new-endpoint', 'bl-qwen4-max']
    hops.last.locator('button').first.click()
    assert hops.locator('.mono').all_text_contents() == ['bl-qwen4-max', 'new-endpoint']
    route.locator('[data-create="route-0"]').click()
    dialog.locator('[data-create="providers"]').wait_for()
    dialog.locator('.editor-back').click()
    assert hops.locator('.mono').all_text_contents() == ['bl-qwen4-max', 'new-endpoint']
    assert 'bl-qwen4-max' in dialog.locator('.ep-order-row').first.inner_text()


DEMO_TEAM = '1a2b3c4d-0000-4000-8000-000000000100'
OTHER_TEAM = '8b1d5e90-7712-4a8e-a134-7c2f99000202'


def check_batch_choices(page):
    if 'tab=prepaidBatch' not in page.url:
        page.goto('https://ui.test/#/catalog?tab=prepaidBatch')
    fields = page.locator('.picker-trigger:visible')
    fields.first.wait_for()
    assert fields.nth(1).is_disabled() and fields.nth(2).is_disabled()
    pick(page, fields.first, DEMO_TEAM)
    assert fields.first.inner_text().endswith(' · ' + DEMO_TEAM)
    assert fields.first.get_attribute('data-el-tooltip') == fields.first.inner_text()
    pick(page, fields.nth(1), 'kimi-k3.1-pro')
    pick(page, fields.nth(2), 'kimi-k31-pro-batch')
    pick(page, fields.first, OTHER_TEAM)
    assert 'kimi-k3.1-pro' not in fields.nth(1).inner_text() and fields.nth(2).is_disabled()


def check_builtin_grants(page, lang):
    fold = page.locator('.built-in-teams')
    fold.wait_for()
    assert fold.get_attribute('data-open') != 'true'
    label = 'Operator diagnostics' if lang == 'en' else '系统诊断团队'
    assert not page.locator(':is(table.data-table,.zw-table) tbody').get_by_text(label, exact=True).count()
    fold.locator('.el-collapse-item__header').click()
    assert label in fold.inner_text()
    fold.get_by_role('button', name='Diagnostic model access' if lang == 'en' else '诊断模型权限', exact=True).click()
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    access = dialog.locator('.diagnostic-grants')
    access.wait_for()
    assert label in dialog.locator('.team-heading').inner_text()
    assert not dialog.locator('[data-team-section=members],.grant-editor,.team-actions .btn-soft').count()
    with same_dialog(page, dialog):
        name = access.locator('.diagnostic-model code').first.inner_text()
        row = access.locator('.diagnostic-model').filter(has=page.get_by_text(name, exact=True))
        toggle = row.locator('button[aria-expanded]')
        focus_control(toggle)
        page.keyboard.press('Enter')
        assert toggle.get_attribute('aria-expanded') == 'true' and toggle.evaluate('el => el === document.activeElement')
        page.keyboard.press('Enter')
        assert not row.locator('.el-tag--warning,.diagnostic-action button').count()
        for state, action in [('visible', 'Disable access' if lang == 'en' else '确认关闭'),
                              ('hidden', 'Restore access' if lang == 'en' else '确认恢复')]:
            toggle.click()
            row.get_by_role('button', name=action, exact=True).click()
            row.locator('.el-tag--warning').wait_for(state=state)
            access.locator('[role=status]').wait_for()
            assert dialog.evaluate('el => el.contains(document.activeElement)')
    dialog.locator('.team-actions .btn-icon').click()
    dialog.wait_for(state='hidden')
    fold.locator('.el-collapse-item__header').click()


def check_grant_drafts(page, lang):
    page.locator(':is(table.data-table,.zw-table) tbody tr .btn-primary').first.click()
    parent = page.locator(':is(dialog[open],.zw-editor[data-editor-open]).modal-lg')
    assert parent.locator('.team-header').evaluate("""header => {
        const box = header.getBoundingClientRect()
        const close = header.querySelector('.team-actions .btn-icon').getBoundingClientRect()
        return close.right <= box.right && close.right >= box.right - 28 && close.top < box.top + 26
    }"""), 'Keep the close control in the top right when team badges wrap'
    check_field_text(parent.locator('.team-rates input'))
    grants = parent.locator('.grant-editor')
    grants.locator('.grant-controls > button[aria-expanded]').click()
    draft = grants.locator('textarea')
    draft.fill('wan3.0-video,unmatched-id')
    grants.locator('.paste-models button').first.click()
    grants.locator('.paste-models [role="alert"]').wait_for()
    assert draft.input_value() == 'unmatched-id'
    assert grants.get_by_role('button', name='Save grants' if lang == 'en' else '保存授权', exact=True).is_disabled()
    chips = grants.locator('.grant-list .grant-chip')
    selected = chips.all_text_contents()
    assert selected.count('wan3.0-video') == 1
    assert chips.evaluate_all("""chips => chips.every(chip => {
        const style = getComputedStyle(chip)
        return style.borderTopStyle === 'solid' && style.borderTopWidth === '1px' &&
            style.borderTopColor === 'rgba(0, 0, 0, 0.06)' && chip.matches('.el-tag--info.el-tag--light') &&
            getComputedStyle(chip.querySelector('button.el-tag__close')).borderTopWidth === '0px'
    })"""), 'Selected grants must use the light information tag border without a native close-button bevel'
    member = parent.locator('.member-choice .picker-trigger')
    pick(page, member, 'lin.wang')
    assert member.inner_text().startswith('lin.wang · ')
    with same_dialog(page, parent):
        parent.locator('[data-create="users"]').click()
        parent.locator('input[type=password]').wait_for()
        assert page.locator(':is(dialog[open],.zw-editor[data-editor-open])').count() == 1, 'Account creation must use the team dialog'
        assert parent.locator('.new-portal-user input').first.evaluate("""el => {
            const field = el.getBoundingClientRect()
            const body = el.closest('.modal-inner > .modal-body').getBoundingClientRect()
            return el === document.activeElement && field.top >= body.top && field.bottom <= body.bottom
        }"""), 'Keep the first account field visible and focused'
        page.keyboard.press('Escape')
        parent.locator('input[type=password]').wait_for(state='hidden')
    parent.wait_for(state='visible')
    assert page.locator(':is(dialog[open],.zw-editor[data-editor-open])').count() == 1, 'Restore only the original team dialog'
    assert draft.input_value() == 'unmatched-id'
    assert 'lin.wang' in parent.locator('.member-choice').inner_text()
    assert chips.all_text_contents() == selected
    with same_dialog(page, parent):
        grants.locator('.el-checkbox').click()
        trigger = grants.get_by_role('button', name='Select models to grant' if lang == 'en' else '选择授权模型', exact=True)
        trigger.click()
        panel = grants.locator('.picker-panel:popover-open')
        clear = 'Clear selection' if lang == 'en' else '清空勾选'
        panel.get_by_role('button', name=clear).click()
        assert not chips.count() and panel.locator('input').evaluate('el => el === document.activeElement')
        page.keyboard.press('Escape')
        panel.wait_for(state='hidden')
        assert trigger.evaluate('el => el === document.activeElement')
        assert draft.input_value() == 'unmatched-id'
    page.keyboard.press('Escape')
    parent.wait_for(state='hidden')


def check_ops_draft(page):
    prompt = page.locator('#quick-prompt')
    prompt.fill('Keep this request draft')
    toggle = page.locator('.pg-head button.inspector-toggle[aria-controls="advanced-debug-panel"]')
    inspector = page.locator('#advanced-debug-panel')
    # Direct navigation from sidebar must open the full inspector by default.
    inspector.wait_for(state='visible')
    assert toggle.get_attribute('aria-expanded') == 'true', 'Sidebar Playground must open full inspector by default'
    composer_diff = page.evaluate("""() => {
        const p = document.querySelector('#quick-prompt')?.getBoundingClientRect()
        const b = document.querySelector('.quick-send-btn')?.getBoundingClientRect()
        return p && b ? { h: Math.abs(p.height - b.height), t: Math.abs(p.top - b.top) } : { h: 0, t: 0 }
    }""")
    assert composer_diff['h'] <= 2 and composer_diff['t'] <= 2, f'Playground composer misaligned: {composer_diff}'
    # Toggling the inspector must keep .quick-chat-card height steady on desktop (>=1280px) and expose an inline picker.
    open_card_h = page.locator('.quick-chat-card').bounding_box()['height']
    toggle.click()
    inspector.wait_for(state='hidden')
    page.locator('.quick-inline-picker .picker-trigger').wait_for(state='visible')
    closed_card_h = page.locator('.quick-chat-card').bounding_box()['height']
    if page.viewport_size['width'] >= 1280:
        assert abs(open_card_h - closed_card_h) <= 2, (
            f'Collapsing inspector changed .quick-chat-card height by {abs(open_card_h - closed_card_h):.1f}px'
        )
    toggle.click()
    inspector.wait_for(state='visible')
    reopened_card_h = page.locator('.quick-chat-card').bounding_box()['height']
    if page.viewport_size['width'] >= 1280:
        assert abs(open_card_h - reopened_card_h) <= 2, (
            f'Reopening inspector changed .quick-chat-card height by {abs(open_card_h - reopened_card_h):.1f}px'
        )
    if page.viewport_size['width'] >= 1440:
        diff = page.evaluate("""() => {
            const c = document.querySelector('.quick-chat-card')?.getBoundingClientRect()
            const i = document.querySelector('#advanced-debug-panel')?.getBoundingClientRect()
            return c && i ? Math.abs(c.height - i.height) : 0
        }""")
        assert diff <= 4, f'Playground chat and inspector heights diverged by {diff:.1f}px'
    target = inspector.locator('.inspector-fields .picker-trigger').first
    pick(page, target, 'gemini-25-pro-official')
    pill_text = page.locator('.quick-target-pill').inner_text().strip()
    assert 'gemini-2.5-pro' in pill_text and 'deepseek-v4-pro' not in pill_text, (
        f'Expected .quick-target-pill to show gemini-2.5-pro after switching endpoint, got {pill_text!r}'
    )
    pick(page, target, 'bl-qwen4-max')
    page.mouse.move(0, 0)
    mode_items = inspector.locator('.ops-pg-head-inline .el-segmented__item:visible')
    mode_items.last.click()
    pick(page, target, 'kimi-k3.1-pro')
    page.mouse.move(0, 0)
    mode_items.first.click()
    assert prompt.input_value() == 'Keep this request draft' and 'bl-qwen4-max' in target.inner_text()


def check_pool(page):
    # Team badges on routing pools must display readable names rather than raw 36-char UUIDs.
    bad_badges = [text for text in page.locator(':is(table.data-table,.zw-table) tbody .badge').all_inner_texts() if has_uuid(text)]
    assert not bad_badges, f'Raw UUID exposed in routing pool badge: {bad_badges}'
    banner = page.locator('.missing-default-banner')
    if banner.count():
        for item in banner.locator('.mdb-item').all():
            target_text = item.locator('.mdb-target').inner_text().strip()
            btn_text = item.locator('.mdb-btn').inner_text().strip()
            assert btn_text in ('补建默认池', 'Add default pool'), f'Unexpected .mdb-btn label: {btn_text!r}'
            assert target_text not in btn_text and '·' not in btn_text, (
                f'.mdb-btn must stay short without full model/protocol string: {btn_text!r}'
            )
        if page.viewport_size['width'] >= 1440:
            height = banner.bounding_box()['height']
            assert height <= 88, f'Missing default pool banner too tall on desktop: {height:.1f}px'
    if page.viewport_size['width'] >= 1280:
        for tab_idx, label, ready_sel in [('对话故障切换', 'Chat failover', '.card form.card-body'), ('异步任务补偿', 'Async retries', '.retry-row')]:
            sidebar(page, tab_idx, label)
            page.locator(ready_sel).first.wait_for()
            width_check = page.evaluate("""() => {
                const main = document.querySelector('main')
                const card = main?.querySelector('.card')
                const style = main ? getComputedStyle(main) : null
                const availW = main ? main.clientWidth - parseFloat(style.paddingLeft || 0) - parseFloat(style.paddingRight || 0) : 0
                const cardW = card ? card.getBoundingClientRect().width : 0
                const overflow = card ? card.scrollWidth > card.clientWidth + 1 : false
                const rowsOverflow = [...document.querySelectorAll('.override-row, .retry-row')].some(r => r.scrollWidth > r.clientWidth + 1)
                const hasEtag = (main?.innerText || '').includes('ETag:')
                return { availW: Math.round(availW), cardW: Math.round(cardW), overflow, rowsOverflow, hasEtag }
            }""")
            assert width_check['cardW'] >= width_check['availW'] - 4, f'Routing tab {tab_idx} card should match full width: {width_check}'
            assert not width_check['overflow'] and not width_check['rowsOverflow'], f'Routing tab {tab_idx} overflows card bounds: {width_check}'
            assert not width_check['hasEtag'], f'Raw ETag exposed on routing tab {tab_idx}'
        sidebar(page, '业务候选池', 'Routing pools')
        page.locator('main .table-wrap .el-table').first.wait_for()
    trigger = page.locator('.btn-primary:visible').first
    trigger.click()
    dialog = page.locator('.el-drawer.zw-editor[data-editor-open]')
    check_right_drawer(dialog, 760)
    adv = dialog.locator('[data-advanced="routing-pool"]')
    adv.wait_for()
    assert adv.get_attribute('data-open') != 'true', 'Routing pool advanced settings must be collapsed by default'
    adv.locator('.el-collapse-item__header').click()
    assert adv.get_attribute('data-open') == 'true', 'Routing pool advanced settings failed to expand'
    english = page.locator('html').get_attribute('lang') == 'en'
    select_el_option(page, dialog.locator('.el-select:has(#routing-scope)'), 'Selected team' if english else '指定团队')
    team_picker = adv.locator('.picker-trigger').first
    team_picker.wait_for()
    pick(page, team_picker, DEMO_TEAM)
    assert team_picker.inner_text().endswith(' · ' + DEMO_TEAM)
    assert team_picker.get_attribute('data-el-tooltip') == team_picker.inner_text()
    pick(page, dialog.locator('.modal-body > .form-grid .picker-trigger').first, 'deepseek-v4-pro')
    select_el_option(page, dialog.locator('.el-select:has(#routing-api)'), 'openai-chat')
    member_picker = dialog.locator('.modal-body > .field .picker-trigger:not(:disabled)').first
    member_picker.wait_for()
    choose_multiple(page, member_picker, ['bl-deepseek-v4-pro-0813', 'ark-deepseek-v4-pro-ga-260813'])
    rows = dialog.locator('.member-order li')
    assert rows.count() == 2
    rows.last.locator('button').first.click()
    assert 'ark-deepseek-v4-pro-ga-260813' in rows.first.inner_text()
    assert 'bl-deepseek-v4-pro-0813' in rows.last.inner_text()
    dialog.locator('label[for="routing-enable-dynamic"]').click()
    basis = dialog.locator('.routing-weight-box .el-select')
    basis.wait_for()
    original = basis.inner_text().strip()
    purchase = 'Purchase cost' if english else '采购成本'
    assert original != purchase and not clipped_labels(basis), original
    check_dialog_interactive_poppers(page, dialog)
    select_el_option(page, basis, purchase)
    assert basis.inner_text().strip() == purchase and not clipped_labels(basis), purchase
    select_el_option(page, basis, original)
    assert basis.inner_text().strip() == original
    check_alignment(dialog, require=['topLabels', 'primaryInputs', 'selected'])
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    assert trigger.evaluate('el => el === document.activeElement'), 'Routing drawer lost the opening button'


def check_concurrency(page):
    page.locator('.btn-primary:visible').first.click()
    dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
    choose_multiple(page, dialog.locator('.picker-trigger'), ['bl-qwen4-max'])
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    sidebar(page, '客户并发限额', 'Customer concurrency limits')
    page.locator('.btn-primary:visible').first.click()
    fields = dialog.locator('.picker-trigger')
    # Escape may arrive before the popover finishes transferring focus to its search field.
    with same_dialog(page, dialog):
        fields.first.click()
        dialog.locator('.picker-panel:popover-open').wait_for()
        page.keyboard.press('Escape')
        dialog.locator('.picker-panel:popover-open').wait_for(state='hidden')
        assert dialog.is_visible() and fields.first.evaluate('el => el === document.activeElement')
    pick(page, fields.first, DEMO_TEAM)
    assert fields.first.inner_text().endswith(' · ' + DEMO_TEAM)
    assert fields.first.get_attribute('data-el-tooltip') == fields.first.inner_text()
    english = page.locator('html').get_attribute('lang') == 'en'
    scope_picker = dialog.locator('.el-select:has(#customer-scope)')
    select_el_option(page, scope_picker, 'Public model' if english else '公开模型')
    pick(page, fields.last, 'kimi-k3.1-pro')
    select_el_option(page, scope_picker, 'Endpoint' if english else '接入点')
    assert 'kimi-k3.1-pro' not in fields.last.inner_text()
    pick(page, fields.last, 'bl-qwen4-max')
    pick(page, fields.first, OTHER_TEAM)
    assert 'bl-qwen4-max' not in fields.last.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def check_support_columns(page, panel):
    prepare_measurement(panel)
    width = page.viewport_size['width']
    expected = 1 if width < 600 else 2 if width < 840 else 3
    assert panel.evaluate("""(el, expected) => {
        const box = el.getBoundingClientRect()
        const strip = el.querySelector('.support-strip').getBoundingClientRect()
        const rows = [...el.querySelectorAll('.support-card')].map(c => c.getBoundingClientRect())
        return box.left >= 0 && box.right <= innerWidth && rows.every(r => r.top === rows[0].top)
            && rows.filter(r => r.left >= strip.left - 1 && r.right <= strip.right + 1).length === expected
    }""", expected), (width, expected)


def check_support(page, lang):
    trigger = page.locator('.support-trigger')
    panel = page.locator('#site-support')
    trigger.wait_for()
    page.mouse.move(0, 0)
    assert trigger.get_attribute('aria-label') == ('Support' if lang == 'en' else '支持')
    assert page.locator('.portal-nav-right .btn-primary').evaluate(
        'el => el.offsetHeight <= el.closest("header").offsetHeight')
    trigger.hover()
    cards = panel.locator('.support-card')
    cards.first.wait_for()
    cards.first.hover()
    page.wait_for_timeout(300)  # Stay inside the popover past its pointer-leave delay.
    assert panel.is_visible() and cards.count() == 4
    assert cards.nth(0).get_attribute('target') is None and cards.nth(0).get_attribute('href').startswith('mailto:')
    assert cards.nth(1).get_attribute('target') == '_blank' and cards.nth(1).get_attribute('rel') == 'noopener noreferrer'
    assert cards.nth(2).evaluate('el => el.tagName === "ARTICLE" && !el.hasAttribute("href")')
    assert cards.nth(3).get_attribute('target') is None and cards.nth(3).get_attribute('href').startswith('dingtalk://')
    check_support_columns(page, panel)
    page.mouse.move(1, 550)
    panel.wait_for(state='hidden')
    trigger.press('Enter')
    panel.wait_for()
    if page.viewport_size['width'] == 1440:
        cards.first.wait_for()
        for width in (*reversed(PORTAL_WIDTHS), *PORTAL_WIDTHS, 1440):
            resize_page(page, width)
            check_support_columns(page, panel)
            check_focus(page, '.support-trigger')
    panel.locator('.next').click()
    panel.locator('.previous:enabled').wait_for()
    count = panel.locator('.count')
    previous = count.inner_text()
    # An unlaid-out strip has zero stride. A resize must keep the last valid range.
    strip = panel.locator('.support-strip')
    strip.evaluate("""async el => {
        el.style.display = 'none'
        window.dispatchEvent(new Event('resize'))
        await new Promise(requestAnimationFrame)
    }""")
    assert count.inner_text() == previous and 'NaN' not in previous
    strip.evaluate("el => { el.style.display = ''; window.dispatchEvent(new Event('resize')) }")
    page.keyboard.press('Escape')
    panel.wait_for(state='hidden')


def check_support_crop(page, editor):
    thumbnail = editor.locator('.thumb img')
    source = thumbnail.get_attribute('src')
    dialog = page.locator('.crop-dialog')
    size = dialog.locator('#crop-size')
    editor.locator('.crop-image').click()
    size.wait_for()
    check_dialog_tier(dialog, 680)
    assert size.get_attribute('aria-valuemax') == '1000'  # Crop the original rather than the 768px thumbnail.
    assert dialog.evaluate('el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth')
    def set_size():
        size.wait_for()
        # Four source pixels per PageDown keeps the centre exact, even on fractional track pixels.
        assert size.get_attribute('aria-valuenow') == '1000'
        focus_control(size)
        for _ in range((1000 - 400) // 4):
            page.keyboard.press('PageDown')
        assert size.get_attribute('aria-valuenow') == '400'
        check_focus(page, '#crop-size')

    set_size()
    surface = dialog.locator('.crop-surface')
    frame = surface.locator('.selection')
    assert frame.evaluate("el => el.style.left === '30%' && el.style.width === '40%'")
    surface.press('Shift+ArrowRight')
    assert frame.evaluate("el => el.style.left === '31%' && el.style.top === '30%'")
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    assert thumbnail.get_attribute('src') == source and not editor.locator('.restore-image').count()
    editor.locator('.crop-image').click()
    set_size()
    dialog.locator('.apply-crop').click()
    dialog.wait_for(state='hidden')
    assert thumbnail.evaluate('async img => { await img.decode(); return img.naturalWidth === 400 && img.naturalHeight === 400 }')
    editor.locator('.restore-image').click()
    assert thumbnail.get_attribute('src') == source


def check_support_editor(page):
    editor = page.locator('.support-editor')
    add = editor.locator('.support-heading button')
    add.click()
    editor.locator('#support-channel-name').fill('Sales')
    assert editor.locator('.visibility input').is_checked()
    editor.locator('#channel-file').evaluate("""input => {
        const canvas = document.createElement('canvas')
        canvas.width = canvas.height = 1000
        canvas.getContext('2d').fillRect(0, 0, 500, 500)
        return new Promise(done => canvas.toBlob(blob => {
            const files = new DataTransfer()
            files.items.add(new File([blob], 'contact.png', { type: 'image/png' }))
            input.files = files.files
            input.dispatchEvent(new Event('change', { bubbles: true }))
            done()
        }))
    }""")
    editor.locator('.thumb img').wait_for()
    assert editor.locator('.thumb img').evaluate('img => img.decode().then(() => img.naturalWidth === 768)')
    check_support_crop(page, editor)
    add.click()
    editor.locator('#support-channel-name').fill('Staff')
    visibility = editor.locator('.expanded .visibility')
    assert visibility.get_by_role('checkbox').is_checked()
    visibility.click()
    assert not visibility.get_by_role('checkbox').is_checked()
    editor.locator('.expanded .actions button').first.click()
    form = page.locator('form').filter(has=editor)
    form.locator('button[type=submit]').click()
    editor.locator('.contact-fields').wait_for(state='hidden')
    assert editor.locator('.contact').count() == 2
    assert 'Staff' in editor.locator('.summary').first.inner_text()
    assert not editor.locator('.visibility input').first.is_checked()
    editor.locator('.contact').first.locator('.delete').click()
    assert editor.locator('.contact').count() == 1 and 'Sales' in editor.locator('.summary').inner_text()
    assert editor.locator('.thumb img').is_visible()
    editor.locator('.summary').click()
    editor.locator('.crop-image').click()
    prepare_measurement(page.locator('#crop-size'), opening=True)
    assert page.locator('#crop-size').get_attribute('aria-valuemax') == '768'
    page.keyboard.press('Escape')
    page.locator('.crop-dialog').wait_for(state='hidden')


def table_fits(table):
    # ElTable scrolls its own body. Checking only the outer card misses clipped cells.
    return table.evaluate("""el => {
        const frame = el.closest('.table-wrap') || el
        const body = el.querySelector('.el-table__body-wrapper .el-scrollbar__wrap') || el
        return el.scrollWidth <= frame.clientWidth + 1 && body.scrollWidth <= body.clientWidth + 1
    }""")


def check_page(page, scene, lang, is_control=False):
    route = {'create': 'keys', 'edit': 'keys', 'setup': 'keys', 'revoke': 'keys', 'first-model': 'dashboard', 'related': 'catalog?tab=publications',
             'skip-internal': 'dashboard', 'skip-b2c': 'dashboard',
             'import': 'catalog?tab=import', 'discovery': 'catalog?tab=providers', 'prepare': 'catalog', 'prepare-internal': 'catalog',
             'batch': 'catalog?tab=prepaidBatch', 'grants': 'accounts',
             'billing-range': 'billing?from=2026-12-12T11:30:00Z&to=2026-12-19T11:30:00Z',
             'guide': 'overview', 'history': 'monitoring', 'ops': 'playground',
             'support': 'models', 'contacts': 'settings?tab=site', 'rewards': 'billing?tab=referrals', 'usage': 'billing'}.get(scene, scene)
    page.goto('https://ui.test/#/' + route)
    page.locator('.language-switch:visible').first.wait_for()
    page.evaluate('document.fonts.ready')
    assert page.locator('html').get_attribute('lang') == lang
    if scene == 'models':
        filters = page.locator('.mobile-filter-btn')
        if filters.is_visible():
            rail = page.locator('.facet-rail')
            filters.click()
            rail.wait_for()
            assert rail.bounding_box()['y'] >= filters.bounding_box()['y'] + filters.bounding_box()['height'] - 1
            filters.click()
            rail.wait_for(state='hidden')
        check_copy_model(page, lang)
        check_teams(page)
    elif scene == 'support':
        check_support(page, lang)
    elif scene == 'settings' and not is_control:
        check_portal_settings(page, lang)
    elif scene == 'contacts':
        check_support_editor(page)
    elif scene == 'overview':
        pick_portal(page, page.locator('.example-model'), 'deepseek-flash')
        check_quick_start(page)
    elif scene == 'first-model':
        check_first_model(page)
    elif scene in ('skip-internal', 'skip-b2c'):
        check_skipped_trial(page, lang, scene.removeprefix('skip-'))
    elif scene == 'dashboard':
        check_operator_guide(page)
    elif scene == 'playground':
        check_playground(page)
    elif scene == 'setup':
        check_setup(page, lang)
    elif scene == 'revoke':
        check_portal_revoke(page, lang)
    elif route == 'keys':
        if scene == 'create':
            page.locator('.page-head .btn-primary').click()
        else:
            title = 'Edit safeguards' if lang == 'en' else '配置安全护栏'
            page.locator(f'button[aria-label="{title}"]:enabled').first.click()
        dialog = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
        try:
            if scene == 'create':
                icon = dialog.locator('.modal-header .btn-icon svg').last
                icon.wait_for()
                bounds = icon.bounding_box()
                assert min(bounds['width'], bounds['height']) >= 12, ('Compressed close icon', bounds)
                limits = dialog.locator('.key-limits .el-collapse-item__header')
                assert limits.get_attribute('aria-expanded') == 'false'
                limits.click()
                assert limits.get_attribute('aria-expanded') == 'true'
                check_portal_expiry(page, dialog, lang)
            check_budget(dialog)
            check_allowlist(dialog)
        finally:
            page.keyboard.press('Escape')
            dialog.wait_for(state='hidden')
    elif scene == 'accounts':
        assert not page.locator(':is(table.data-table,.zw-table) thead th').filter(has_text='Team UUID').count(), 'Dedicated Team UUID column regressed'
        page.locator('.page-head .btn-primary').click()
        new_team = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
        new_team.wait_for()
        assert not new_team.locator('input[maxlength="3"]').count(), 'Free-text currency input regressed in New Team modal'
        check_dialog_geometry(new_team)
        # Uncheck Never expires and confirm the expiry date field expands cleanly on its own row below (never crammed inline).
        never_cb = new_team.locator('.inline-check.el-checkbox').first
        expiry_toggle = new_team.locator('.el-collapse-item__header').first
        assert not never_cb.is_visible()
        expiry_toggle.click()
        never_cb.wait_for()
        assert never_cb.get_by_role('checkbox').is_checked()
        never_cb.click()
        assert not never_cb.get_by_role('checkbox').is_checked()
        new_team.locator('#new-team-until').wait_for(state='visible')
        expiry_order = new_team.evaluate("""dlg => {
            const cb = dlg.querySelector('input[type="checkbox"]')?.closest('.field')
            const until = dlg.querySelector('#new-team-until')?.closest('.field')
            if (!cb || !until) return null
            return { cbBottom: Math.round(cb.getBoundingClientRect().bottom), untilTop: Math.round(until.getBoundingClientRect().top) }
        }""")
        assert expiry_order and expiry_order['untilTop'] >= expiry_order['cbBottom'] - 1, f'Expiry picker crammed beside checkbox: {expiry_order}'
        check_dialog_geometry(new_team)
        page.keyboard.press('Escape')
        new_team.wait_for(state='hidden')
        # Switching to internal reduces the default sidebar and selects a non-billable department.
        preset_select = page.locator('.rail-preset-select')
        preset_select.wait_for()
        change_site_preset(page, preset_select, 'Internal platform' if lang == 'en' else '企业内部自建')
        try:
            check_internal_menu(page)
            page.locator('.page-head .btn-primary').click()
            internal_team = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
            internal_team.wait_for()
            department_label = 'Internal department' if lang == 'en' else '内部部门'
            postpaid_label = 'Postpaid credit' if lang == 'en' else '后付授信'
            unlimited_label = 'Unlimited' if lang == 'en' else '不限额度'
            capped_label = 'Hard spend cap' if lang == 'en' else '设置消费硬上限（防刷爆）'
            modes = internal_team.locator('#new-team-mode .el-segmented__item')
            assert modes.filter(has_text=department_label).is_visible()
            assert internal_team.locator('#new-team-mode .el-segmented__item.is-selected').inner_text().strip() == department_label, (
                'Internal sites should create a non-billable department by default'
            )
            assert not internal_team.locator('#new-team-credit, #new-team-currency, #new-team-quota-mode').count()
            check_dialog_geometry(internal_team)
            modes.filter(has_text=postpaid_label).click()
            assert internal_team.locator('#new-team-mode .el-segmented__item.is-selected').inner_text().strip() == postpaid_label
            quota = internal_team.locator('#new-team-quota-mode .el-segmented__item')
            selected_quota = internal_team.locator('#new-team-quota-mode .el-segmented__item.is-selected')
            assert selected_quota.inner_text().strip() == capped_label, 'Explicit commercial postpaid should start capped'
            internal_team.locator('#new-team-credit').wait_for(state='visible')
            quota.filter(has_text=unlimited_label).click()
            assert selected_quota.inner_text().strip() == unlimited_label
            assert not internal_team.locator('#new-team-credit').count(), 'Unlimited postpaid mode should hide hard credit limit input'
            quota.filter(has_text=capped_label).click()
            assert selected_quota.inner_text().strip() == capped_label
            internal_team.locator('#new-team-credit').wait_for(state='visible')
            check_dialog_geometry(internal_team)
            modes.filter(has_text=department_label).click()
            assert not internal_team.locator('#new-team-credit, #new-team-currency, #new-team-quota-mode').count()
            page.keyboard.press('Escape')
            internal_team.wait_for(state='hidden')
        finally:
            change_site_preset(page, preset_select, 'Full mode' if lang == 'en' else '完整模式')
            page.locator('#rail-group-monitor').wait_for()
        page.locator(':is(table.data-table,.zw-table) tbody tr .btn-primary').first.click()
        check_grants(page.locator(':is(dialog[open],.zw-editor[data-editor-open])'), lang)
    elif scene == 'cost':
        check_donut(page)
        # Remote filters must work before the operator knows a name to type.
        team = page.locator('.el-select:has(#cost-team)')
        initial = team.locator('.el-select__placeholder').inner_text()
        choices = open_el_select(page, team)
        choices.get_by_role('option').first.wait_for()
        page.keyboard.press('Escape')
        choices.wait_for(state='hidden')
        choices = open_el_select(page, team)
        choices.get_by_role('option').first.click()
        choices.wait_for(state='hidden')
        assert team.locator('.el-select__placeholder').inner_text() != initial
        team.hover()
        team.locator('.el-select__clear').click()
        assert team.locator('.el-select__placeholder').inner_text() == initial
    elif scene == 'billing':
        options = check_bill_scope(page, lang)
        headers = page.locator('.requests-table .el-table__header th')
        names = headers.all_inner_texts()
        assert len(names) == 7 and all(names), names
        for index in (1, 0):
            options.nth(index).click()
            check_bill_scope(page, lang)
            assert headers.all_inner_texts() == names
            assert page.locator('.card-header .trp-group').is_visible() == (index == 0)
            assert page.locator('.card-header .history-filter').is_visible()
        sidebar(page, '超时冻结', 'Overdue holds')
        page.locator('main .zw-table').first.wait_for()
        assert not page.locator('.requests-table, .billing-sub-tabs').count()
    elif scene == 'rewards':
        page.locator('form .form-grid .el-select').first.wait_for()
        assert page.locator('.tabs').count() == 0, 'Standalone referrals page must have 0 tab bars'
        check_field_text(page.locator('form .form-grid .el-select'))
        check_field_text(page.locator('.inviter-filter'))
        page.goto('https://ui.test/#/billing?tab=checkinPolicy')
        checkin = page.locator('form .form-grid-3:has(.el-segmented)')
        checkin.wait_for()
        assert page.locator('.tabs').count() == 0, 'Standalone check-in page must have 0 tab bars'
        assert checkin.locator('.el-segmented__item:visible').count() == 2
        check_field_text(checkin.locator('input[placeholder]'))
    elif scene == 'pricing':
        assert page.locator('.pricing-tabs').count() == 0, 'Legacy .pricing-tabs must be removed'
        assert not page.locator('.history-filter button svg.lucide-search').count(), 'Legacy magnifying glass regressed in Pricing'
        page.locator('.page-head .btn-primary').get_by_text('Publish rate card' if lang == 'en' else '发布价目卡', exact=True).wait_for()
        check_pricing_preview(page, lang)
        page.goto('https://ui.test/#/pricing?tab=endpoints')
        page.locator(':is(table.data-table,.zw-table) tbody tr').first.wait_for()
        check_form_proportions(page)
        page.locator('.pricing-head-actions > button.btn-primary:visible').click()
        pub_dlg = page.locator(':is(dialog[open],.zw-editor[data-editor-open])').first
        pub_dlg.wait_for(state='visible')
        check_dialog_geometry(pub_dlg)
        assert pub_dlg.locator('.el-segmented__item.is-disabled').count() == 0, 'Endpoint pricing scheme must not show silently disabled options'
        assert pub_dlg.locator('.el-select:visible').count() and pub_dlg.locator('.el-date-editor:visible').count()
        check_dialog_interactive_poppers(page, pub_dlg)
        pub_dlg.locator('.modal-footer button').first.click()
        pub_dlg.wait_for(state='hidden')
        page.goto('https://ui.test/#/pricing?tab=models')
        publish_quote = 'Publish model quote' if lang == 'en' else '发布模型报价'
        page.locator('.pricing-head-actions').get_by_role('button', name=publish_quote, exact=True).click()
        pub_dlg.get_by_text('Undelivered requests' if lang == 'en' else '未交付请求收费策略', exact=True).wait_for()
        check_dialog_geometry(pub_dlg)
        check_alignment(pub_dlg, require=['columns', 'topLabels', 'primaryInputs'])
        assert pub_dlg.locator('.el-segmented').evaluate_all(
            'nodes => nodes.every(node => node.scrollWidth <= node.clientWidth + 1)')
        pub_dlg.locator('.modal-footer button').first.click()
        pub_dlg.wait_for(state='hidden')
        page.goto('https://ui.test/#/pricing?tab=prepaidMedia')
        page.locator('.page-head .btn-primary').get_by_text('Add hold limit' if lang == 'en' else '新增预扣上界', exact=True).wait_for()
        assert page.locator('.pricing-tabs').count() == 0, 'Legacy .pricing-tabs appeared on prepaidMedia'
        check_page_head_desktop(page)
        page.goto('https://ui.test/#/pricing?tab=sync')
        assert page.locator('.pricing-tabs').count() == 0, 'Legacy .pricing-tabs appeared on sync'
        assert page.locator('.page-head .btn-primary').count() == 0, 'Sync page should not show a publish primary CTA in .page-head'
        fields = page.locator(':is(.sync-form-grid, .sync-target-adder) :is(.el-select, input[placeholder]):visible')
        check_field_text(fields)
        size = page.viewport_size
        if size['width'] == 1280:
            # Measure the narrowest four-column layout as well.
            try:
                resize_page(page, 1151, height=size['height'])
                check_field_text(fields)
            finally:
                resize_page(page, size['width'], height=size['height'])
    elif scene == 'observability':
        check_field_text(page.locator('.filter-panel input[placeholder]:visible'))
        assert not page.locator('.history-filter button svg.lucide-search').count(), 'Legacy magnifying glass regressed in Observability'
        more_btn = page.locator('.filter-panel button[aria-controls="trace-more-filters"]')
        more_btn.click()
        page.locator('#trace-more-filters').wait_for(state='visible')
        check_form_proportions(page)
        filters = page.locator('.filter-panel')
        check_alignment(filters, require=['columns', 'labels'])
        assert check_focus_tips(filters) >= 2
        diag = page.locator('.request-diagnosis').first
        if diag.count():
            if diag.get_attribute('data-open') != 'true':
                diag.locator('.el-collapse-item__header').click()
            diag.locator('.diagnosis-body').wait_for(state='visible')
            check_form_proportions(page)
        more_btn.click()
        if page.viewport_size['width'] >= 1440:
            assert table_fits(page.locator('.log-table-wrap')), 'Observability log table overflows horizontally'
            key_select = page.locator('.filter-panel .el-select').nth(2)
            key_select.click()
            opts = page.locator('.zw-select-popper:visible .el-select-dropdown__item')
            opts.first.wait_for()
            assert any('••••' in text for text in opts.all_inner_texts()), 'API Key dropdown missing masked key prefixes'
            page.keyboard.press('Escape')
            opts.first.wait_for(state='hidden')
    elif scene == 'settings':
        page.locator('.operators-table').wait_for()
        assert page.locator('.tabs:visible').count() == 0, 'Standalone operators page must have 0 tab bars'
        if page.viewport_size['width'] >= 1440:
            assert table_fits(page.locator('.operators-table')), 'Settings 7-domain matrix clips horizontally'
        page.goto('https://ui.test/#/settings?tab=audit')
        page.locator('.audit-filter-panel').wait_for()
        assert page.locator('.tabs:visible').count() == 0, 'Standalone audit page must have 0 tab bars'
        check_form_proportions(page)
        sidebar(page, '站点白标', 'Site branding')
        page.locator('#site-name').wait_for()
        site = page.locator('form:has(#site-name)')
        check_alignment(site, require=['columns', 'rows'])
        assert check_focus_tips(site) >= 3
        assert not page.locator('main .tabs:visible, main .task-links:visible').count()
        check_form_proportions(page)
        sidebar(page, '人机验证', 'Bot protection')
        protection = page.locator('form:has(#ts-site-key)')
        protection.locator('#ts-hosts').wait_for()
        assert check_alignment(protection, require=['columns', 'rows'])['topLabels'] >= 6
        sidebar(page, '导航与功能', 'Navigation & features')
        page.locator('.arrange-links').wait_for()
        sidebar(page, '运维账号与权限', 'Operators and permissions')
        page.locator('.operators-table').wait_for()
    elif scene == 'outbound':
        if page.viewport_size['width'] >= 1440:
            assert table_fits(page.locator('.outbound-table')), 'Outbound table clips horizontally'
            act = page.locator('.outbound-table thead th:last-child').evaluate("""th => ({
                w: Math.round(th.getBoundingClientRect().width),
                align: getComputedStyle(th).textAlign,
            })""")
            assert act['w'] <= 160 and act['align'] != 'right', f'Outbound action column misaligned or bloated: {act}'
    elif scene == 'analytics':
        if page.viewport_size['width'] >= 1280:
            grid = page.locator('.triage-grid').evaluate("""el => {
                const fields = [...el.querySelectorAll('.field')]
                const bad = []
                let maxW = 0
                for (const f of fields) {
                    const lbl = f.querySelector('label')
                    const sel = f.querySelector('.el-select')
                    if (!lbl || !sel) continue
                    const lr = lbl.getBoundingClientRect()
                    const sr = sel.getBoundingClientRect()
                    maxW = Math.max(maxW, Math.round(sr.width))
                    if (lr.right > sr.left + 4) bad.push(`label not left of select (${lbl.innerText.trim()})`)
                    if (Math.abs((lr.top + lr.height / 2) - (sr.top + sr.height / 2)) > 12) bad.push(`label vertically misaligned (${lbl.innerText.trim()})`)
                }
                return { count: fields.length, maxW, bad }
            }""")
            assert grid['count'] == 6 and grid['maxW'] <= 200 and not grid['bad'], f'Analytics horizontal filter bar broken or too wide: {grid}'
    elif scene == 'storage':
        if page.viewport_size['width'] >= 1280:
            sel_w = page.locator('.cleanup .inputs .el-select').evaluate('el => Math.round(el.getBoundingClientRect().width)')
            assert sel_w <= 260, f'Storage cleanup select too wide: {sel_w}px'
            picker = page.locator('.cleanup .el-date-editor')
            picker.wait_for(state='visible')
            assert picker.locator('svg').count() >= 1, 'Storage date picker missing visible calendar icon'
    elif scene == 'billing-range':
        trigger = page.locator('.trp-trigger.absolute')
        trigger.wait_for()
        label = trigger.locator('.trp-label')
        assert not label.get_attribute('title') and label.inner_text()
        label.hover()
        tooltip = page.get_by_role('tooltip').filter(has_text=label.inner_text()).last
        wait_for_tip(tooltip)
        assert tooltip.inner_text() == label.inner_text()
        page.mouse.move(0, 0)
        tooltip.wait_for(state='hidden')
        buttons = page.locator('.trp-group .trp-step')
        assert buttons.count() == 2
        assert buttons.evaluate_all("""xs => xs.every(el => {
            const r = el.getBoundingClientRect()
            return r.left >= 0 && r.right <= innerWidth && r.width >= 28
        })"""), 'Billing time controls clipped'
        original = label.inner_text()
        trigger.click()
        panel = page.locator('.trp-popover:popover-open')
        if page.viewport_size['width'] == 1440:
            check_time_range_resize(page, panel)
        for field in panel.locator('.el-date-editor').all():
            field.click()
            calendar = panel.locator('.el-picker__popper:visible')
            calendar.wait_for()
            page.keyboard.press('Escape')
            calendar.wait_for(state='hidden')
            assert panel.is_visible(), 'Date dismissal also closed the time range'
        assert panel.locator('.el-date-editor').count() == 2
        page.keyboard.press('Escape')
        panel.wait_for(state='hidden')
        assert label.inner_text() == original, 'Dismissing an uncommitted range changed the query'
    elif scene == 'catalog':
        check_catalog(page, lang)
    elif scene == 'related':
        check_related_creation(page)
    elif scene == 'import':
        check_import(page)
    elif scene == 'discovery':
        check_discovery(page)
    elif scene in ('prepare', 'prepare-internal'):
        check_preparation(page, lang, internal=scene == 'prepare-internal')
    elif scene == 'guide':
        check_first_bill(page, lang)
    elif scene == 'history':
        check_history(page)
    elif scene == 'usage':
        page.locator('.billing-tabs .tab-btn').last.click()
        row = page.locator('.req-table tbody tr.usage-toggle').first
        button = row.locator('.req-id-head[aria-expanded]')
        button.wait_for()
        details = page.locator('.req-table .detail-row')
        for key in ('Enter', 'Space'):
            assert button.get_attribute('aria-expanded') == 'false'
            button.press(key)
            details.wait_for()
            assert button.get_attribute('aria-expanded') == 'true' and button.get_attribute('aria-controls') == details.get_attribute('id')
            assert details.bounding_box()['y'] >= row.bounding_box()['y'] + row.bounding_box()['height'] - 1
            row.locator('td').first.click()
            details.wait_for(state='hidden')
            assert button.get_attribute('aria-expanded') == 'false'
    elif scene == 'grants':
        check_builtin_grants(page, lang)
        check_grant_drafts(page, lang)
    elif scene == 'batch':
        check_batch_choices(page)
    elif scene == 'ops':
        check_ops_draft(page)
    elif scene == 'routing':
        check_pool(page)
    elif scene == 'concurrency':
        check_concurrency(page)
    elif scene == 'alerts':
        check_alert_channels(page, lang)
    check_page_head_desktop(page)
    check_alignment(page.locator('body'))
    if scene in ('overview', 'dashboard'):
        check_shared_hint(page, lang)
    if is_control:
        check_form_proportions(page)
    assert page.evaluate('document.documentElement.scrollWidth <= innerWidth'), 'Horizontal overflow'


PORTAL_WIDTHS = (599, 600, 768, 839, 840, 1199, 1200)


def check_time_range_resize(page, panel):
    # The old JS threshold left a two-column 600px panel in a one-column box.
    preset = panel.locator('.trp-preset-item').first
    focus_control(preset)
    for width in (840, 600, 599, 390, 599, 600, 768, 1440):
        resize_page(page, width)
        check_focus(page, '.trp-preset-item')
        assert panel.evaluate("""(el, compact) => {
            const box = el.getBoundingClientRect()
            const cols = getComputedStyle(el).gridTemplateColumns.split(' ')
            return cols.length === (compact ? 1 : 2) && box.left >= 0 && box.right <= innerWidth
                && el.scrollWidth <= el.clientWidth + 1
                && [...el.querySelectorAll('.el-date-editor')].every(field => field.offsetWidth >= 140)
        }""", width < 600), (width, 'Time range column count, control width or clipping')


def resize_page(page, width, *, height=None):
    deadline = layout_deadline()
    page.set_viewport_size({'width': width, 'height': height if height is not None else (900 if width == 1440 else 800)})
    # matchMedia and Vue can start transitions after the resize event.
    page.evaluate('() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))')
    page.wait_for_function('() => window.__layout.settled(document.documentElement)', timeout=remaining(deadline))


def check_focus(page, selector, *, deadline=None):
    """Pin the immediate keyboard target. Only its presentation may still be in flight."""
    if deadline is None:
        deadline = layout_deadline()
    target = page.evaluate_handle('() => document.activeElement')
    try:
        result = page.wait_for_function("""([el, selector]) => {
            const owned = el === document.activeElement && el !== document.body && el.closest(selector)
                && !el.closest('[inert],[aria-hidden="true"]')
            if (owned && !window.__layout.settled(el)) return false
            // Both outcomes terminate the wait, including the first incorrect focus or final bad rectangle.
            const r = el.getBoundingClientRect()
            const visible = el.checkVisibility({ visibilityProperty: true, opacityProperty: true })
            const ok = owned && visible && r.width > 0 && r.height > 0 && r.right > 0 && r.left < innerWidth
                && r.top < innerHeight && r.bottom > 0
            return { issue: ok ? null : { target: el.outerHTML.slice(0, 240), owned, visible,
                box: [r.x, r.y, r.width, r.height], viewport: [innerWidth, innerHeight] } }
        }""", arg=[target, selector], timeout=remaining(deadline))
        active = result.json_value()['issue']
        result.dispose()
    finally:
        target.dispose()
    assert not active, (page.viewport_size, 'Hidden or lost focus', selector, active)


def check_navigation_resize(page, drawer, workspace, boundary):
    public = drawer == '#public-drawer'
    desktop = '.top-team-select input' if public else 'header .desktop-only[aria-controls]'
    mobile = 'header .mobile-only[aria-expanded]'
    resize_page(page, boundary)
    focus_control(page.locator(desktop).first)
    check_focus(page, desktop)
    resize_page(page, boundary - 1)
    check_focus(page, mobile)
    assert page.locator(drawer).evaluate('el => el.inert'), 'Closed mobile drawer is still tabbable'
    trigger = open_navigation(page, drawer, workspace)
    page.keyboard.press('Tab')
    check_focus(page, drawer)
    page.keyboard.press('Escape')
    assert trigger.get_attribute('aria-expanded') == 'false'
    check_focus(page, mobile)
    open_navigation(page, drawer, workspace)
    resize_page(page, boundary)
    assert not page.locator('.mobile-scrim:visible').count()
    assert not page.locator(workspace).evaluate('el => el.inert')
    check_focus(page, '.top-team-select, .top-links' if public else desktop + ', ' + drawer)
    page.keyboard.press('Tab')
    check_focus(page, 'body')
    assert not page.locator(drawer + '[inert] :focus').count(), 'Tab landed in a hidden drawer'


def check_portal_grid(page, selector, expected):
    columns = page.locator(selector).evaluate_all("""items => {
        const boxes = items.map(el => el.getBoundingClientRect()).filter(r => r.width && r.height)
        return boxes.filter(r => Math.abs(r.top - boxes[0].top) <= 2).length
    }""")
    assert columns == expected, (page.viewport_size, selector, expected, columns)
    assert page.evaluate("""() => [document.documentElement, document.body, document.querySelector('main')]
        .every(el => el.scrollWidth <= el.clientWidth + 1 && el.getBoundingClientRect().right <= innerWidth + 1)
        && document.documentElement.scrollWidth <= innerWidth"""), (page.url, page.viewport_size, 'Page overflow')
    check_text_geometry(page.locator('body'))


def check_responsive(page, app, lang):
    if app == 'control':
        page.goto('https://ui.test/#/accounts')
        page.locator('.page-head .btn-primary').wait_for()
        check_design_probes(page, lang)
        check_navigation_resize(page, '#ops-rail', '.workspace', 901)
        resize_page(page, 1440)
        return
    for route, selector in [('models', '.model-grid .model-card'), ('overview', '.kpi-card'),
                            ('settings', '.settings-grid > .card')]:
        page.goto('https://ui.test/#/' + route)
        page.locator(selector).first.wait_for()
        page.evaluate('document.fonts.ready')
        assert page.locator('html').get_attribute('lang') == lang
        for width in PORTAL_WIDTHS:
            resize_page(page, width)
            expected = 1 if width < 600 else 2 if width < 840 else 3
            if route == 'settings':
                expected = 1 if width < 840 else 2
            elif route == 'overview':
                # At full width the cache-hit card only exists with real data.
                assert page.locator(selector).count() in (3, 4)
                expected = 1 if width < 600 else 2 if width < 1200 else page.locator(selector).count()
            check_portal_grid(page, selector, expected)
            assert page.locator('header .mobile-only[aria-expanded]').first.is_visible() == (width < 1200)
            if route == 'models':
                assert page.locator('.top-team-select').is_visible() == (width >= 1200)
        if route == 'models':
            check_design_probes(page, lang)
            check_navigation_resize(page, '#public-drawer', '.portal-main', 1200)
        elif route == 'overview':
            check_navigation_resize(page, '#portal-drawer', '.main-col', 1200)

    # A focused field that stays visible through a breakpoint keeps both
    # its draft and its focus instead of moving them to the navigation.
    edit = 'Edit contact details' if lang == 'en' else '修改联系方式'
    button = page.locator('.settings-grid').get_by_role('button', name=edit, exact=True)
    button.click()
    email = page.locator('#u-email')
    email.fill('draft@example.test')
    for width in (*reversed(PORTAL_WIDTHS), *PORTAL_WIDTHS):
        resize_page(page, width)
        check_focus(page, '#u-email')
        assert email.input_value() == 'draft@example.test'
        dialog = page.locator('.zw-editor[data-editor-open]')
        assert dialog.evaluate("""el => {
            const r = el.getBoundingClientRect()
            return r.left >= 16 && r.right <= innerWidth - 16 && el.scrollWidth <= el.clientWidth + 1
        }"""), (width, 'Contact editor outside page margins')
        check_alignment(dialog, require=['topLabels'])
    page.keyboard.press('Escape')
    page.locator('#u-email').wait_for(state='hidden')
    assert button.evaluate('el => el === document.activeElement')
    resize_page(page, 1440)


def check_demo(browser, dist, app, width, lang, failures):
    if width == 1440:
        check_scenes(browser, dist, app, width, lang, failures, ['breakpoints'])
    if app == 'portal':
        scenes = ['create', 'edit', 'setup', 'overview', 'playground', 'models', 'guide', 'history', 'support', 'usage', 'settings', 'revoke']
    else:
        # First success, skipping setup and explicit full mode each need independent preferences.
        check_scenes(browser, dist, app, width, lang, failures, ['first-model', 'prepare-internal'])
        for scene in ('skip-internal', 'skip-b2c'):
            check_scenes(browser, dist, app, width, lang, failures, [scene])
        check_scenes(browser, dist, app, width, lang, failures, ['dashboard'])
        scenes = [
            'cost', 'billing', 'accounts', 'catalog', 'settings', 'outbound', 'analytics', 'storage',
            'billing-range', 'related', 'import', 'discovery', 'grants', 'batch', 'ops', 'routing', 'concurrency', 'alerts', 'contacts',
            'pricing', 'rewards', 'observability', 'prepare',
        ]
    check_scenes(browser, dist, app, width, lang, failures, scenes)


def check_scenes(browser, dist, app, width, lang, failures, scenes):
    # Serve only this bundle. No credentials, external requests or running stack are needed.
    def serve(route):
        url = urlsplit(route.request.url)
        path = (dist / (url.path.lstrip('/') or 'index.html')).resolve()
        if url.hostname == 'ui.test' and path.is_relative_to(dist) and path.is_file():
            return route.fulfill(path=path)
        failures.append(f'Unexpected request: {url.path}')
        route.abort()

    page = browser.new_page(locale=lang, viewport={'width': width, 'height': 900 if width == 1440 else 800},
                            device_scale_factor=2, reduced_motion='reduce')
    observe_layout(page)
    observe(page, failures)
    page.route('**/*', serve)
    page.on('pageerror', lambda error: failures.append(str(error)))
    page.on('console', lambda msg: failures.append(msg.text) if msg.type == 'error' else None)
    # Chromium reports ResizeObserver delivery errors on window, even without a pageerror.
    page.expose_function('recordResizeError', lambda error: failures.append(f'{app} {lang} {width} {error}'))
    page.add_init_script("""window.addEventListener('error', event => {
        if (event.message?.startsWith('ResizeObserver')) window.recordResizeError(location.hash + ' ' + event.message)
    })""")
    page.add_init_script(f"localStorage.setItem('llm_{app}_mode','demo')")
    for scene in scenes:
        try:
            page.evaluate('window.__layout?.reset()')
            if scene == 'breakpoints':
                check_responsive(page, app, lang)
            else:
                check_page(page, scene, lang, is_control=app == 'control')
            issues = page.evaluate('window.__taskTrace.issues()')
            assert not issues, issues
            check_button_borders(page, include_defaults=scene == scenes[0])
            print(f'PASS {app} {lang} {width} {scene}')
        except AssertionError as error:
            failures.append(f'{app} {lang} {width} {scene}: {layout_failure(page, error)}')
        except Exception as error:
            # A Playwright timeout bypasses the assertion report. Preserve the original exception.
            print(f'{app} {lang} {width} {scene}: {layout_failure(page, error)}', flush=True)
            raise
    page.close()


def main():
    from playwright.sync_api import sync_playwright

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('app', choices=['portal-fe', 'control-fe'])
    parser.add_argument('dist', type=Path)
    args = parser.parse_args()
    app = args.app.removesuffix('-fe')
    failures = []
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.environ.get('CHROMIUM_BIN'))
        check_probes(browser)
        check_measurement_probes(browser)
        widths = (1440, 1280, 390) if app == 'portal' else (1440, 1280)
        for lang in ['en', 'zh-CN']:
            for width in widths:
                check_demo(browser, args.dist.resolve(), app, width, lang, failures)
        browser.close()
    if failures:
        raise SystemExit('\n'.join(failures))


if __name__ == '__main__':
    main()
