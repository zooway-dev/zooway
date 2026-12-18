"""Check a running all-in-one distribution through its public Nginx listener."""
import argparse
import json
from html.parser import HTMLParser
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
from page_api import page_path, page_reply


class Assets(HTMLParser):
    def __init__(self):
        super().__init__()
        self.modules = []
        self.styles = []

    def handle_starttag(self, tag, attributes):
        fields = dict(attributes)
        if tag == "script" and fields.get("type") == "module":
            self.modules.append(fields["src"])
        if tag == "link" and fields.get("rel") == "stylesheet":
            self.styles.append(fields["href"])


def request(origin, path, status=200, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    headers = {} if data is None else {"Content-Type": "application/json"}
    try:
        reply = urlopen(Request(origin + path, data, headers), timeout=10)
    except HTTPError as error:
        reply = error
    with reply:
        if page_path(path):
            page = page_reply(reply, reply.read())
            assert page["code"] == status, (path, page)
            return reply.headers, json.dumps(page["data"]).encode(), urlsplit(reply.geturl()).path
        assert reply.status == status, (path, reply.status, status)
        return reply.headers, reply.read(), urlsplit(reply.geturl()).path


def check(origin):
    headers, body, _ = request(origin, "/readyz")
    assert json.loads(body) == {"status": "ready", "missing": []} and "no-store" in headers["Cache-Control"]
    assert request(origin, "/")[2] == "/portal/"
    for site in ("/portal/", "/control/"):
        _, page, _ = request(origin, site)
        assets = Assets()
        assets.feed(page.decode())
        assert assets.modules and assets.styles, site
        for asset in assets.modules + assets.styles:
            assert asset.startswith(site + "assets/"), asset
            headers, body, _ = request(origin, asset)
            assert body and headers.get_content_type() != "text/html", asset
        request(origin, site + "assets/standalone-smoke-missing.js", 404)
    headers, page, _ = request(origin, "/portal/v1/api/announcements/active?size=1")
    assert headers.get("X-Request-Id") and isinstance(json.loads(page)["items"], list)
    for path, payload in (("/portal/v1/api/account/me", None), ("/gateway/v1/models", None),
                          ("/admin/v1/api/diagnostics/playground/invoke", {"endpointId": "smoke"}),
                          ("/admin/v1/api/diagnostics/endpoints/smoke/probe", {}),
                          ("/gateway/v1beta/models/test:generateContent", {"contents": [{"parts": [{"text": "hello"}]}]})):
        assert request(origin, path, 401, payload)[0].get("X-Request-Id"), path
    for path in ("/v1/models", "/v1beta/models/test:generateContent", "/api/v1/tasks", "/account/me",
                 "/catalog/models", "/announcements/active", "/diagnostics/playground/invoke",
                 "/internal/metrics", "/internal/observability/summary", "/actuator/env"):
        assert not request(origin, path, 404)[0].get("X-Request-Id"), path


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("origin", help="Public Nginx origin, for example http://127.0.0.1:8080")
    check(parser.parse_args().origin.rstrip("/"))
    print("Both sites, their assets, Control, model authentication and private route isolation passed.")
