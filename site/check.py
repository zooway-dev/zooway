"""Load the built Pages site from disk in Chromium. No request leaves the browser."""
import os
from pathlib import Path
from urllib.parse import unquote, urlsplit

from playwright.sync_api import sync_playwright

DIST = Path(__file__).resolve().parent / "dist"
ORIGIN = "https://pages.test/zooway/"
REPO_LINK = "https://github.com/zooway-dev/zooway/blob/main/"


def local_file(url):
    if not url.startswith(ORIGIN):
        raise ValueError(f"Not under /zooway/: {url}")
    name = unquote(urlsplit(url[len(ORIGIN):]).path)
    path = (DIST / name).resolve()
    if path.is_dir():
        path = path / "index.html"
    if not path.is_relative_to(DIST) or not path.is_file():
        raise ValueError(f"Missing asset or page: {url}")
    return path


def verify_guides(page):
    links = set()
    anchors = {}
    for file in sorted(DIST.glob("**/*.html")):
        route = file.relative_to(DIST).as_posix()
        if route == "404.html" or route.startswith("demo/"):
            continue
        page.goto(ORIGIN + route.removesuffix("index.html"))
        page.locator(".vp-doc h1").first.wait_for()
        translated = route.removeprefix("zh/") if route.startswith("zh/") else "zh/" + route
        switch = page.locator(".VPNavBarTranslations a")
        assert local_file(switch.first.evaluate("el => el.href")) == DIST / translated, route
        anchors[file] = set(page.locator("[id]").evaluate_all("els => els.map(el => el.id)"))
        links.update(page.locator("a[href]").evaluate_all("els => els.map(el => el.href)"))
        page.wait_for_function("Array.from(document.images).every(i => i.complete && i.naturalWidth > 0)")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), route
    assert anchors, "The rendered handbook is missing"
    internal = [url for url in links if urlsplit(url).hostname == "pages.test"]
    for url in internal:
        dest = local_file(url)
        anchor = unquote(urlsplit(url).fragment)
        if anchor and dest in anchors:
            assert anchor in anchors[dest], url
    # VitePress must not rewrite links to GitHub source files (e.g. README.md -> README.html).
    for url in links:
        if url.startswith(REPO_LINK):
            target = unquote(urlsplit(url.removeprefix(REPO_LINK)).path)
            assert (DIST.parents[1] / target).is_file(), url
    for prefix, query in [("", "billing"), ("zh/", "账单")]:
        page.goto(ORIGIN + prefix)
        page.wait_for_function("document.querySelector('.VPNavBarTranslations a')")
        dark = page.locator("html").evaluate("el => el.classList.contains('dark')")
        page.locator(".VPSwitchAppearance:visible").first.click()
        page.wait_for_function("dark => document.documentElement.classList.contains('dark') !== dark", arg=dark)
        demos = page.locator(".try a").evaluate_all("links => links.map(link => link.href)")
        assert demos == [ORIGIN + "demo/portal/", ORIGIN + "demo/control/"], demos
        page.keyboard.press("Control+k")
        page.locator("#localsearch-input").fill(query)
        result = page.locator(".VPLocalSearchBox a.result").first
        result.wait_for()
        target = result.evaluate("el => el.href")
        assert target.startswith(ORIGIN + "zh/") == bool(prefix), target
        result.click()
        page.wait_for_url(target)
        page.locator(".vp-doc h1").first.wait_for()
        assert local_file(target) in anchors
    print(f"Checked {len(anchors)} handbook pages, {len(internal)} distinct local URLs and both local searches")


def verify_demo(page, app, routes):
    # Even an old live-mode preference must never select an API on the public, static origin.
    page.evaluate("app => localStorage.setItem('llm_' + app + '_mode', 'live')", app)
    page.goto(ORIGIN + "demo/" + app + "/")
    page.locator(".page-head h1").first.wait_for()
    for route in routes:
        # Re-create the document to exercise deep links without a warm, already mounted SPA.
        page.goto("about:blank")
        page.goto(ORIGIN + "demo/" + app + "/#/" + route)
        page.locator(".page-head h1").first.wait_for()
        if route == "models":
            page.locator(".model-card").first.wait_for()
        button = page.locator(".language-switch:visible").first
        for language in ["zh-CN", "en"]:
            button.click()
            page.wait_for_function("lang => document.documentElement.lang === lang", arg=language)
            if app == "control" and route == "billing":
                scope = page.get_by_role("radiogroup", name="账单范围" if language == "zh-CN" else "Bill scope")
                scope.wait_for()
                assert scope.get_by_role("radio").count() == 2
                headers = page.locator(".requests-table .el-table__header th")
                headers.nth(6).wait_for()
                names = headers.all_inner_texts()
                assert len(names) == 7 and all(names), names
                assert not page.locator(".billing-ops-tabs, .billing-sub-tabs").count()
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), (app, route, language)
            assert page.url.endswith("#/" + route), page.url
            assert not page.locator(".mode-switch,.mode-pill,.side-mode-mini").count()
        print("Verified demo", app, route, "zh-CN + en")


def main(browser):
    failures = []

    def serve(route):
        try:
            file = local_file(route.request.url)
        except ValueError as error:
            failures.append(str(error))
            return route.abort()
        if route.request.resource_type in ("fetch", "xhr", "eventsource") and "/demo/" in route.request.frame.url:
            failures.append("Unexpected request from the static demo: " + route.request.url)
        route.fulfill(path=file)

    page = browser.new_page(locale="en", viewport={"width": 1440, "height": 900}, reduced_motion="reduce")
    page.set_default_timeout(8000)
    page.on("pageerror", lambda exc: failures.append(str(exc)))
    page.on("console", lambda msg: failures.append(msg.text) if msg.type == "error" else None)
    page.route("**/*", serve)
    try:
        verify_guides(page)
        verify_demo(page, "portal", ["models", "changelog", "overview", "monitoring", "playground",
                                    "keys", "billing", "tasks", "inference", "inbox", "audit", "settings"])
        verify_demo(page, "control", ["dashboard", "analytics", "cost", "cluster", "observability",
                                     "alerts", "catalog", "routing", "concurrency", "outbound", "playground",
                                     "accounts", "pricing", "billing", "growth", "identity", "settings", "storage"])
    finally:
        page.close()
        if failures:
            raise AssertionError(failures[:8])
    print("No console errors, uncaught exceptions or unexpected requests")


if __name__ == "__main__":
    with sync_playwright() as playwright:
        chromium = playwright.chromium.launch(executable_path=os.environ.get("CHROMIUM_BIN"))
        try:
            main(chromium)
        finally:
            chromium.close()
