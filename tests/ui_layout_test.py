"""Check bilingual layouts on the real, locally built Demo pages in headless Chromium."""
import argparse
import json
import os
from pathlib import Path
from urllib.parse import urlsplit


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


def check_alert_channels(page):
    page.locator('.alerts-rules-table tbody tr .btn').first.click()
    chip = page.locator('dialog[open] button.badge.channel-chip').first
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


def clipped_labels(field):
    # Native controls can clip a selected option or placeholder even when scrollWidth is unchanged.
    return field.evaluate("""el => {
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


def check_field_text(fields):
    fields.first.wait_for()
    clipped = [text for field in fields.all() for text in clipped_labels(field)]
    assert not clipped, f'Local clipping in selects or placeholders: {clipped}'


def check_budget(dialog):
    row = dialog.locator('select:has(option[value="monthly"])').locator('..')
    row.wait_for()
    fields = row.locator('select, input')
    assert fields.count() == 3, 'Missing budget fields'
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
    search = dialog.locator('.search-input')
    clipped = clipped_labels(search)
    save = dialog.get_by_role('button', name='Save grants' if lang == 'en' else '保存授权', exact=True)
    lines = save.locator('span').evaluate("""label => {
        const range = document.createRange()
        range.selectNodeContents(label)
        return range.getClientRects().length
    }""")
    assert not clipped and lines == 1, f'Clipped member search: {clipped}, save button lines: {lines}'


def check_tabs(page):
    tabs = page.locator('.billing-ops-tabs')
    layout = tabs.evaluate("""bar => {
        const tabs = [...bar.querySelectorAll('.tab-btn')]
        return [tabs.length, new Set(tabs.map(t => t.offsetTop)).size, bar.scrollWidth - bar.clientWidth]
    }""")
    assert layout == [12, 1, 0], f'Billing tab count, rows and overflow: {layout}'


def check_quick_start(page):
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


def check_catalog(page, lang):
    actions = page.locator('.catalog-actions')
    tabs = page.locator('.catalog-tabs .tab-btn')
    assert actions.count() == 1, 'No tab-specific toolbar'
    assert actions.evaluate("""e => e.getBoundingClientRect().top >=
        document.querySelector('.catalog-tabs').getBoundingClientRect().bottom"""), 'Toolbar above tabs'
    names = (['Add Public model', 'Add Endpoint', 'Add Model', 'Add Provider', 'Add Vendor'] if lang == 'en'
             else ['新增公开模型', '新增接入点', '新增模型', '新增供应商', '新增模型厂商'])
    for i, name in enumerate(names):
        tabs.nth(i).click()
        label, suffix = tabs.nth(i).inner_text().rsplit(' (', 1)
        assert label and suffix.endswith(')') and suffix[:-1].isdigit(), 'Inconsistent entity count'
        actions.get_by_role('button', name=name, exact=True).click()
        page.locator('dialog[open]').get_by_role('heading', name=name, exact=True).wait_for()
        page.keyboard.press('Escape')
        page.locator('dialog[open]').wait_for(state='hidden')
    for i in (5, 6, 7):
        tabs.nth(i).click()
        assert actions.locator('input, .btn-primary').count() == 0
    page.get_by_text('Only prepaid teams using official Kimi' if lang == 'en' else '仅预付团队使用 Kimi 官方').wait_for()


def check_related_creation(page):
    # Only the isolated Demo exercises Save. Never submit the parent publication.
    page.locator('.catalog-tabs .tab-btn').first.click()
    page.locator('.catalog-actions .btn-primary').click()
    dialog = page.locator('dialog[open]')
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
    assert not rows.first.locator('input').is_checked()

    dialog.locator('[data-create="models"]').click()
    dialog.locator('#model-display-name').fill('Draft model')
    dialog.locator('[data-create="vendors"]').click()
    dialog.locator('#vendor-name').wait_for()
    page.keyboard.press('Escape')
    assert dialog.locator('#model-display-name').input_value() == 'Draft model'
    dialog.locator('.editor-back').click()
    assert 'qwen4-max' in picker.inner_text()
    dialog.locator('[data-create="endpoints"]').click()
    dialog.locator('[data-create="providers"]').wait_for()
    assert 'qwen4-max' in dialog.locator('.picker-trigger:disabled').inner_text()
    assert dialog.locator('.modal-body').evaluate('el => el.scrollWidth <= el.clientWidth')
    dialog.locator('.form-grid input').first.fill('new-endpoint')
    dialog.locator('.modal-footer .btn-primary').click()
    dialog.locator('.candidate-heading').wait_for()
    assert rows.count() == 2 and 'new-endpoint' in rows.last.inner_text()
    check_overrides(page, dialog)
    assert draft.input_value() == 'draft/public-model'
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def pick(page, trigger, term):
    trigger.click()
    panel = page.locator('.picker-panel:popover-open')
    search = panel.locator('[role="combobox"]:focus')
    search.fill(term)
    panel.get_by_role('option').filter(has_text=term).first.wait_for()
    assert panel.evaluate('e => e.getBoundingClientRect().left >= 0 && e.getBoundingClientRect().right <= innerWidth')
    search.press('Enter')
    panel.wait_for(state='hidden')
    assert trigger.evaluate('e => document.activeElement === e'), 'Picker lost keyboard focus'


def check_allowlist(dialog):
    dialog.locator('.field > label > input[type="checkbox"]').last.check()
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
    scope.locator('.allowlist-tools input').check()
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
    dialog = page.locator('dialog[open]')
    copy = dialog.get_by_role('button', name='Copy model name' if lang == 'en' else '复制模型名', exact=True)
    copy.click()
    done = dialog.locator('.modal-footer').get_by_role('button', name='Copied' if lang == 'en' else '已复制', exact=True)
    done.locator('svg.lucide-check').wait_for()
    assert page.evaluate('window.copiedId') == model
    copy.wait_for()
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def check_teams(page):
    trigger = page.locator('.top-team-select')
    if page.viewport_size['width'] < 768:
        assert not trigger.is_visible(), 'Desktop team selector in mobile header'
        page.locator('header .mobile-only[aria-expanded]').click()
        trigger = page.locator('#mobile-active-team')
    trigger.click()
    panel = page.locator('.picker-panel:popover-open')
    search = panel.locator('[role="combobox"]:focus')
    search.fill('NO-SUCH-TEAM')
    search.press('Enter')
    panel.locator('.picker-empty').wait_for()
    search.fill('ACME')
    options = panel.get_by_role('option')
    assert options.count() == 2 and panel.locator('.badge').count() == 2
    search.press('Escape')
    assert trigger.evaluate('e => e === document.activeElement')


def check_playground(page):
    prompt = page.locator('.pg-input-bar textarea')
    prompt.fill('Keep my draft')
    pick(page, page.locator('#playground-model'), 'deepseek-flash')
    page.locator('.pg-debug-toggle').click()
    page.locator('#playground-demo-key').click()
    search = page.locator('.picker-panel:popover-open [role="combobox"]:focus')
    search.press('Escape')
    assert prompt.input_value() == 'Keep my draft'


def check_setup(page):
    page.locator('table tbody tr .btn-sm[title]:not([aria-label])').nth(1).click()
    dialog = page.locator('.client-drawer[open]')
    pick(page, dialog.locator('.picker-trigger'), 'deepseek-flash')
    assert 'deepseek-flash' in dialog.locator('pre').first.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def check_import(page):
    page.locator('.catalog-tabs .tab-btn').nth(6).click()
    fields = page.locator('.import-fields')
    pick(page, fields.locator('.picker-trigger').first, 'bailian-beijing')
    pick(page, fields.locator('.picker-trigger').last, 'qwen4-max')
    generator = fields.locator('..')
    keys = generator.locator('textarea')
    keys.fill('example-placeholder')
    for kind in ('providers', 'models'):
        add = fields.locator(f'[data-create="{kind}"]')
        add.click()
        page.locator('dialog[open] .modal-footer').wait_for()
        page.keyboard.press('Escape')
        page.locator('dialog[open]').wait_for(state='hidden')
        assert add.evaluate('e => document.activeElement === e')
        assert keys.input_value() == 'example-placeholder'
    generator.locator('.btn-soft').click()
    page.locator('.import-report > .badge-ok').wait_for()
    assert keys.input_value() == 'example-placeholder'
    page.locator('.catalog-tabs .tab-btn').first.click()
    page.locator('.catalog-tabs .tab-btn').nth(6).click()
    assert keys.input_value() == '', 'Unsaved key retained after leaving the tab'


def check_discovery(page):
    page.locator('.catalog-tabs .tab-btn').nth(3).click()
    provider = page.locator('table tbody tr').filter(has_text='bailian-beijing').first
    provider.locator('button.btn-soft').first.click()
    dialog = page.locator('dialog[open]').first
    selected = dialog.locator('input[aria-label="qwen4-max"]')
    selected.check()
    add = dialog.locator('[data-create="models"]')
    add.click()
    page.locator('#model-display-name').wait_for()
    page.keyboard.press('Escape')
    page.locator('#model-display-name').wait_for(state='hidden')
    assert selected.is_checked() and add.evaluate('e => document.activeElement === e')
    dialog.locator('input[aria-label="text-embedding-v4"]').check()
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
    support_label = panel.locator('a').last.inner_text()
    suffix = '' if lang == 'en' else '.zh-CN'
    assert panel.locator('a').evaluate_all('xs => xs.map(x => x.href.split("/").pop())') == [
        f'quickstart-api{suffix}.md#{chapter}' for chapter in ('first-request', 'first-bill', 'support')] + ['support']
    panel.locator('.guide-steps summary').click()
    assert panel.locator('.guide-steps li:visible').count() == 3
    panel.locator('.guide-steps summary').click()
    panel.locator('.btn-primary').click()
    pick(page, page.locator('#guide-model'), 'deepseek-flash')
    tip.locator('.guide-next').click()
    prompt = page.locator('.pg-input-bar textarea')
    prompt.wait_for()
    assert 'deepseek-flash' in page.locator('#playground-model').inner_text()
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
    assert support_label == ('Contact support' if lang == 'en' else '联系支持'), f'Support link reads {support_label}'


def check_history(page):
    page.locator('#monitor-key-search').fill('no-such-key')
    page.goto('http://ui.test/#/inference')
    page.get_by_role('tab').nth(1).click()
    page.locator('#archive-key-picker').wait_for()
    manual = page.locator('#archive-key-id')
    historical = '00000000-0000-4000-8000-000000000123'
    manual.fill(historical)
    assert manual.input_value() == historical
    page.goto('http://ui.test/#/audit')
    page.locator('#audit-actor-picker').wait_for()
    actor = page.locator('#audit-user-id')
    actor.fill(historical)
    assert actor.input_value() == historical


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
    dialog.get_by_role('button', name='Add protocol override' if lang == 'en' else '添加协议覆盖', exact=True).click()
    route = dialog.locator('.protocol-controls')
    route.locator('select').select_option('openai-chat')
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
    page.locator('.catalog-tabs .tab-btn').nth(7).click()
    fields = page.locator('.picker-trigger:visible')
    assert fields.nth(1).is_disabled() and fields.nth(2).is_disabled()
    pick(page, fields.first, DEMO_TEAM)
    assert fields.first.inner_text().endswith(' · ' + DEMO_TEAM)
    assert fields.first.get_attribute('title') == fields.first.inner_text()
    pick(page, fields.nth(1), 'kimi-k3.1-pro')
    pick(page, fields.nth(2), 'kimi-k31-pro-batch')
    pick(page, fields.first, OTHER_TEAM)
    assert 'kimi-k3.1-pro' not in fields.nth(1).inner_text() and fields.nth(2).is_disabled()


def check_grant_drafts(page):
    page.locator('table.data-table tbody tr .btn-primary').first.click()
    parent = page.locator('dialog.modal-lg[open]')
    grants = parent.locator('.grant-editor')
    grants.locator('.grant-controls > button[aria-expanded]').click()
    draft = grants.locator('textarea')
    draft.fill('wan3.0-video,unmatched-id')
    grants.locator('.paste-models button').first.click()
    grants.locator('.paste-models [role="alert"]').wait_for()
    assert draft.input_value() == 'unmatched-id'
    assert grants.locator('.btn-primary').is_disabled()
    selected = grants.locator('.grant-list button').all_text_contents()
    assert selected.count('wan3.0-video') == 1
    assert grants.locator('.grant-list button').evaluate_all("""chips => chips.every(chip => {
        const style = getComputedStyle(chip)
        return style.borderTopStyle === 'solid' && style.borderTopWidth === '1px' &&
            style.borderTopColor === getComputedStyle(chip.closest('.grant-editor').querySelector('.grant-effective')).borderTopColor
    })"""), 'Selected grants must use the panel border, not a native button bevel'
    member = parent.locator('.member-choice .picker-trigger')
    pick(page, member, 'lin.wang')
    assert member.inner_text().startswith('lin.wang · ')
    parent.locator('[data-create="users"]').click()
    child = page.locator('dialog[open]').last
    child.locator('input[type=password]').wait_for()
    page.keyboard.press('Escape')
    page.locator('dialog[open] input[type=password]').wait_for(state='hidden')
    assert draft.input_value() == 'unmatched-id'
    assert 'lin.wang' in parent.locator('.member-choice').inner_text()
    assert grants.locator('.grant-list button').all_text_contents() == selected
    page.keyboard.press('Escape')
    parent.wait_for(state='hidden')


def check_ops_draft(page):
    prompt = page.locator('#ops-prompt')
    prompt.fill('Keep this request draft')
    target = page.locator('.ops-pg-body .picker-trigger').first
    pick(page, target, 'bl-qwen4-max')
    page.locator('.ops-pg-tabs').first.locator('.tab-btn').last.click()
    pick(page, target, 'kimi-k3.1-pro')
    page.locator('.ops-pg-tabs .tab-btn').first.click()
    assert prompt.input_value() == 'Keep this request draft' and 'bl-qwen4-max' in target.inner_text()


def check_pool(page):
    page.locator('.btn-primary:visible').first.click()
    dialog = page.locator('dialog[open]')
    fields = dialog.locator('.picker-trigger')
    pick(page, fields.first, DEMO_TEAM)
    assert fields.first.inner_text().endswith(' · ' + DEMO_TEAM)
    assert fields.first.get_attribute('title') == fields.first.inner_text()
    pick(page, fields.nth(1), 'deepseek-v4-pro')
    dialog.locator('#routing-api').select_option('openai-chat')
    choose_multiple(page, fields.last, ['bl-deepseek-v4-pro-0813', 'ark-deepseek-v4-pro-ga-260813'])
    rows = dialog.locator('.member-order li')
    assert rows.count() == 2
    rows.last.locator('button').first.click()
    assert 'ark-deepseek-v4-pro-ga-260813' in rows.first.inner_text()
    assert 'bl-deepseek-v4-pro-0813' in rows.last.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


def check_concurrency(page):
    page.locator('.btn-primary:visible').first.click()
    dialog = page.locator('dialog[open]')
    choose_multiple(page, dialog.locator('.picker-trigger'), ['bl-qwen4-max'])
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    page.locator('.tabs .tab-btn').nth(1).click()
    page.locator('.btn-primary:visible').first.click()
    fields = dialog.locator('.picker-trigger')
    pick(page, fields.first, DEMO_TEAM)
    assert fields.first.inner_text().endswith(' · ' + DEMO_TEAM)
    assert fields.first.get_attribute('title') == fields.first.inner_text()
    dialog.locator('#customer-scope').select_option('public_model')
    pick(page, fields.last, 'kimi-k3.1-pro')
    dialog.locator('#customer-scope').select_option('endpoint')
    assert 'kimi-k3.1-pro' not in fields.last.inner_text()
    pick(page, fields.last, 'bl-qwen4-max')
    pick(page, fields.first, OTHER_TEAM)
    assert 'bl-qwen4-max' not in fields.last.inner_text()
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')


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
    expected = 1 if page.viewport_size['width'] < 448 else 3
    assert panel.evaluate("""(el, expected) => {
        const box = el.getBoundingClientRect()
        const strip = el.querySelector('.support-strip').getBoundingClientRect()
        const rows = [...el.querySelectorAll('.support-card')].map(c => c.getBoundingClientRect())
        return box.left >= 0 && box.right <= innerWidth && rows.every(r => r.top === rows[0].top)
            && rows.filter(r => r.left >= strip.left - 1 && r.right <= strip.right + 1).length === expected
    }""", expected)
    page.mouse.move(1, 550)
    panel.wait_for(state='hidden')
    trigger.press('Enter')
    panel.wait_for()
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
    assert size.get_attribute('max') == '1000'  # Crop the original rather than the 768px thumbnail.
    assert dialog.evaluate('el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth')
    size.fill('400')
    surface = dialog.locator('.crop-surface')
    frame = surface.locator('.selection')
    assert frame.evaluate("el => el.style.left === '30%' && el.style.width === '40%'")
    surface.press('Shift+ArrowRight')
    assert frame.evaluate("el => el.style.left === '31%' && el.style.top === '30%'")
    page.keyboard.press('Escape')
    dialog.wait_for(state='hidden')
    assert thumbnail.get_attribute('src') == source and not editor.locator('.restore-image').count()
    editor.locator('.crop-image').click()
    size.fill('400')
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
    editor.locator('.expanded .visibility input').uncheck()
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
    page.locator('#crop-size').wait_for()
    assert page.locator('#crop-size').get_attribute('max') == '768'
    page.keyboard.press('Escape')
    page.locator('.crop-dialog').wait_for(state='hidden')


def check_page(page, scene, lang):
    route = {'create': 'keys', 'edit': 'keys', 'setup': 'keys', 'related': 'catalog',
             'import': 'catalog', 'discovery': 'catalog', 'batch': 'catalog', 'grants': 'accounts',
             'billing-range': 'billing?from=2026-12-12T11:30:00Z&to=2026-12-19T11:30:00Z',
             'guide': 'overview', 'history': 'monitoring', 'ops': 'playground',
             'support': 'models', 'contacts': 'settings?tab=site', 'rewards': 'billing'}.get(scene, scene)
    page.goto('http://ui.test/#/' + route)
    page.locator('.language-switch:visible').first.wait_for()
    page.evaluate('document.fonts.ready')
    assert page.locator('html').get_attribute('lang') == lang
    if scene == 'models':
        check_copy_model(page, lang)
        check_teams(page)
    elif scene == 'support':
        check_support(page, lang)
    elif scene == 'contacts':
        check_support_editor(page)
    elif scene == 'overview':
        pick(page, page.locator('.example-model'), 'deepseek-flash')
        check_quick_start(page)
    elif scene == 'playground':
        check_playground(page)
    elif scene == 'setup':
        check_setup(page)
    elif route == 'keys':
        if scene == 'create':
            page.locator('.page-head .btn-primary').click()
        else:
            title = 'Edit safeguards' if lang == 'en' else '配置安全护栏'
            page.locator(f'button[aria-label="{title}"]:enabled').first.click()
        dialog = page.locator('dialog[open]')
        try:
            check_budget(dialog)
            check_allowlist(dialog)
        finally:
            page.keyboard.press('Escape')
            dialog.wait_for(state='hidden')
    elif scene == 'accounts':
        page.locator('table.data-table tbody tr .btn-primary').first.click()
        check_grants(page.locator('dialog[open]'), lang)
    elif scene == 'cost':
        check_donut(page)
    elif scene == 'billing':
        page.locator('.billing-ops-tabs .tab-btn').nth(1).click()
        check_tabs(page)
    elif scene == 'rewards':
        tabs = page.locator('.billing-ops-tabs')
        tabs.get_by_role('button', name='Referrals' if lang == 'en' else '邀请返佣').click()
        check_field_text(page.locator('select:has(option[value="first_recharge"])'))
        check_field_text(page.locator('.inviter-filter'))
        tabs.get_by_role('button', name='Check-in' if lang == 'en' else '签到赠金').click()
        check_field_text(page.locator('.checkin-fields :is(select, input[placeholder])'))
    elif scene == 'pricing':
        page.get_by_role('button', name='Upstream price sync' if lang == 'en' else '上游盯价同步').click()
        fields = page.locator(':is(.sync-form-grid, .sync-target-adder) :is(select, input[placeholder]):visible')
        check_field_text(fields)
        size = page.viewport_size
        if size['width'] == 1280:
            # Measure the narrowest four-column layout as well.
            try:
                page.set_viewport_size(dict(size, width=1151))
                check_field_text(fields)
            finally:
                page.set_viewport_size(size)
    elif scene == 'observability':
        check_field_text(page.locator('.filter-panel input[placeholder]:visible'))
    elif scene == 'billing-range':
        trigger = page.locator('.trp-trigger.absolute')
        trigger.wait_for()
        label = trigger.locator('.trp-label')
        assert label.get_attribute('title') == label.inner_text() and label.inner_text()
        buttons = page.locator('.trp-group .trp-step')
        assert buttons.count() == 2
        assert buttons.evaluate_all("""xs => xs.every(el => {
            const r = el.getBoundingClientRect()
            return r.left >= 0 && r.right <= innerWidth && r.width >= 28
        })"""), 'Billing time controls clipped'
    elif scene == 'catalog':
        check_catalog(page, lang)
    elif scene == 'related':
        check_related_creation(page)
    elif scene == 'import':
        check_import(page)
    elif scene == 'discovery':
        check_discovery(page)
    elif scene == 'guide':
        check_first_bill(page, lang)
    elif scene == 'history':
        check_history(page)
    elif scene == 'grants':
        check_grant_drafts(page)
    elif scene == 'batch':
        check_batch_choices(page)
    elif scene == 'ops':
        check_ops_draft(page)
    elif scene == 'routing':
        check_pool(page)
    elif scene == 'concurrency':
        check_concurrency(page)
    elif scene == 'alerts':
        check_alert_channels(page)
    assert page.evaluate('document.documentElement.scrollWidth <= innerWidth'), 'Horizontal overflow'


def check_demo(browser, dist, app, width, lang, failures):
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
    page.set_default_timeout(6000)
    page.route('**/*', serve)
    page.on('pageerror', lambda error: failures.append(str(error)))
    page.on('console', lambda msg: failures.append(msg.text) if msg.type == 'error' else None)
    page.add_init_script(f"localStorage.setItem('llm_{app}_mode','demo')")
    if app == 'portal':
        scenes = ['create', 'edit', 'setup', 'overview', 'playground', 'models', 'guide', 'history', 'support']
    else:
        scenes = ['billing-range', 'related', 'import', 'discovery', 'grants', 'batch', 'ops', 'routing', 'concurrency', 'alerts', 'contacts']
        scenes.extend(['pricing', 'rewards', 'observability'])
        if width >= 1280:
            scenes = ['cost', 'billing', 'accounts', 'catalog', *scenes]
    for scene in scenes:
        try:
            check_page(page, scene, lang)
            check_button_borders(page, include_defaults=scene == scenes[0])
            print(f'PASS {app} {lang} {width} {scene}')
        except AssertionError as error:
            failures.append(f'{app} {lang} {width} {scene}: {error}')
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
        for lang in ['en', 'zh-CN']:
            for width in (1440, 1280, 390):
                check_demo(browser, args.dist.resolve(), app, width, lang, failures)
        browser.close()
    if failures:
        raise SystemExit('\n'.join(failures))


if __name__ == '__main__':
    main()
