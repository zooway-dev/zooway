"""Decode page JSON at the HTTP boundary; model, internal and download responses use their native protocols."""
import json


def page_path(path):
    route = path.partition("?")[0]
    return any(route == root or route.startswith(root + "/") for root in ("/admin", "/portal/v1/api"))


def page_reply(response, raw, *, transport=200):
    assert response.status == transport, (response.status, transport, raw[:240])
    assert response.headers.get("X-Request-Id"), "missing X-Request-Id"
    body = json.loads(raw)
    assert isinstance(body, dict) and set(body) == {"code", "data", "message"}, body
    assert type(body["code"]) is int and isinstance(body["message"], str)
    if body["code"] == 200:
        assert body["message"] == ""
    else:
        assert body["data"] is None and body["message"]
    if transport != 200:
        assert body["code"] == transport
    return body
