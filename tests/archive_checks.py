"""Helpers for comparing archived payloads with bytes at the public Gateway."""
import http.client
from contextlib import closing

from accounts_smoke import call, fixture_session
from chat_chain_smoke import HOST
from local_mode_smoke import wait_for
from page_api import page_path, page_reply


def wire(port, method, path, token, body=None, content_type="application/json", expect=200):
    if path.startswith("/admin/"):
        token = fixture_session(token)
    with closing(http.client.HTTPConnection(HOST, port, timeout=20)) as conn:
        conn.request(method, path, body, {"Authorization": "Bearer " + token, "Content-Type": content_type})
        with conn.getresponse() as response:
            raw = response.read()
            if page_path(path) and not response.getheader("X-Archive-Complete"):
                page = page_reply(response, raw)
                assert page["code"] == expect, (method, path, expect, page["code"], page["message"])
            elif response.status != expect:
                raise AssertionError(f"{method} {path}: expected {expect}, received {response.status}")
            return response.headers, raw


def manifest(port, token, request, count):
    route = f"/admin/observability/requests/{request}/archives"
    return wait_for(lambda: call(port, "GET", route, token)["items"],
                    lambda rows: len(rows) == count and all(row["complete"] for row in rows),
                    "complete archive manifest", timeout=25)


def original(port, token, item):
    path = f"/admin/observability/requests/{item['requestId']}/archives/{item['id']}/content"
    headers, raw = wire(port, "GET", path, token)
    if headers["X-Archive-Complete"] != "true" or len(raw) != item["bytes"]:
        raise AssertionError("Incomplete archive download")
    return raw
