"""Publish an example prefix across two Gateways and verify the operator's actual public route."""
import http.client
import threading
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from accounts_smoke import raw_call, wait_for_model_key
from chat_chain_smoke import service


ADMIN = "/admin/v1/api/settings/model-api-base"
PORTAL = "/portal/v1/api/settings/model-api-base"
CHALLENGE = "X-Gateway-Address-Challenge"
RECEIPT = "X-Gateway-Address-Receipt"


class ModelApiEdge(BaseHTTPRequestHandler):
    def do_HEAD(self):
        self.server.requests.append((self.path, self.headers[CHALLENGE]))
        self.server.credentials_seen |= any(h in self.headers for h in ("Authorization", "Cookie", "X-Api-Key"))
        if self.path == "/redirect/v1/models":
            self.send_response(307)
            self.send_header("Location", "/v1/models")
        elif self.path == "/other/v1/models":
            # Another service has copied a previous receipt and also answers 401.
            self.send_response(401)
            self.send_header(RECEIPT, self.server.last_receipt)
        elif self.path == "/slow/v1/models":
            self.server.release_slow.wait(8)
            return
        elif self.path in ("/v1/models", "/sdk/v1/models"):
            with closing(http.client.HTTPConnection("127.0.0.1", self.server.gateway, timeout=3)) as client:
                client.request("HEAD", "/gateway/v1/models", headers={CHALLENGE: self.headers[CHALLENGE]})
                with client.getresponse() as reply:
                    self.server.last_receipt = reply.headers[RECEIPT]
                    self.send_response(reply.status)
                    self.send_header(RECEIPT, self.server.last_receipt)
        else:
            self.send_response(404)
        self.end_headers()

    def log_message(self, *_):
        pass


def model_api_address_checks(c, db, root, catalog, portal):
    default = {"baseUrl": "/gateway/"}
    assert raw_call(c.a, "GET", PORTAL) == raw_call(c.b, "GET", ADMIN, root) == default
    raw_call(c.b, "PUT", ADMIN, catalog, default, expect=403)
    raw_call(c.a, "POST", ADMIN + "/check", catalog, expect=403)
    for token in (portal, c.key):
        raw_call(c.b, "PUT", ADMIN, token, default, expect=401)
    bad = raw_call(c.a, "PUT", ADMIN, root, {"baseUrl": "https://example.invalid#fragment"}, expect=400)
    assert "baseUrl" in bad["message"]
    assert "origin" in raw_call(c.a, "POST", ADMIN + "/check", root, expect=400)["message"]
    for caller, target in ((c.a, c.b), (c.b, c.a)):
        origin = f"http://127.0.0.1:{target}"
        result = raw_call(caller, "POST", ADMIN + "/check", root, {"origin": origin})
        assert result == {"ok": True, "code": "VERIFIED", "httpStatus": 401, "checkedUrl": origin + "/gateway/v1/models"}

    # Standalone Pods can generate independent service tokens while using the same Control database.
    boot_log = c.root / "address-embedded-control"
    boot_log.mkdir()
    with service("gateway", {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": c.admin, "GATEWAY_CONTROL_MODE": "embedded",
                 "ZOOWAY_INSTANCE_ID": "address-embedded"}, boot_log, real_catalog=True) as embedded:
        wait_for_model_key(embedded, c.key)
        custom_path = {"baseUrl": "/model-service/"}
        assert raw_call(c.b, "PUT", ADMIN, root, custom_path) == raw_call(embedded, "GET", PORTAL) == custom_path
        assert raw_call(embedded, "PUT", ADMIN, root, default) == raw_call(c.a, "GET", PORTAL) == default
        for caller, target in ((embedded, c.a), (c.a, embedded)):
            result = raw_call(caller, "POST", ADMIN + "/check", root, {"origin": f"http://127.0.0.1:{target}"})
            assert result["code"] == "VERIFIED", result

    with ThreadingHTTPServer(("127.0.0.1", 0), ModelApiEdge) as edge:
        edge.gateway, edge.requests, edge.credentials_seen = c.b, [], False
        edge.release_slow = threading.Event()
        site = f"http://127.0.0.1:{edge.server_port}"
        worker = threading.Thread(target=edge.serve_forever, daemon=True)
        worker.start()
        try:
            outcomes = {}
            for path, status, code in (("", 401, "VERIFIED"), ("/sdk", 401, "VERIFIED"),
                    ("/other", 401, "GATEWAY_NOT_VERIFIED"), ("/redirect", 307, "UNEXPECTED_STATUS"),
                    ("/slow", None, "TIMEOUT")):
                published = raw_call(c.a, "PUT", ADMIN, root, {"baseUrl": site + path})
                assert raw_call(c.b, "GET", PORTAL) == published == {"baseUrl": site + path + "/"}
                assert raw_call(c.b, "PUT", ADMIN, root, {"baseUrl": None}) == published
                result = raw_call(c.b, "POST", ADMIN + "/check", root, {"origin": "https://unused.invalid"})
                assert (result["ok"], result.get("httpStatus"), result["code"]) == (code == "VERIFIED", status, code), result
                assert result["checkedUrl"] == site + path + "/v1/models"
                outcomes[path or "/"] = code
            assert [path for path, _ in edge.requests] == [p + "/v1/models" for p in ("", "/sdk", "/other", "/redirect", "/slow")]
            assert not edge.credentials_seen
            assert len({challenge for _, challenge in edge.requests}) == len(edge.requests)
        finally:
            edge.release_slow.set()
            edge.shutdown()
            worker.join()
    offline = raw_call(c.a, "POST", ADMIN + "/check", root)
    assert not offline["ok"] and offline["code"] == "UNREACHABLE" and offline.get("httpStatus") is None
    assert raw_call(c.a, "PUT", ADMIN, root, default) == raw_call(c.b, "GET", PORTAL) == default
    assert c.query("SELECT count(*) FROM operator_audit WHERE route='/admin/v1/api/settings/model-api-base/check' "
                   "AND login='fixture-operator' AND http_status=200 AND target LIKE '% VERIFIED'") == "6"
    assert not c.mock.calls
    c.stats["modelApiBase"] = {"defaultAcrossGateways": True, "embeddedWithIndependentToken": True,
                               "edgeResults": outcomes, "offline": offline["code"],
                               "credentialsForwarded": False, "providerCalls": 0}
