"""Local, offline Playwright assertions. These probes run before the application loads."""
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


def observe(page, failures):
    def dismiss(dialog):
        if dialog.type in ('alert', 'prompt', 'confirm'):
            failures.append('native ' + dialog.type)
        dialog.dismiss()

    page.on('dialog', dismiss)
    page.add_init_script(path=Path(__file__).with_name('ui_observer.js'))


@contextmanager
def same_dialog(page, dialog):
    """A child step must stay in its original element and document, including between clicks."""
    dialog.evaluate('el => window.__taskTrace.start(el)')
    url = page.url
    issues = set()

    def check_frame(frame):
        if frame == page.main_frame and frame.url != url:
            issues.add('address')

    def popup(child):
        issues.add('unexpected window')
        child.close()

    page.on('framenavigated', check_frame)
    page.on('popup', popup)
    try:
        yield
    finally:
        page.remove_listener('framenavigated', check_frame)
        page.remove_listener('popup', popup)
        issues.update(page.evaluate('window.__taskTrace?.finish() ?? ["new document"]'))
    assert not issues, sorted(issues)


def marked(button, label, route=None, **params):
    assert button.is_visible() and button.is_enabled(), label
    assert button.evaluate("""(el, label) => {
        const icon = el.querySelector('svg.lucide-arrow-up-right, svg.lucide-external-link')
        return (el.getAttribute('aria-label') || el.innerText).includes(label)
          && icon?.checkVisibility({opacityProperty: true, visibilityProperty: true})
          && icon.getBoundingClientRect().width > 0 && icon.getBoundingClientRect().height > 0
    }""", label), 'Missing visible destination or exit marker: ' + label
    if route:
        assert button.get_attribute('target') == '_blank', 'Management page would discard the draft: ' + label
        href = button.get_attribute('href')
        assert href and href.startswith('#/'), 'Expected same-site navigation: ' + label
        check_destination(href, route, params)


def check_destination(url, route, params):
    path, _, query = urlsplit(url).fragment.partition('?')
    actual = parse_qs(query, keep_blank_values=True)
    expected = {key: [value] for key, value in params.items()}
    assert path == '/' + route and actual == expected, 'Wrong destination context'


def leave_for(button, label, route, params):
    marked(button, label)
    page = button.page
    button.click()
    page.wait_for_function("name => location.hash.split('?')[0] === '#/' + name", arg=route)
    check_destination(page.url, route, params)
    page.locator(':is(dialog[open],.zw-editor[data-editor-open])').wait_for(state='hidden')


def check_delivery_step(panel, step):
    # Count the actual forms. Several stay mounted to preserve unsaved input.
    forms = {'specs': '.prepare-limits', 'purchase': '.pricing-preparation',
             'diagnostic': '.diagnostic-setup', 'probe': '.confirmation',
             'grant': '.grant-editor', 'team': 'form', 'scope': '.alert-warn'}
    visible = panel.locator('.panel-content > :is(' + ','.join(forms.values()) + '):visible')
    assert visible.count() == 1 and visible.evaluate('(el, selector) => el.matches(selector)', forms[step]), step


def check_expansion_probe(page):
    # Exercise the same form as the pricing editor, including a second reveal
    # above the button even when aria-controls points to a correct panel.
    trigger = '<button aria-expanded="false" aria-controls="extra">More</button>'
    body = '<div id="extra" hidden><input></div>'
    for case, markup, problem in (
        ('down', trigger + body, None),
        ('up', body + trigger, 'must open below'),
        ('reversed', '<section style="display:flex;flex-direction:column-reverse">' + trigger + body + '</section>', 'must open below'),
        ('transform', trigger + '<div id="extra" style="transform:translateY(-48px)" hidden>Fields</div>', 'must open below'),
        ('extra', '<p hidden>Something else</p>' + trigger + body, 'pushed its trigger'),
        ('editor-extra', '<div class="zw-editor" data-editor-open style="position:relative">' +
         '<p hidden>Extra</p>' + trigger + body + '</div>', 'pushed its trigger'),
        ('popover', '<div id="extra" popover>Options</div>' + trigger, None),
        ('details', '<details><summary>More</summary><p>Fields</p></details>', None),
        ('scroll', '<div style="height:55px;overflow:auto"><div style="height:22px"></div>' + trigger + body + '</div>', None),
        ('keyboard', trigger + body, None),
        ('row-up', '<table><tbody><tr hidden id="extra"><td>Details</td></tr><tr><td>' +
         trigger + '</td></tr></tbody></table>', 'must open below'),
        ('aside-up', '<aside hidden id="extra">Filters</aside>' + trigger, 'must open below'),
        ('plain', trigger + body, None),
        ('late-up', body + trigger, 'must open below'),
        ('late-down', trigger + body, None),
    ):
        page.goto('https://ui.test/check?expand=' + case)
        container = 'main' if case in ('plain', 'aside-up', 'late-up', 'late-down', 'editor-extra') else 'dialog'
        page.evaluate('html => document.body.innerHTML = html', f'<{container}>{markup}</{container}>')
        page.evaluate("""delayed => {
            document.querySelector('dialog')?.showModal()
            const button = document.querySelector('button')
            if (button) button.onclick = async () => {
                if (delayed) await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))
                button.setAttribute('aria-expanded', 'true')
                const content = document.getElementById('extra')
                if (content.hasAttribute('popover')) return content.showPopover()
                document.querySelectorAll('[hidden]').forEach(el => el.hidden = false)
                content.scrollIntoView({block:'nearest'})
            }
        }""", case.startswith('late-'))
        if case == 'keyboard':
            page.locator('button').press('Enter')
        else:
            page.locator('button,summary').click()
        if case == 'details':
            page.locator('details[open] p').wait_for()
        else:
            page.locator('#extra').wait_for()
        issues = page.evaluate('window.__taskTrace.issues()')
        if problem:
            assert any(problem in text for text in issues), (case, issues)
        else:
            assert not issues, (case, issues)


def check_probes(browser):
    """Exercise the instrumentation on deliberate same-tick failures and valid controls."""
    page = browser.new_page()
    failures = []
    observe(page, failures)
    page.route('**/*', lambda r: r.fulfill(content_type='text/html', body="""
      <main><section id="view"><header class="page-head">Current page</header></section>
      <dialog id="task"><button>Next</button><details>Options</details><div popover id="menu"></div></dialog>
      <dialog id="other"></dialog><div class="zw-editor" id="editor"></div></main>
      <script>document.querySelector('#task').showModal()</script>"""))
    task = page.locator('#task')
    check_expansion_probe(page)
    cases = [
        ("task.querySelector('details').open = true; menu.showPopover(); menu.hidePopover()", None),
        ("task.toggleAttribute('open', true); task.setAttribute('open',''); history.replaceState({},'',location.href)", None),
        ("task.querySelector('button').textContent = 'Back'", None),
        ("history.replaceState({scroll: 12}, '', location.href)", None),
        ("history.pushState({}, '', '#/other'); history.replaceState({}, '', '#/catalog')", 'address'),
        ("location.hash = '/else'; location.hash = '/catalog'", 'address'),
        ("history.replaceState({}, '', '#/catalog?tab=next'); history.replaceState({}, '', '#/catalog')", 'address'),
        ("task.close(); task.showModal()", 'lost original dialog'),
        ("task.removeAttribute('open'); task.setAttribute('open','')", 'lost original dialog'),
        ("task.remove(); document.querySelector('main').append(task)", 'lost original dialog'),
        ("view.replaceWith(view.cloneNode(true))", 'lost original page'),
        ("other.show(); other.close()", 'stack'),
        ("other.open = true; other.open = false", 'stack'),
        ("editor.setAttribute('data-editor-open','true'); editor.removeAttribute('data-editor-open')", 'stack'),
    ]
    for index, (action, expected) in enumerate(cases):
        page.goto('https://ui.test/check?case=' + str(index) + '#/catalog')
        assert page.evaluate("!!window.navigation?.currentEntry"), 'Navigation API required in Chromium'
        try:
            with same_dialog(page, task):
                task.evaluate('task => {' + action + '}')
        except AssertionError as error:
            assert expected and expected in error.args[0], (action, error)
        else:
            assert expected is None, action
    for action, expected in [('reload', 'new document'), ('hide', 'hidden dialog')]:
        page.goto('https://ui.test/check?case=' + action + '#/catalog')
        try:
            with same_dialog(page, task):
                if action == 'reload':
                    page.reload()
                else:
                    task.evaluate("el => { el.hidden = true; el.style.visibility = 'hidden' }")
                    page.wait_for_function("() => window.__taskTrace.issues().includes('hidden dialog')")
        except AssertionError as error:
            assert expected in error.args[0], (action, error)
        else:
            raise AssertionError(action)
    page.goto('https://ui.test/check?case=exit#/catalog')
    assert not failures
    page.evaluate("confirm(''); window['pro' + 'mpt'](''); alert('')")
    assert failures == ['native confirm', 'native prompt', 'native alert']
    button = task.locator('button')
    for icon in ('', '<svg hidden class="lucide-external-link" style="display:none"></svg>',
                 '<svg style="opacity:0" class="lucide-arrow-up-right"></svg>'):
        button.evaluate("(b,icon) => b.innerHTML = 'Next' + icon", icon)
        try:
            marked(button, 'Next')
        except AssertionError as error:
            assert 'exit marker' in str(error)
        else:
            raise AssertionError('Unmarked exit accepted')
    button.evaluate("""b => {
        b.innerHTML = 'Next<svg class="lucide-arrow-up-right" height="14" width="14"></svg>'
        b.onclick = () => {b.closest('dialog, .zw-editor').close(); location.hash = '/target?model=one'}
    }""")
    try:
        leave_for(button, 'Next', 'target', {'model': 'two'})
    except AssertionError as error:
        assert 'Wrong destination' in str(error)
    else:
        raise AssertionError('Wrong destination accepted')
    task.evaluate("el => {location.hash = '/catalog'; el.showModal()}")
    leave_for(button, 'Next', 'target', {'model': 'one'})
    page.set_content("""<section><div class="panel-content">
        <div class="prepare-limits" hidden>Previous draft</div>
        <div class="pricing-preparation"><form>Current price</form></div>
        </div></section>""")
    panel = page.locator('section')
    check_delivery_step(panel, 'purchase')
    panel.locator('.prepare-limits').evaluate('el => el.hidden = false')
    try:
        check_delivery_step(panel, 'purchase')
    except AssertionError as error:
        assert error.args == ('purchase',)
    else:
        raise AssertionError('Two visible delivery steps accepted')
    page.close()


def check_icon_tip(button):
    """Use the app's real icon, including SVG pointer targets inside a modal."""
    page = button.page
    assert button.get_attribute('aria-label') and not button.evaluate("el => el.closest('[title]')?.title")
    label = button.get_attribute('data-tip') or button.get_attribute('aria-label')
    tip = page.locator('.icon-tip[role="tooltip"]')
    button.hover()
    tip.wait_for(state='visible')
    assert tip.inner_text() == label
    assert tip.evaluate("""el => {
        const box = el.getBoundingClientRect()
        return box.left >= 0 && box.top >= 0 && box.right <= innerWidth && box.bottom <= innerHeight
    }""")
    page.mouse.move(1, 1)
    tip.wait_for(state='hidden')
    # Switch to keyboard navigation, then check that focus itself renders the tip synchronously.
    button.evaluate('el => el.blur()')
    page.keyboard.press('Tab')
    assert button.evaluate("""(el, label) => {
        el.focus({preventScroll: true})
        return document.querySelector('.icon-tip')?.textContent === label
    }""", label)
    button.evaluate('el => el.blur()')
    assert not tip.count()
