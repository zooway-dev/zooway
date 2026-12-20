"""Decode page JSON at the HTTP boundary; model, internal and download responses use their native protocols."""
import hashlib
import http.client
import json
from contextlib import closing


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


def bootstrap_session(host, port, bootstrap):
    """Log in to the same test Control after a restart, including from the two-Gateway test pod."""
    def post(path, body, token=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        with closing(http.client.HTTPConnection(host, port, timeout=12)) as conn:
            conn.request("POST", path, json.dumps(body).encode(), headers)
            with conn.getresponse() as response:
                assert response.getheader("X-Gateway-Attempt-Result") is None
                result = page_reply(response, response.read())
        assert result["code"] == 200 or (token and result["code"] == 409), (path, result["code"], result["message"])
        return result

    password = hashlib.sha256(("fixture-operator/" + bootstrap).encode()).hexdigest()
    temporary = hashlib.sha256(("fixture-setup/" + bootstrap).encode()).hexdigest()
    login = "fixture-operator"
    setup = {"login": login, "password": temporary,
             "portalPassword": hashlib.sha256(("fixture-portal/" + bootstrap).encode()).hexdigest()}
    if post("/admin/v1/api/auth/bootstrap", setup, bootstrap)["code"] == 200:
        first = post("/admin/v1/api/auth/login", {"login": login, "password": temporary})
        assert first["data"] == {"passwordChangeRequired": True}
        post("/admin/v1/api/auth/change-password", {"login": login, "currentPassword": temporary, "newPassword": password})
    return post("/admin/auth/login", {"login": login, "password": password})["data"]["sessionToken"]
