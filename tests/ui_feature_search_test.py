"""Offline Chromium checks for the admin search, using both local production builds."""
import os
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1] / 'control-fe'
REQUEST = '01abcd78-1456-789a-abcd-0123456789ab'
TRACE = '/observability/requests/'
BOX = '.all-features input[role="combobox"]'
PAGES = {
    'catalog': '接入模型', 'accounts': '门户用户', 'security': '运维账号与权限',
    'pricing': '模型发布报价', 'finance': '全部账单', 'audit': '全链路诊断', 'operations': '告警规则',
}


def console(browser, failures, *, lang='zh-CN', width=1440, scopes=(), preset='full'):
    dist = (ROOT / ('dist' if scopes else 'dist-demo')).resolve()
    page = browser.new_page(locale=lang, viewport={'width': width, 'height': 900}, reduced_motion='reduce')
    page.set_default_timeout(6000)
    page.on('pageerror', lambda error: failures.append(str(error)))
    page.on('console', lambda msg: failures.append(msg.text) if msg.type == 'error' else None)
    page.clock.install()
    session = dict(userId='example', permissions=list(scopes), sitePreset=preset,
                   navigationDefaults=dict(revision='1', pins=[], hidden=['observability'], folds={}),
                   navigationPreferences=dict(revision='1'))
    calls = []

    def serve(route):
        url = urlsplit(route.request.url)
        # Local CI serves root assets. The standalone release build uses /control/assets/.
        asset = url.path.removeprefix('/control/').lstrip('/')
        path = (dist / (asset or 'index.html')).resolve()
        if url.hostname == 'ui.test' and path.is_relative_to(dist) and path.is_file():
            return route.fulfill(path=path)
        if not scopes or url.hostname != 'ui.test' or not url.path.startswith(('/admin/v1/api/', '/portal/v1/api/')):
            failures.append(f'Unexpected request: {url.path}')
            return route.abort()
        endpoint = url.path.split('/api/', 1)[1]
        calls.append('/' + endpoint + ('?' + url.query if url.query else ''))
        data, code, message = {}, 200, ''
        if endpoint == 'auth/session':
            data = session
        elif endpoint.startswith('observability/requests/'):
            data = {'events': [], 'items': []}
            if endpoint.endswith('/inference') and not url.query:
                data['nextCursor'] = '2'
            elif endpoint.endswith(REQUEST):
                code = 404
            elif endpoint.endswith('ba'):
                code, message = 403, 'Permission revoked'
        return route.fulfill(json=dict(code=code, message=message, data=data))

    page.route('**/*', serve)
    if scopes:
        page.add_init_script("sessionStorage.setItem('llm_control_catalog_token', 'example')")
    else:
        page.add_init_script("localStorage.setItem('llm_control_mode', 'demo')")
    page.goto('https://ui.test/#/settings?tab=navigation')
    page.locator('main h1').first.wait_for()
    return page, session, calls


def search(page, query):
    from playwright.sync_api import expect

    page.keyboard.press('Control+k')
    box = page.locator(BOX)
    expect(box).to_be_focused()
    box.fill(query)
    return box


def check_menu(browser, failures, lang, width):
    from playwright.sync_api import expect

    page, _, _ = console(browser, failures, lang=lang, width=width)
    mobile = width == 390
    # Editing remains available in Settings. It must never replace the command list.
    settings = page.locator('.nav-prefs-card')
    settings.locator('.arrange-links .el-collapse-item__header').click()
    pin = settings.locator('[data-pin="catalog.endpoints"]')
    pin.click()
    expect(pin).to_have_attribute('aria-pressed', 'true')
    settings.locator('[data-hide="catalog.endpoints"]').click()
    expect(pin).to_have_count(0)
    if mobile:
        page.locator('.topbar-status button[aria-controls="ops-rail"]:visible').click()
    else:
        page.locator('.topbar-status button[aria-controls="ops-rail"]:visible').click()
        expect(page.locator('.ops-shell')).to_have_class('ops-shell rail-collapsed')
    trigger = page.locator('.feature-entry:visible')
    trigger.click()
    box = page.locator(BOX)
    expect(box).to_be_focused()
    dialog = page.locator('.all-features')
    assert dialog.evaluate("""d => {
        const r = d.getBoundingClientRect()
        const overlay = d.closest('.el-overlay')
        return r.left >= 0 && r.right <= innerWidth && r.bottom <= innerHeight && d.scrollWidth <= d.clientWidth
            && getComputedStyle(overlay).position === 'fixed' && overlay.contains(document.elementFromPoint(1, 1))
    }""")
    expect(dialog.locator('[data-pin], [data-hide], .package-grid')).to_have_count(0)
    first = dialog.locator('.feature-option').first
    expect(first).to_be_visible()
    assert dialog.locator('.feature-option').count() > 1
    assert any(' - ' in text for text in dialog.locator('.feature-label').all_text_contents())
    assert 'UUIDv7' in box.get_attribute('placeholder')
    bounds = dialog.bounding_box()
    for query in (REQUEST[:8], 'Endpoint', REQUEST, ''):
        box.fill(query)
        if query == REQUEST[:8]:
            expect(dialog.locator('.feature-empty')).to_contain_text('UUIDv7')
        current = dialog.bounding_box()
        assert all(abs(bounds[key] - current[key]) <= 1 for key in ('x', 'y', 'height', 'width')), (bounds, current)
    # Changing a long query list must expose its new first match, even from the very bottom.
    box.fill('e')
    box.press('ArrowUp')
    expect(dialog.locator('.feature-option').last).to_be_in_viewport()
    box.fill('a')
    expect(page.locator('#feature-option-0')).to_be_in_viewport()
    box.fill('Endpoint')
    expect(page.locator('#feature-option-0 strong')).to_have_text('Connected models' if lang == 'en' else '接入模型')
    box.dispatch_event('keydown', dict(key='Enter', isComposing=True, bubbles=True))
    expect(box).to_be_focused()
    box.press('ArrowDown')
    expect(box).to_have_attribute('aria-activedescendant', 'feature-option-1')
    box.press('ArrowUp')
    expect(box).to_have_attribute('aria-activedescendant', 'feature-option-0')
    box.press('Tab')
    expect(dialog.locator('.el-dialog__footer button')).to_be_focused()
    page.keyboard.press('Tab')
    expect(dialog.locator('.feature-header button')).to_be_focused()
    page.keyboard.press('Meta+k')
    expect(box).to_be_focused()
    expect(box).to_have_value('Endpoint')
    expect(page.locator('[aria-modal=true]:visible')).to_have_count(1)
    box.press('Escape')
    expect(trigger).to_be_focused()
    if mobile:
        expect(page.locator('.rail.drawer-open')).to_be_visible()
    trigger.click()
    expect(box).to_have_value('')
    box.fill('模型与渠道')
    page.locator('#feature-option-0').click()
    page.wait_for_url('**/#/catalog?tab=endpoints')
    expect(page.locator('main h1').first).to_be_focused()
    if width == 1440:
        field = page.locator('.catalog-actions input').first
        field.fill('draft')
        field.press('Control+k')
        expect(dialog).to_have_count(0)
        page.locator('[data-guide=connect]').first.click()
        wizard = page.locator(':is(dialog[open],.zw-editor[data-editor-open])')
        expect(wizard).to_be_visible()
        page.keyboard.press('Control+k')
        expect(dialog).to_have_count(0)
        page.keyboard.press('Escape')
        expect(wizard).to_have_count(0)
        expect(field).to_have_value('draft')
    search(page, 'req_file_demo').press('Enter')
    page.wait_for_url('**/#/observability?requestId=req_file_demo')
    expect(page.locator('main h1').first).to_be_focused()
    page.goto('https://ui.test/#/dashboard')
    expect(page.locator('.onboarding-shell')).to_be_visible()
    page.keyboard.press('Control+k')
    expect(page.locator('.feature-entry, .all-features')).to_have_count(0)
    page.close()
    print('PASS demo', lang, width)


def check_permissions(browser, failures, scope, preset):
    from playwright.sync_api import expect

    page, session, calls = console(browser, failures, scopes=[scope], preset=preset)
    box = search(page, PAGES[scope])
    expect(page.locator('#feature-option-0 strong')).to_have_text(PAGES[scope])
    box.fill(REQUEST)
    if scope == 'audit':
        expect(page.locator('.feature-option')).to_have_count(1)
        session['permissions'] = ['accounts']
        page.clock.fast_forward(31_000)  # Use the existing session refresh.
    expect(page.locator('.feature-option')).to_have_count(0)
    box.press('Enter')
    expect(box).to_be_focused()
    assert not any('/observability/' in url for url in calls)
    session['userId'] = 'new-operator'
    page.clock.fast_forward(31_000)
    expect(page.locator('.all-features')).to_have_count(0)
    page.keyboard.press('Control+k')
    expect(page.locator('.all-features')).to_have_count(0)
    page.close()
    print('PASS live permissions', scope, preset)


def check_trace(browser, failures, lang):
    from playwright.sync_api import expect

    page, _, calls = console(browser, failures, lang=lang, scopes=['finance', 'audit'], preset='internal')
    box = search(page, 'req_file_demo')
    expect(page.locator('.feature-option')).to_have_count(0)
    box.fill('X-Request-Id: ' + REQUEST)
    expect(page.locator('#feature-option-0 .mono')).to_have_text(REQUEST)
    assert not any('/observability/' in url for url in calls)
    for repeat in range(2):
        if repeat:
            box = search(page, REQUEST)
        with page.expect_request('**' + TRACE + REQUEST + '/archives'):
            box.press('Enter')
        page.wait_for_url('**/#/observability?requestId=' + REQUEST)
        expect(box).to_have_count(0)
        expect(page.locator('main h1').first).to_be_focused()
        empty = 'No trace events found.' if lang == 'en' else '未查到链路事件'
        expect(page.locator('.request-diagnosis')).to_contain_text(empty)
        path = TRACE + REQUEST
        actual = [url for url in calls if url.startswith('/observability/')]
        assert sorted(actual) == sorted([path, path + '/inference', path + '/inference?after=2', path + '/archives']), actual
        calls.clear()
    # Hold the old event response until after the next selection has failed.
    late = REQUEST[:-2] + 'cc'
    held = []
    page.route('**' + TRACE + late, lambda route: held.append(route))
    with page.expect_request('**' + TRACE + late):
        search(page, late).press('Enter')
    expect(page.locator('main h1').first).to_be_focused()
    other = REQUEST[:-2] + 'ba'
    search(page, other).press('Enter')
    expect(page.locator('main [role=alert]').first).to_contain_text('Permission revoked')
    with page.expect_event('requestfinished', predicate=lambda req: req.url.endswith(TRACE + late)):
        held.pop().fulfill(json=dict(code=200, message='', data={'events': []}))
    expect(page.locator('main [role=alert]').first).to_contain_text('Permission revoked')
    assert TRACE + late + '/archives' not in calls
    assert all(url.startswith(TRACE) for url in calls if url.startswith('/observability/'))
    page.close()
    print('PASS live exact lookup', lang)


def main():
    from playwright.sync_api import sync_playwright

    failures = []
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=os.environ.get('CHROMIUM_BIN'))
        for lang in ['zh-CN', 'en']:
            for width in [2560, 1440, 390]:
                check_menu(browser, failures, lang, width)
            check_trace(browser, failures, lang)
        presets = ['internal', 'b2c', 'b2b', 'solo', 'full']
        for i, scope in enumerate(PAGES):
            check_permissions(browser, failures, scope, presets[i % len(presets)])
        browser.close()
    assert not failures, failures


if __name__ == '__main__':
    main()
