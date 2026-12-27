"""Loopback Control catalog for tests that exercise model traffic without starting a database."""
import hashlib
import http.client
import json
import secrets
import threading
import time
import uuid
from contextlib import closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


FACTORY = Path(__file__).resolve().parents[1] / "control/src/main/resources/db/catalog/factory-2026-11.json"
CHAT_APIS = {"chat": "openai-chat", "responses": "openai-responses", "messages": "anthropic-messages", "batch": "openai-batch"}
PROTOCOL_CONFIG = {}
FIXTURE_CREDENTIALS = {}
DELEGATION_TOKEN = secrets.token_urlsafe(32)


def fixture_headers(port, headers=None):
    result = dict(headers or {})
    if port in FIXTURE_CREDENTIALS and not any(k.lower() in ("authorization", "x-api-key") for k in result):
        result["Authorization"] = "Bearer " + FIXTURE_CREDENTIALS[port]
    return result


def factory_catalog():
    return json.loads(FACTORY.read_text(encoding="utf-8"))


def factory_endpoints(provider):
    for model in factory_catalog()["models"]:
        for endpoint in model["endpoints"]:
            if endpoint["provider"] == provider:
                yield model, endpoint


def control_connection(port, token):
    address = f"http://127.0.0.1:{port}"
    return {"CONTROL_BASE_URL": address, "GATEWAY_CONTROL_BASE_URL": address, "GATEWAY_CONTROL_MODE": "remote",
            "CONTROL_CATALOG_SERVICE_TOKEN": token, "CONTROL_ACCOUNTS_SERVICE_TOKEN": token, "CONTROL_CATALOG_REFRESH_INTERVAL": "150ms"}


def runtime_snapshot(env, settings):
    factory = factory_catalog()
    providers = {name: {"id": name, "baseUrl": None, "apiKeyEnv": None} for name in factory["providers"]}
    endpoints, published = {}, {}

    def publication(name, model, ids, profiles, routes=None):
        published[name] = {"publicModel": name, "modelId": model, "endpointIds": list(dict.fromkeys(ids)),
                           "requestProfiles": profiles}
        if routes:
            published[name]["apiEndpoints"] = routes

    for model in factory["models"]:
        for ep in model["endpoints"]:
            mid = model["id"]
            native = ep.get("upstreamModel", mid)
            if ep["id"] == "ds-flash":
                native = env.get("DEEPSEEK_MODEL", native)
            if ep["id"] == "ds-pro":
                native = env.get("DEEPSEEK_PRO_MODEL", native)
            profiles = factory["contracts"].get(ep.get("contract"), {})
            endpoints[ep["id"]] = {"id": ep["id"], "providerId": ep["provider"], "modelId": mid, "upstreamModel": native,
                                    "providerEndpointId": None, "protocols": ep["protocols"], "profile": ep.get("profile"),
                                    "requestProfiles": {k: v for k, v in profiles.items() if k in ep["protocols"]},
                                    "requestStreamUsage": ep.get("requestStreamUsage"), "apiKeyEnv": None}
        publication(model["id"], model["id"], [ep["id"] for ep in model["endpoints"]], factory["contracts"].get(model.get("contract"), {}))
        for alias in model.get("aliases", ()):
            publication(alias["name"], model["id"], [alias["endpoint"]], factory["contracts"].get(alias.get("contract"), {}))

    protocol = settings.get("protocol", {})
    for provider in protocol.get("providers", []):
        pid = provider["id"]
        providers[pid] = {"id": pid, "baseUrl": provider.get("base-url"), "apiKeyEnv": None}
        profiles = {p["id"]: p["request-profile"] for p in provider["protocols"] if "request-profile" in p}
        for ep in provider.get("endpoints", []):
            apis = ep.get("protocols", [p["id"] for p in provider["protocols"]])
            if ep.get("batch-enabled"):
                apis = [*apis, "openai-batch"]
            endpoints[ep["id"]] = {"id": ep["id"], "providerId": pid, "modelId": ep["model"], "upstreamModel": ep["model"],
                                    "providerEndpointId": ep.get("provider-endpoint-id"), "protocols": apis, "profile": None,
                                    "requestProfiles": {**{k: v for k, v in profiles.items() if k in apis}, **ep.get("request-profiles", {})},
                                    "requestStreamUsage": ep.get("request-stream-usage"), "apiKeyEnv": ep.get("api-key-env")}
    for endpoint, target in json.loads(env.get("SMOKE_CATALOG_ENDPOINT_IDS", "{}")).items():
        endpoints[endpoint]["providerEndpointId"] = target

    gateway = settings.get("gateway", {})
    if "models" in gateway:
        published.clear()
    for model in gateway.get("models", []):
        routes = {api: [value] for api, value in model.get("native-endpoints", {}).items()}
        for prefix, api in CHAT_APIS.items():
            configured = [model.get(prefix + "-endpoint"), *model.get(prefix + "-fallbacks", [])]
            supported = [value for value in configured if value in endpoints and api in endpoints[value]["protocols"]]
            if supported:
                routes[api] = list(dict.fromkeys(supported))
        ids = [value for values in routes.values() for value in values]
        target = next((endpoints[e]["modelId"] for e in ids if e in endpoints), model["name"])
        publication(model["name"], target, ids, {}, routes)
    single = env.get("GATEWAY_CHAT_MODEL") or gateway.get("chat-model")
    if single:
        existing = published.get(single)
        routes = {api: [env[f"GATEWAY_{prefix.upper()}_ENDPOINT"]] for prefix, api in CHAT_APIS.items()
                  if env.get(f"GATEWAY_{prefix.upper()}_ENDPOINT")}
        ids = [ep for values in routes.values() for ep in values] or (existing["endpointIds"] if existing else ["ds-flash"])
        target = next((endpoints[e]["modelId"] for e in ids if e in endpoints), single)
        profiles = existing["requestProfiles"] if existing else {}
        published.clear()
        publication(single, target, ids, profiles, routes or (existing.get("apiEndpoints") if existing else None))
    for rule in protocol.get("public-models", []):
        name = rule["name"]
        if name not in published:
            publication(name, name, [], {})
        published[name]["requestProfiles"] = rule.get("request-profiles", {})
    for endpoint in endpoints.values():
        endpoint.setdefault("enabled", True)
        endpoint["taskProtocols"] = endpoint["protocols"]
        endpoint["validationStatus"] = "passed"
        endpoint["approvedProtocols"] = list(endpoint["protocols"])
    return {"revision": 1, "providers": list(providers.values()), "endpoints": list(endpoints.values()),
            "publications": list(published.values()),
            "taskRetryRules": json.loads(env.get("SMOKE_TASK_RETRY_RULES", '[{"status":429,"maxRetries":2}]')),
            "chatFailover": json.loads(env.get("SMOKE_CHAT_FAILOVER", '{"defaultStatuses":[],"endpointStatuses":{}}'))}


def request_body(handler):
    if handler.headers.get("Transfer-Encoding", "").lower() != "chunked":
        return handler.rfile.read(int(handler.headers.get("Content-Length", "0")))
    chunks = bytearray()
    while True:
        size = int(handler.rfile.readline().split(b";", 1)[0], 16)
        if not size:
            while handler.rfile.readline() not in (b"\r\n", b""):
                pass
            return chunks
        chunks.extend(handler.rfile.read(size))
        handler.rfile.read(2)


class CatalogHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def dispatch(self):
        if self.command == "GET" and self.path == "/internal/catalog/snapshot":
            if self.headers.get("Authorization") != "Bearer " + self.server.token:
                return self.send_error(401)
            tag = '"1"'
            unchanged = self.headers.get("If-None-Match") == tag
            body = b"" if unchanged else self.server.snapshot
            self.send_response(304 if unchanged else 200)
            self.send_header("ETag", tag)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if not self.path.startswith("/internal/"):
            return self.send_error(404)
        if not self.server.accounts:
            return self.control_fixture()
        # Some suites already provide account/worker handlers. Model services use one Control URL.
        return self.forward_to_control()

    def forward_to_control(self):
        target = self.server.accounts
        with closing(http.client.HTTPConnection(target.hostname, target.port, timeout=10)) as connection:
            body = request_body(self)
            headers = {k: v for k, v in self.headers.items() if k.lower() not in ("host", "connection", "transfer-encoding")}
            connection.request(self.command, self.path, body if body else None, headers)
            with connection.getresponse() as response:
                payload = response.read()
                self.send_response(response.status)
                for k, v in response.getheaders():
                    if k.lower() not in ("content-length", "transfer-encoding", "connection", "server", "date"):
                        self.send_header(k, v)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

    def control_fixture(self):
        if self.headers.get("Authorization") != "Bearer " + self.server.service_token:
            return self.send_error(401)
        raw = request_body(self)
        if self.path.startswith("/internal/observability/logs/") and self.command in ("HEAD", "PUT"):
            return self.report(raw)
        if self.path == "/internal/accounts/access":
            payload = self.server.access
        elif self.path == "/internal/routing/view":
            payload = {"targets": self.server.routing_targets, "states": {}, "serverThreshold": 3, "serverWindowMs": 10000, "graceMs": 60000}
        elif self.path == "/internal/routing/faults":
            payload = {}
        elif self.path.startswith("/internal/batch-manifests/") and self.command == "PUT":
            self.send_response(204)
            self.end_headers()
            return
        elif self.path in ("/internal/billing/wallet/reserve","/internal/billing/realtime/open"):
            payload = {"prepaid": False}
        elif self.path == "/internal/provider-concurrency/refresh":
            payload = {"round": 1, "version": 1, "validUntilMs": int(time.time() * 1000) + 120000,
                       "endpoints": {}, "resources": {}}
        else:
            return self.send_error(404)
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def report(self, raw):
        # Each mock Control serves one model JVM. The PostgreSQL reporting tests exercise durable multi-sender receipts.
        offset, last = self.server.report_offsets.get(self.path, (0, None))
        status = 200 if offset else 404
        if self.command == "PUT":
            start = int(self.headers["Upload-Offset"])
            batch = (start, hashlib.sha256(raw).digest())
            if start == offset:
                offset += len(raw)
                self.server.report_offsets[self.path] = offset, batch
                status = 204
            else:
                status = 204 if batch == last else 409
        self.send_response(status)
        self.send_header("Upload-Offset", str(offset))
        self.send_header("Upload-Framing", "jsonl")
        self.send_header("Content-Length", "0")
        self.end_headers()

    do_GET = do_POST = do_PUT = do_DELETE = do_HEAD = dispatch


@contextmanager
def catalog_environment(module, config, *, real_catalog=False, catalog_providers=None):
    if module not in ("gateway", "protocol") or real_catalog or "CONTROL_BASE_URL" in config:
        yield config, None
        return
    settings = json.loads(config.get("SPRING_APPLICATION_JSON", "{}"))
    if catalog_providers is not None:
        settings.setdefault("protocol", {})["providers"] = catalog_providers
    remote_port = urlsplit(config.get("GATEWAY_PROTOCOL_BASE_URL", "")).port
    remote_env, remote_settings = PROTOCOL_CONFIG.get(remote_port, ({}, {}))
    merged = {**remote_env, **config}
    settings = {**remote_settings, **settings}
    with ThreadingHTTPServer(("127.0.0.1", 0), CatalogHandler) as server:
        snapshot = runtime_snapshot(merged, settings)
        server.snapshot = json.dumps(snapshot).encode()
        server.routing_targets = {ep["id"]: {"endpointScope": "endpoint:" + ep["id"],
                                  "credentialScope": "credential:" + ep["providerId"]} for ep in snapshot["endpoints"]}
        server.token = config.get("CONTROL_CATALOG_SERVICE_TOKEN") or config.get("CONTROL_ACCOUNTS_SERVICE_TOKEN") or secrets.token_urlsafe(24)
        server.service_token = config.get("CONTROL_ACCOUNTS_SERVICE_TOKEN") or server.token
        server.report_offsets = {}
        key, team = "sk-" + secrets.token_urlsafe(32), str(uuid.uuid4())
        client = {"teamId": team, "userId": str(uuid.uuid4()), "keyId": str(uuid.uuid4()), "revision": 0,
                  "retryEnabled": merged.get("SMOKE_CHAT_RETRY") == "true", "affinityEnabled": False, "allowProtocolConversion": False,
                  "customerRpmScopes": 0, "customerTpmScopes": 0, "unlimitedPostpaidChat": False}
        protocols = {ep["id"]: ep["protocols"] for ep in snapshot["endpoints"]}
        grants = {}
        for publication in snapshot["publications"]:
            apis = {}
            for endpoint in publication["endpointIds"]:
                for api in protocols.get(endpoint, []):
                    apis.setdefault(api, []).append(endpoint)
            grants[publication["publicModel"]] = publication.get("apiEndpoints", apis)
        team_models = list(grants)
        if retired := merged.get("SMOKE_RETIRED_MODEL"):
            team_models.append(retired)
        server.access = {"keys": {hashlib.sha256(key.encode()).hexdigest(): client},
                         "teamModels": {team: team_models}, "publicationEndpoints": grants}
        original = config.get("GATEWAY_ACCOUNTS_CONTROL_URL")
        server.accounts = urlsplit(original) if original else None
        if server.accounts and (server.accounts.scheme != "http" or server.accounts.hostname not in ("127.0.0.1", "localhost", "::1")):
            raise ValueError("Smoke Control must be on loopback")
        address = f"http://127.0.0.1:{server.server_port}"
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05}, daemon=True)
        thread.start()
        # The JVM owns the port before it is usable as a credential lookup key.
        port = None

        def register(bound_port):
            nonlocal port
            port = bound_port
            if module == "protocol":
                PROTOCOL_CONFIG[port] = config, settings
                FIXTURE_CREDENTIALS[port] = config.get("PROTOCOL_GATEWAY_TOKEN", DELEGATION_TOKEN)
            elif not server.accounts:
                FIXTURE_CREDENTIALS[port] = key

        try:
            controls = ("SMOKE_CATALOG_ENDPOINT_IDS", "SMOKE_TASK_RETRY_RULES", "SMOKE_CHAT_FAILOVER",
                        "SMOKE_CHAT_RETRY", "SMOKE_RETIRED_MODEL")
            process_env = {k: v for k, v in config.items() if k not in controls}
            yield {**process_env, "CONTROL_BASE_URL": address, "GATEWAY_CONTROL_MODE": "remote",
                   "GATEWAY_CONTROL_BASE_URL": address, "CONTROL_CATALOG_SERVICE_TOKEN": server.token,
                   "CONTROL_ACCOUNTS_SERVICE_TOKEN": server.service_token,
                   "PROTOCOL_GATEWAY_TOKEN": config.get("PROTOCOL_GATEWAY_TOKEN", DELEGATION_TOKEN)}, register
        finally:
            if port is not None:
                FIXTURE_CREDENTIALS.pop(port, None)
                if module == "protocol":
                    PROTOCOL_CONFIG.pop(port, None)
            server.shutdown()
            thread.join()
