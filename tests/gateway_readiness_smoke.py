"""Exercise the real readiness endpoints while the catalog and authorization snapshots change independently."""
import argparse
import json
import secrets
import threading
import time
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import urlopen

from chat_chain_smoke import HOST, service
from runtime_catalog_fixture import CatalogHandler


class SnapshotHandler(CatalogHandler):
    def do_GET(self):
        if self.path in self.server.unavailable:
            if self.command == "POST":
                self.server.refresh_failed.set()
            return self.send_error(503)
        return self.dispatch()

    do_POST = do_GET


def probe(port):
    try:
        response = urlopen(f"http://{HOST}:{port}/readyz", timeout=2)
    except HTTPError as error:
        response = error
    with response:
        body = json.load(response)
        assert set(body) == {"status", "missing"}, body
        assert response.headers.get("Cache-Control") == "no-store"
        assert not response.headers.get("X-Request-Id")
        return response.status, set(body["missing"])


def expect(port, status, missing):
    deadline = time.monotonic()+15
    while time.monotonic()<deadline:
        observed = probe(port)
        if observed == (status,missing):
            return
        time.sleep(.1)
    raise AssertionError((status,missing,observed))


def run(directory):
    directory.mkdir(parents=True)
    with ThreadingHTTPServer((HOST,0),SnapshotHandler) as server, ExitStack() as stack:
        auth, catalog = "/internal/accounts/access", "/internal/catalog/snapshot"
        server.token = server.service_token = secrets.token_urlsafe(32)
        server.snapshot=json.dumps(dict(revision=1,providers=[],endpoints=[],publications=[],taskRetryRules=[],
                                        chatFailover=dict(defaultStatuses=[],endpointStatuses={}))).encode()
        server.access=dict(keys={},teamModels={},publicationEndpoints={})
        server.accounts=None
        server.routing_targets={}
        server.report_offsets={}
        server.refresh_failed=threading.Event()
        server.unavailable={auth,catalog,"/internal/provider-concurrency/refresh"}
        threading.Thread(target=server.serve_forever,daemon=True).start()
        stack.callback(server.shutdown)
        url=f"http://{HOST}:{server.server_port}"
        cfg=dict(CONTROL_BASE_URL=url,GATEWAY_CONTROL_BASE_URL=url,GATEWAY_ACCOUNTS_CONTROL_URL=url,
                 CONTROL_CATALOG_SERVICE_TOKEN=server.token,CONTROL_ACCOUNTS_SERVICE_TOKEN=server.token,
                 CONTROL_CATALOG_REFRESH_INTERVAL="250ms",GATEWAY_ACCOUNTS_SNAPSHOT_TTL="1500ms",
                 GATEWAY_ACCOUNTS_REFRESH_INTERVAL="250ms",GATEWAY_CONTROL_MODE="remote",GATEWAY_PROTOCOL_MODE="remote",
                 ZOOWAY_LOG_DIR=str(directory/"spool"))
        gateway=stack.enter_context(service("gateway",cfg,directory,real_catalog=True))
        protocol=stack.enter_context(service("protocol",cfg,directory,real_catalog=True))
        assert server.refresh_failed.wait(5), "Gateway did not request provider concurrency"
        expect(gateway,503,{"account_snapshot","model_catalog","provider_concurrency"})
        # No model traffic to trigger recovery. Keep the regular one-minute heartbeat.
        server.unavailable={auth,catalog}
        expect(gateway,503,{"account_snapshot","model_catalog"})
        expect(protocol,503,{"model_catalog"})
        server.unavailable={auth}
        expect(protocol,200,set())
        expect(gateway,503,{"account_snapshot"})
        server.unavailable=set()
        expect(gateway,200,set())
        server.unavailable={auth,catalog}
        expect(gateway,503,{"account_snapshot"})
        expect(protocol,200,set())
        server.unavailable=set()
        expect(gateway,200,set())
        print("Readiness verified: missing catalog, valid empty snapshots, provider recovery without traffic, authorization expiry and recovery.")


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output",type=Path)
    run(parser.parse_args().output.resolve())
