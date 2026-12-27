"""Linux only. Run with python3 -B tests/azure_openai_smoke.py after packaging the three services.

A private user, mount and network namespace gives the real JVMs loopback Azure HTTPS, Entra and
VM IMDS peers without changing production URLs, publishing a port or modifying the host.
"""
import json
import os
import secrets
import selectors
import socket
import socketserver
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid
from contextlib import contextmanager
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

import accounts_smoke
from accounts_smoke import AccountsFixture, call, provision_operator, wait_for_model_key
from chat_chain_smoke import HOST, gateway_pair, post, start_node
from local_mode_smoke import wait_for
from operations_checks import scrape
from runtime_catalog_fixture import request_body

ADMIN = "/admin/v1/api/"
OPENAI = "fixture.openai.azure.com"
FOUNDRY = "fixture.services.ai.azure.com"
ENTRA = "login.microsoftonline.com"
IMDS = "169.254.169.254"
TENANT = "11111111-1111-1111-1111-111111111111"
CLIENT = "22222222-2222-2222-2222-222222222222"
CLASSIC = "2024-10-21"
SCOPE = {CLASSIC: "https://cognitiveservices.azure.com/", "v1": "https://ai.azure.com/"}


def isolated():
    return sys.platform == "linux" and os.environ.get("AZURE_FIXTURE_NET") not in (None, os.readlink("/proc/self/ns/net")) and \
        os.environ.get("AZURE_FIXTURE_MOUNT") not in (None, os.readlink("/proc/self/ns/mnt")) and \
        [name for _, name in socket.if_nameindex()] == ["lo"]


def setup_network(root):
    if not isolated():
        raise RuntimeError("Refusing to start cloud doubles outside a private loopback namespace")
    names = [OPENAI, FOUNDRY, ENTRA]
    (root / "hosts").write_text(f"127.0.0.1 localhost {socket.gethostname()}\n127.0.0.2 {' '.join(names)}\n", encoding="ascii")
    subprocess.run(["mount", "--bind", root / "hosts", "/etc/hosts"], check=True)
    subprocess.run(["ip", "link", "set", "lo", "up"], check=True)
    subprocess.run(["ip", "addr", "add", IMDS + "/32", "dev", "lo"], check=True)
    if not all(socket.gethostbyname(name) == "127.0.0.2" for name in names):
        raise RuntimeError("Expected local Azure names only")
    alt = "subjectAltName=" + ",".join("DNS:" + name for name in names)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=fixture", "-addext", alt, "-keyout", "key.pem", "-out", "cert.pem"],
                   cwd=root, check=True, capture_output=True)
    subprocess.run(["keytool", "-importcert", "-noprompt", "-keystore", "fixture.p12", "-storepass", "changeit",
                    "-file", "cert.pem"], cwd=root, check=True, capture_output=True)


@contextmanager
def serving(server):
    with server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            yield server
        finally:
            server.shutdown()
            worker.join()


@contextmanager
def azure_postgres(**_):
    # A private UNIX socket is the sole path out of this namespace, to this run's own network-less PG.
    name = "zooway-azure-" + secrets.token_hex(6)
    password = secrets.token_urlsafe(32)
    def docker(*args):
        return subprocess.check_output(["docker", *args], text=True, timeout=45,
                                       env={**os.environ, "POSTGRES_PASSWORD": password}).strip()

    class Relay(socketserver.BaseRequestHandler):
        def handle(self):
            with socket.socket(socket.AF_UNIX) as db, selectors.DefaultSelector() as selector:
                db.connect(str(Path(directory) / ".s.PGSQL.5432"))
                selector.register(db, selectors.EVENT_READ, self.request)
                selector.register(self.request, selectors.EVENT_READ, db)
                while True:
                    for source, _ in selector.select():
                        data = source.fileobj.recv(65536)
                        if not data:
                            return
                        source.data.sendall(data)

    with tempfile.TemporaryDirectory(prefix=name) as private:
        directory = Path(private) / "socket"
        directory.mkdir()
        os.chmod(directory, 0o777)
        docker("run", "--rm", "-d", "--pull=never", "--network", "none", "--name", name,
               "--tmpfs", "/var/lib/postgresql/data", "-v", f"{directory}:/socket", "-e", "POSTGRES_PASSWORD",
               "-e", "POSTGRES_DB=llm_gateway", "postgres:15-alpine", "-c", "unix_socket_directories=/var/run/postgresql,/socket")
        try:
            for _ in range(60):
                if subprocess.run(["docker", "exec", name, "pg_isready", "-h", HOST], capture_output=True).returncode == 0:
                    break
                time.sleep(.25)
            else:
                raise RuntimeError("Isolated PG not ready")
            with serving(socketserver.ThreadingTCPServer((HOST, 0), Relay)) as server:
                port = server.server_address[1]
                yield {"CONTROL_ACCOUNTS_JDBC_URL": f"jdbc:postgresql://{HOST}:{port}/llm_gateway",
                       "CONTROL_ACCOUNTS_DB_USER": "postgres", "CONTROL_ACCOUNTS_DB_PASSWORD": password}, name, docker
        finally:
            docker("stop", "--time", "5", name)


class AzurePeer(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_data(self, status, data, stream=False):
        payload = data if stream else json.dumps(data).encode()
        self.send_response(status)
        if status == 302:
            self.send_header("Location", "https://" + OPENAI + "/forbidden-redirect")
        self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/forbidden-redirect":
            self.server.calls.append("redirected")
            return self.send_data(400, {})
        params = parse_qs(urlsplit(self.path).query)
        valid = (self.headers.get("Host") == IMDS and self.headers.get("Metadata") == "true" and
                 urlsplit(self.path).path == "/metadata/identity/oauth2/token" and params["api-version"] == ["2018-02-01"])
        self.token("vm", params["resource"][0], valid and params.get("client_id") == [CLIENT])

    def token(self, kind, audience, valid):
        self.server.exchanges.append((kind, audience, valid))
        if not valid or audience not in SCOPE.values():
            return self.send_data(403, {"private": "invalid-exchange"})
        if self.server.redirect:
            return self.send_data(302, {"private": "private-identity-redirect"})
        value = "sample-" + kind + ("-v1" if audience == SCOPE["v1"] else "-classic")
        self.send_data(200, {"token_type": "Bearer", "access_token": value, "expires_in": "3600"})

    def do_POST(self):
        if self.path == "/forbidden-redirect":
            self.server.calls.append("redirected")
            return self.send_data(400, {})
        raw = request_body(self)
        if self.headers["Host"] == ENTRA:
            fields = parse_qs(raw.decode())
            valid = (self.path == f"/{TENANT}/oauth2/v2.0/token" and fields.get("grant_type") == ["client_credentials"]
                     and fields.get("client_id") == [CLIENT] and fields.get("client_secret") == ["sample+secret&1"])
            return self.token("app", fields["scope"][0].removesuffix(".default"), valid)
        body = json.loads(raw)
        scenario = body.get("input") or body["messages"][0]["content"]
        self.server.calls.append((self.path, body.get("model"), self.headers["Host"], self.auth_type()))
        if scenario.startswith("reject:"):
            code = int(scenario.split(":")[1])
            return self.send_data(code, {"error": {"code": "relay", "innerError": {"code": "ResponsibleAIPolicyViolation"},
                                                   "message": "private-filter-detail"}})
        if scenario.startswith("status:"):
            return self.send_data(int(scenario.split(":")[1]), {"error": {"message": "private-fault"}})
        if scenario == "stream-failure":
            return self.send_data(200, b'data: {"type":"error","code":"content_filter","message":"private-policy"}\n\n', True)
        if self.path.endswith("/responses"):
            return self.responses_payload(body.get("stream"), scenario)
        usage = {"prompt_tokens": 10, "completion_tokens": 2, "total_tokens": 12,
                 "prompt_tokens_details": {"cached_tokens": 4}}
        reason = "content_filter" if scenario == "stop" else "stop"
        result = {"id": "sample-id", "model": "private-model", "choices": [{"index": 0, "finish_reason": reason,
                  "message": {"role": "assistant", "content": "ok"}}]}
        result["prompt_filter_results"] = [{"prompt_index": 0, "details": "private-prompt-filter"}]
        result["choices"][0]["content_filter_results"] = {"custom_blocklists": ["private-list"]}
        if not body.get("stream"):
            return self.send_data(200, {**result, "usage": usage})
        choice = result["choices"][0]
        choice["delta"] = choice.pop("message")
        frames = [result, {"id": "sample-id", "model": "private-model", "choices": [], "usage": usage}]
        stream = b"".join(b"data: " + json.dumps(frame).encode() + b"\n\n" for frame in frames)
        if scenario == "detach":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            self.wfile.write(b'data: {"choices":[{"delta":{"content":"first"}}]}\n\n')
            self.server.finish.wait(timeout=5)
            self.close_connection = True
            self.wfile.write(stream + b"data: [DONE]\n\n")
        else:
            self.send_data(200, stream + b"data: [DONE]\n\n", True)

    def auth_type(self):
        if self.headers.get("x-api-key"):
            return "invalid"
        if self.headers.get("api-key") == "example-key" and not self.headers.get("Authorization"):
            return "key"
        for kind in ("app-v1", "vm-v1", "app-classic", "vm-classic"):
            if not self.headers.get("api-key") and self.headers.get("Authorization") == "Bearer sample-" + kind:
                return kind
        return "invalid"

    def responses_payload(self, streaming, scenario):
        status = "incomplete" if scenario == "stop" else "completed"
        response = {"id": "sample-response", "object": "response", "model": "private-model", "status": status,
                    "output": [], "usage": {"input_tokens": 10, "input_tokens_details": {"cached_tokens": 4},
                    "output_tokens": 2, "total_tokens": 12}}
        if status == "incomplete":
            response["incomplete_details"] = {"reason": "content_filter"}
        if not streaming:
            return self.send_data(200, response)
        event = {"type": "response." + status, "response": response}
        self.send_data(200, b"data: " + json.dumps(event).encode() + b"\n\n", True)


@unittest.skipUnless(sys.platform == "linux" and isolated(), "Use the private namespace launcher")
class AzureOpenAiSmoke(AccountsFixture):
    @classmethod
    def start_services(cls, resources):
        root = Path(resources.enter_context(tempfile.TemporaryDirectory(prefix="azure-peer-")))
        setup_network(root)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(root / "cert.pem", root / "key.pem")
        cls.peer = ThreadingHTTPServer(("127.0.0.2", 443), AzurePeer)
        cls.peer.socket = context.wrap_socket(cls.peer.socket, server_side=True)
        cls.peer.calls, cls.peer.exchanges = [], []
        cls.peer.redirect = False
        cls.peer.finish = threading.Event()
        resources.enter_context(serving(cls.peer))
        vm = cls.vm = ThreadingHTTPServer((IMDS, 80), AzurePeer)
        vm.redirect = False
        vm.exchanges = cls.peer.exchanges
        resources.enter_context(serving(vm))
        identities = [{"host": host, "alias": "app", "type": "application", "tenant-id": TENANT, "client-id": CLIENT,
                       "secret-env": "ZOOWAY_AZURE_SECRET_TEST"} for host in [OPENAI, FOUNDRY]]
        identities.extend({"host": host, "alias": "vm", "type": "managed", "client-id": CLIENT}
                          for host in [OPENAI, FOUNDRY])
        crypto = {"ZOOWAY_CREDENTIAL_KEY": secrets.token_hex(32)}

        def node(stack, root, module, label, config):
            return start_node(stack, root, module, label, {**config, **crypto})

        def azure(env):
            config = json.loads(env["SPRING_APPLICATION_JSON"])
            config["protocol"]["azure"] = {"identities": identities}
            return {**env, **crypto, "SPRING_APPLICATION_JSON": json.dumps(config), "AZURE_FIXTURE_KEY": "example-key",
                    "ZOOWAY_AZURE_SECRET_TEST": "sample+secret&1",
                    "JAVA_TOOL_OPTIONS": f"-Djavax.net.ssl.trustStore={root}/fixture.p12 -Djavax.net.ssl.trustStorePassword=changeit"}

        def pair(folder, protocol, embedded, remote):
            return gateway_pair(folder, azure(protocol), azure(embedded), remote)

        with patch.dict(os.environ, {"ZOOWAY_TEST_PG15_BIN": ""}), patch.object(accounts_smoke, "postgres", azure_postgres), \
                patch.object(accounts_smoke, "start_node", node), patch.object(accounts_smoke, "gateway_pair", pair):
            super().start_services(resources)

    def put(self, path, data, expect=204):
        return call(self.remote, "PUT", ADMIN + path, self.admin, data, expect=expect)

    def get(self, path):
        return call(self.remote, "GET", ADMIN + "catalog/" + path, self.admin)

    def test_01_identity_discovery_and_channel_preflight(self):
        path = ADMIN + "diagnostics/providers/azure-identities?host="
        denied = provision_operator(self.remote, self.admin, "azure-audit", ["audit"])["sessionToken"]
        reader = provision_operator(self.remote, self.admin, "azure-models", ["catalog"])["sessionToken"]
        for port in (self.remote, self.embedded):
            call(port, "GET", path + OPENAI, expect=401)
            call(port, "GET", path + OPENAI, denied, expect=403)
            self.assertEqual({"aliases": ["app", "vm"]}, call(port, "GET", path + OPENAI, reader))
            self.assertEqual({"aliases": []}, call(port, "GET", path + OPENAI + ".invalid", reader))
        auth = {"mode": "azure", "azure": {"identity": "app"}}
        supplier = {"name": "preflight", "providerAuth": auth, "baseUrl": "https://" + OPENAI + "/openai/v1/"}
        path = "providers/azure-preflight"
        for url in ["http://" + OPENAI, "https://user@" + OPENAI, "https://" + OPENAI + ".test", "https://" + OPENAI + "/models"]:
            self.put("catalog/" + path, {**supplier, "baseUrl": url}, 400)
        self.put("catalog/" + path, {**supplier, "apiKeyEnv": "AZURE_FIXTURE_KEY"}, 400)
        self.put("catalog/" + path, supplier)
        self.put("outbound/" + path, {"upstreamHeaders": {"API-Key": "test"}}, 400)
        self.put("outbound/" + path, {"upstreamHeaders": {"X-Probe": "ok"}})
        entry = self.get(path)
        self.assertEqual({"version": "v1", "identity": "app"}, entry["providerAuth"]["azure"])
        self.assertEqual("identity", entry["credentialMode"])
        self.assertEqual("https://" + OPENAI, entry["baseUrl"])
        self.put("catalog/" + path, {"providerAuth": {"mode": "default"}}, 400)
        self.put("catalog/" + path, {"baseUrl": "https://" + FOUNDRY}, 400)
        self.put("catalog/" + path + "?expectedRevision=0", {"name": "stale"}, 409)
        endpoint = {"modelId": "native", "providerId": "azure-preflight", "protocols": ["openai-chat"], "upstreamModel": "dep"}
        for patch_value in [{"protocols": ["anthropic-messages"]}, {"upstreamModel": "../dep"}, {"providerEndpointId": "other"},
                            {"apiKeyEnv": "AZURE_FIXTURE_KEY"}]:
            self.put("catalog/endpoints/azure-preflight", {**endpoint, **patch_value}, 400)
        self.put("catalog/endpoints/azure-preflight", endpoint)
        self.wait_for_published_catalog()
        reply = call(self.remote, "POST", ADMIN + "diagnostics/" + path + "/discover-models", reader)
        self.assertFalse(reply["ok"])
        classic = "https://" + OPENAI + "/openai/deployments/west/chat/completions"
        source = {"kind": "provider", "id": "azure-import", "config": {**supplier, "baseUrl": classic}}
        route = {"kind": "endpoint", "id": "azure-import", "config": {"providerId": "azure-import",
                 "modelId": "native", "protocols": ["openai-chat"]}}
        target = ADMIN + "catalog/channel-import"
        dry = call(self.remote, "POST", target, reader, {"items": [route, source]})
        self.assertEqual([True, True], [row["valid"] for row in dry["items"]])
        route["config"]["upstreamModel"] = "east"
        conflict = call(self.remote, "POST", target, reader, {"dryRun": False, "items": [route, source]})
        self.assertFalse(conflict["applied"])
        self.assertEqual([False, True], [row["valid"] for row in conflict["items"]])
        self.assertEqual("0", self.query_db("SELECT count(*) FROM catalog_provider WHERE id='azure-import'"))
        self.assertEqual([], self.peer.exchanges)
        self.assertEqual([], self.peer.calls)


    def price(self, resource, body):
        call(self.control, "POST", "/admin/pricing/" + resource, self.admin, body, expect=201)

    def ensure_pricing(self):
        if self.query_db("SELECT count(*) FROM catalog_model WHERE id='azure-native'") == "1":
            return
        self.put("catalog/models/azure-native", {"vendorId": "fixture", "displayName": "Native", "category": "chat",
                                                "contextWindow": 1024, "maxOutputTokens": 128})
        for card, multiplier in [("azure-procurement", 1), ("azure-retail", 2)]:
            rates = {"cacheHit": str(250000 * multiplier), "cacheMiss": str(1000000 * multiplier),
                     "output": str(2000000 * multiplier)}
            self.price("cards?id=" + card, {"currency": "CNY", "rates": rates})

    def publish_routes(self, names):
        self.ensure_pricing()
        existing = self.query_db("SELECT id FROM catalog_endpoint WHERE model_id='azure-native'").splitlines()
        for name in names:
            if name in existing:
                continue
            classic = name.startswith("classic")
            kind = name.split("-")[1]
            alias = "" if kind == "key" else kind
            endpoint = "dep-" + name
            auth = {"mode": "azure", "azure": {"identity": alias}}
            origin = "https://" + (OPENAI if classic else FOUNDRY)
            url = origin + (f"/openai/deployments/{endpoint}/chat/completions?api-version={CLASSIC}" if classic else "/openai/v1/")
            supplier = {"name": name, "baseUrl": url, "providerAuth": auth}
            if kind == "key":
                supplier.update({"managedApiKey": "example-key"} if classic else {"apiKeyEnv": "AZURE_FIXTURE_KEY"})
            self.put("catalog/providers/" + name, supplier)
            apis = ["openai-chat"] if classic else ["openai-chat", "openai-responses"]
            self.put("catalog/endpoints/" + name, {"modelId": "azure-native", "providerId": name, "upstreamModel": endpoint,
                                                    "protocols": apis, "requestStreamUsage": True})
            self.put("catalog/publications/" + name, {"modelId": "azure-native", "endpoints": [{"endpointId": name}]})
            self.price("endpoints?id=" + name + "&purpose=PURCHASE", {"mode": "CARD", "cardId": "azure-procurement"})
            self.price("models?id=" + name, {"rules": [{"id": "retail", "mode": "FIXED_LIST", "cardId": "azure-retail"}]})
        self.wait_for_published_catalog()
        self.assertEqual("0", self.query_db("""SELECT count(*) FROM catalog_endpoint WHERE model_id='azure-native'
                                           AND validation_status<>'passed'"""))

    def authorize(self, names, prepaid=False):
        self.models(names)
        if prepaid:
            wallet = "billing/wallets/" + self.team
            self.put(wallet, {"billingMode": "PREPAID", "currency": "CNY"})
            self.put(wallet + "/entries/" + str(uuid.uuid4()), {"currency": "CNY", "amount": "100000", "reason": "fixture"})
        key = self.key(retryEnabled=True)["apiKey"]
        for port in (self.remote, self.embedded):
            wait_for_model_key(port, key, names)
        return key

    def send(self, port, model, key, scenario="normal", responses=False, stream=False, status=200, sent=1):
        body = {"model": model, "stream": stream}
        if responses:
            body.update(input=scenario, max_output_tokens=32)
        else:
            body.update(messages=[{"role": "user", "content": scenario}], max_tokens=32)
        operation = "responses" if responses else "chat/completions"
        before = len(self.peer.calls)
        with post(port, "/gateway/v1/" + operation, body, {"Authorization": "Bearer " + key}) as response:
            raw = response.read()
            self.assertEqual(response.status, status, (model, operation, scenario, raw[:190]))
            self.assertNotIn(b"private-", raw)
            for sensitive in [b"example-key", b"sample+secret", b"sample-app", b"sample-vm", b"login.microsoftonline.com", b"169.254.169.254"]:
                self.assertNotIn(sensitive, raw)
            self.assertIsNone(response.getheader("Location"))
            if status == 200 and scenario != "stream-failure":
                self.assertIn(model.encode(), raw)
            self.assertIsNone(response.getheader("X-Gateway-Channel-Outcome"))
            rid = str(uuid.UUID(response.getheader("X-Request-Id")))
        self.assertEqual(len(self.peer.calls) - before, sent)
        return rid, raw

    def settled(self, ids, prepaid):
        where = ",".join("'" + rid + "'" for rid in ids)
        sql = f"""SELECT json_build_array(r.request_id,r.public_model,a.endpoint_id,a.cache_hit,a.cache_miss,
              a.output_tokens,a.purchase_amount,r.sale_amount,r.hold_state,
              (SELECT count(*) FROM billing_wallet_entry w WHERE w.request_id=r.request_id AND kind='sale'))
            FROM billing_request r JOIN billing_attempt a USING (request_id,ledger_week) WHERE r.request_id IN ({where})
            AND r.sale_status='priced' AND a.purchase_status='priced'"""
        result = wait_for(lambda: self.query_db(sql).splitlines(), lambda rows: len(rows) == len(ids), "full Azure receipts", timeout=30)
        for raw in result:
            rid, public, endpoint, *facts = json.loads(raw, parse_float=Decimal)
            self.assertEqual(endpoint, ids[rid])
            self.assertEqual(public, endpoint)
            self.assertEqual(facts, [4, 6, 2, 11, 22, "settled" if prepaid else "none", int(prepaid)])

    def test_02_azure_ordinary_and_streaming_both_modes(self):
        names = [prefix + "-" + kind for prefix in ("classic", "v1") for kind in ("key", "app", "vm")]
        self.publish_routes(names)
        key = self.authorize(names)
        receipts = {}
        for port in (self.embedded, self.remote):
            for name in names:
                version, kind = name.split("-")
                for responses in ([False] if version == "classic" else [False, True]):
                    for streaming in (False, True):
                        rid, _ = self.send(port, name, key, responses=responses, stream=streaming)
                        receipts[rid] = name
                        operation = "responses" if responses else "chat/completions"
                        classic = version == "classic"
                        expected = f"/openai/deployments/dep-{name}/chat/completions?api-version={CLASSIC}" if classic else "/openai/v1/" + operation
                        auth = "key" if kind == "key" else kind + "-" + version
                        self.assertEqual(self.peer.calls[-1], (expected, None if classic else "dep-" + name, OPENAI if classic else FOUNDRY, auth))
        self.settled(receipts, False)
        self.assertCountEqual(self.peer.exchanges, [(kind, scope, True) for _ in range(2)
                                                   for kind in ("vm", "app") for scope in SCOPE.values()])

    def test_03_prepaid_filters_stay_on_one_route_and_real_429_retries(self):
        self.publish_routes(["v1-key"])
        self.put("catalog/endpoints/azure-backup", {"providerId": "B", "modelId": "azure-native",
                                                  "upstreamModel": "native", "protocols": ["openai-chat"]})
        self.put("catalog/publications/v1-key", {"modelId": "azure-native",
            "endpoints": [{"endpointId": "v1-key"}, {"endpointId": "azure-backup"}]})
        self.put("outbound/providers/v1-key", {"forbiddenRules": [{"cause": "PERMISSION", "code": "relay"}]})
        self.put("catalog/chat-failover", {"defaultStatuses": [], "endpointStatuses": {"v1-key": [429, 503]}})
        self.price("endpoints?id=azure-backup&purpose=PURCHASE", {"mode": "CARD", "cardId": "azure-procurement"})
        self.wait_for_published_catalog()
        key = self.authorize(["v1-key"], prepaid=True)
        filtered, priced = [], {}
        for port in (self.remote, self.embedded):
            for code in (400, 403, 429, 503):
                rid, _ = self.send(port, "v1-key", key, "reject:" + str(code), status=code)
                filtered.append(rid)
            for stream in (False, True):
                rid, payload = self.send(port, "v1-key", key, "stop", stream=stream)
                self.assertIn(b"content_filter", payload)
                priced[rid] = "v1-key"
            self.seen("")
        self.settled(priced, True)
        ids = ",".join("'" + rid + "'" for rid in filtered)
        sql = f"""SELECT count(*) FROM billing_request r JOIN billing_attempt a USING(request_id,ledger_week)
            WHERE r.request_id IN ({ids}) AND a.endpoint_id='v1-key' AND a.purchase_status='missing_usage'
              AND a.purchase_amount=-1 AND r.sale_status='not_billable' AND r.hold_state='released'"""
        wait_for(lambda: self.query_db(sql), lambda count: int(count) == len(filtered), "no invented cost or charge on filter")
        rid, _ = self.send(self.remote, "v1-key", key, "status:429")
        self.seen("B")
        sql = f"""SELECT json_build_array(r.sale_amount,r.hold_state,(SELECT count(*) FROM billing_wallet_entry w
              WHERE w.request_id=r.request_id AND kind='sale'),(SELECT count(*) FROM billing_attempt a WHERE a.request_id=r.request_id),
              (SELECT purchase_amount FROM billing_attempt a WHERE a.request_id=r.request_id AND endpoint_id='azure-backup'))
              FROM billing_request r WHERE r.request_id='{rid}' AND r.sale_status='priced'"""
        settled = wait_for(lambda: self.query_db(sql), bool, "one sale after two provider attempts")
        self.assertEqual(json.loads(settled, parse_float=Decimal), [128, "settled", 1, 2, 64])

    def test_04_redirect_rejection_identity_loss_and_revalidation(self):
        self.publish_routes(["v1-app", "v1-vm"])
        key = self.authorize(["v1-app", "v1-vm"], prepaid=True)
        for name, server in [("v1-app", self.peer), ("v1-vm", self.vm)]:
            self.send(self.remote, name, key, "status:302", status=302)
            self.send(self.remote, name, key, "status:401", status=401)
            # Reset only scheduler cooldown in the disposable DB. Protocol must evict its own rejected token.
            wait_for(lambda: scrape(self, self.remote), lambda data: data["zooway_gateway_channel_cooling"] > 0,
                     "credential rejection recorded by scheduler")
            wait_for(lambda: self.query_db("SELECT count(*) FROM routing_channel_health WHERE cooldown_until>now()"),
                     lambda rows: int(rows) > 0, "cooldown committed")
            self.query_db("""UPDATE routing_channel_health SET epoch=epoch+1,reason='',cooldown_until=DEFAULT,
              strikes=0,server_samples='{}',probe_token=DEFAULT,lease_until=DEFAULT WHERE NOT deleted""")
            wait_for(lambda: scrape(self, self.remote), lambda data: data["zooway_gateway_channel_cooling"] == 0,
                     "scheduler cooldown cleared")
            before = len(self.peer.exchanges)
            server.redirect = True
            try:
                rid, _ = self.send(self.remote, name, key, status=503, sent=0)
            finally:
                server.redirect = False
            self.assertEqual(self.peer.exchanges[before:], [(name[3:], SCOPE["v1"], True)])
            sql = f"""SELECT json_build_array(hold_state,(SELECT count(*) FROM billing_attempt WHERE request_id='{rid}'),
                (SELECT count(*) FROM billing_wallet_entry WHERE request_id='{rid}' AND kind='sale'))
                FROM billing_request WHERE request_id='{rid}' AND hold_state<>'held'"""
            settled = wait_for(lambda: self.query_db(sql), bool, "unsent authorization did not charge")
            self.assertEqual(json.loads(settled), ["released", 0, 0])
            rid, _ = self.send(self.remote, name, key)
            self.settled({rid: name}, True)
            self.assertEqual(len(self.peer.exchanges), before + 2)

        before = len(self.peer.exchanges)
        provider = "catalog/providers/v1-app"
        self.put(provider, {"providerAuth": {"mode": "azure", "azure": {"identity": "revoked"}}})
        self.wait_for_published_catalog()
        sql = "SELECT validation_status || ':' || cardinality(approved_protocols) FROM catalog_endpoint WHERE id='v1-app'"
        wait_for(lambda: self.query_db(sql), lambda status: status == "failed:0", "revoked alias cleared every approved protocol")
        self.assertEqual(len(self.peer.exchanges), before)
        self.put(provider, {"providerAuth": {"mode": "azure", "azure": {"identity": "app"}}})
        self.wait_for_published_catalog()
        wait_for_model_key(self.remote, key, ["v1-app", "v1-vm"])
        rid, _ = self.send(self.remote, "v1-app", key)
        self.settled({rid: "v1-app"}, True)
        self.assertEqual(self.peer.exchanges[before:], [("app", SCOPE["v1"], True)])

    def test_05_response_filters_private_details_and_disconnected_client(self):
        model = "v1-key-private"
        self.publish_routes([model])
        key = self.authorize([model], prepaid=True)
        redacted, priced = {}, {}
        for stream in (False, True):
            rid, raw = self.send(self.remote, model, key, "stop", stream=stream, responses=True)
            self.assertIn(b"content_filter", raw)
            self.assertIn(b"incomplete", raw)
            priced[rid] = model
        for responses in (True, False):
            rid, raw = self.send(self.remote, model, key, "stream-failure", stream=True, responses=responses)
            self.assertIn(b"content_filter", raw)
            redacted[rid] = "sse_chunk"
        rid, _ = self.send(self.remote, model, key, "reject:400", status=400)
        redacted[rid] = "received_no_stream_info"
        for rid, event in redacted.items():
            records = wait_for(lambda: self.inference_events(rid, 20), lambda events: any(row["event"] == event for row in events),
                               "masked provider record")
            self.assertNotIn("private-policy", json.dumps(records))
            self.assertNotIn("private-filter-detail", json.dumps(records))
        # Close the public socket after the first delta. The provider's final receipt still settles exactly once.
        before = len(self.peer.calls)
        body = {"model": model, "stream": True, "messages": [{"role": "user", "content": "detach"}], "max_tokens": 32}
        try:
            with post(self.remote, "/gateway/v1/chat/completions", body, {"Authorization": "Bearer " + key}) as response:
                rid = str(uuid.UUID(response.getheader("X-Request-Id")))
                self.assertIn(b"first", response.readline())
                priced[rid] = model
        finally:
            self.peer.finish.set()
        self.settled(priced, True)
        self.assertEqual(len(self.peer.calls) - before, 1)
        self.seen("")

if __name__ == "__main__":
    if sys.platform == "linux" and not isolated():
        if os.environ.get("AZURE_FIXTURE_NET"):
            raise RuntimeError("A private Linux user, network and mount namespace is required")
        marker = {"AZURE_FIXTURE_NET": os.readlink("/proc/self/ns/net"), "AZURE_FIXTURE_MOUNT": os.readlink("/proc/self/ns/mnt")}
        command = ["unshare", "--user", "--map-root-user", "--net", "--mount", sys.executable, "-B", __file__, *sys.argv[1:]]
        sys.exit(subprocess.call(command, env={**os.environ, **marker}))
    unittest.main()
