"""Exercise managed upstream credentials through the packaged applications and PostgreSQL 15."""
import base64
import hashlib
import json
import secrets
import time
import threading
import unittest
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Empty, Queue

from accounts_smoke import call, issue_model_key, postgres, provision_operator
from chat_chain_smoke import HOST, fake_deepseek, jsonl_rows, post, service, service_directory
from local_mode_smoke import get_json, wait_for


CATALOG = "/admin/v1/api/catalog/"
PROVIDER = "providers/managed-relay"
ENDPOINT = "endpoints/managed-a"
KEK = "ZOOWAY_CREDENTIAL_KEY"


@contextmanager
def model_directory():
    class DirectoryHandler(BaseHTTPRequestHandler):
        def do_GET(self):
            bearer = self.headers.get("Authorization", "")
            routing = self.headers.get("X-Catalog-Route", "")
            self.server.calls.put((self.path, bearer, routing))
            if self.server.status == 200:
                body = {"data": [{"id": "z-last", "owned_by": "demo", "created": 12}, {"id": "a-first"},
                                 {"id": "z-last"}, {"id": bearer.removeprefix("Bearer ")}, {"id": routing}]}
            else:
                body = {"error": {"message": bearer}, "privateHeader": routing}
            data = b" " * self.server.padding + json.dumps(body).encode()
            self.send_response(self.server.status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass  # The capped reader cancels oversized replies.

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer((HOST, 0), DirectoryHandler) as server:
        server.calls, server.status, server.padding = Queue(), 200, 0
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


class ManagedProviderKeysSmoke(unittest.TestCase):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.root = Path(self.stack.enter_context(service_directory()))
        self.supplier = self.stack.enter_context(fake_deepseek())
        self.db, container, docker = self.stack.enter_context(postgres())
        self.query = lambda sql: docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway", "-c", sql)
        self.admin, self.internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        self.old, self.new = secrets.token_hex(32), base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        self.env_key = secrets.token_urlsafe(24)
        self.private_header = secrets.token_urlsafe(24)
        self.secrets = [self.old, self.new, self.env_key, self.private_header]
        self.common = {"PROTOCOL_ALLOWED_HEADER_ENV": "FIXTURE_DISCOVERY_HEADER", "FIXTURE_DISCOVERY_HEADER": self.private_header,
                       "CONTROL_ACCOUNTS_SERVICE_TOKEN": self.internal, "CONTROL_CATALOG_SERVICE_TOKEN": self.internal,
                       "CONTROL_CATALOG_REFRESH_INTERVAL": "200ms", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "200ms",
                       "CONTROL_TRACE_CAPTURE": "full", "CONTROL_INFERENCE_CAPTURE": "full", "ZOOWAY_LOG_REPORT_INTERVAL": "1h"}

    def node(self, stack, module, name, env):
        directory = self.root / name
        directory.mkdir()
        return stack.enter_context(service(module, {**self.common, **env, "ZOOWAY_LOG_DIR": str(directory / "logs")},
                                           directory, real_catalog=True))

    def put(self, port, resource, data, expect=204):
        return call(port, "PUT", CATALOG + resource, self.admin, data, expect=expect)

    def detail(self, port, resource):
        return call(port, "GET", CATALOG + resource, self.admin)

    def new_secret(self):
        key = "upstream-" + secrets.token_urlsafe(30)
        self.secrets.append(key)
        return key

    def discover_before_first_endpoint(self, gateway):
        supplier = self.stack.enter_context(model_directory())
        resource = "providers/discovery-only"
        path = "/admin/v1/api/diagnostics/" + resource + "/discover-models"
        key = self.new_secret()
        self.put(gateway, resource, {"name": "Empty supplier", "baseUrl": f"http://{HOST}:{supplier.server_port}/v1",
                                    "managedApiKey": key})
        call(gateway, "PUT", "/admin/v1/api/outbound/" + resource, self.admin,
             {"upstreamHeaders": {"X-Catalog-Route": "${FIXTURE_DISCOVERY_HEADER}"}}, expect=204)
        counts = self.query("SELECT count(*) FROM catalog_endpoint WHERE provider_id='discovery-only'")
        self.assertEqual(counts, "0")
        denied = provision_operator(gateway, self.admin, "discovery-no-catalog", ["accounts"])["sessionToken"]
        operator = provision_operator(gateway, self.admin, "discovery-catalog", ["catalog"])["sessionToken"]
        call(gateway, "POST", path, denied, expect=403)
        call(gateway, "POST", path, expect=401)
        self.assertTrue(supplier.calls.empty())
        reply = call(gateway, "POST", path, operator)
        self.no_secrets(reply, "model discovery")
        self.assertTrue(reply["ok"], reply.get("message"))
        self.assertEqual(reply["httpStatus"], 200)
        self.assertEqual(reply["models"], [{"id": "a-first"}, {"id": "z-last", "owned_by": "demo", "created": 12}])
        url, auth, header = supplier.calls.get(timeout=2)
        self.assertEqual(url, "/v1/models")
        self.assertTrue(secrets.compare_digest(auth, "Bearer " + key))
        self.assertTrue(secrets.compare_digest(header, self.private_header))
        supplier.status = 403
        denied = call(gateway, "POST", path, operator)
        self.assertEqual((denied["ok"], denied["httpStatus"], denied["models"]), (False, 403, []))
        self.no_secrets(denied, "reflected upstream error")
        supplier.status, supplier.padding = 200, 2 * 1024 * 1024
        large = call(gateway, "POST", path, operator)
        self.assertFalse(large["ok"])
        self.assertIn("2 MiB", large["message"])
        supplier.padding = 0
        self.put(gateway, resource, {"apiKeyEnv": "FIXTURE_UPSTREAM_KEY"})
        self.assertTrue(call(gateway, "POST", path, operator)["ok"])
        sent = [supplier.calls.get(timeout=2) for _ in range(3)]
        self.assertTrue(secrets.compare_digest(sent[-1][1], "Bearer " + self.env_key))
        unsupported = call(gateway, "POST", path.replace("discovery-only", "amazon-bedrock"), operator)
        self.assertFalse(unsupported["ok"])
        self.assertIn("控制台", unsupported["message"])
        self.assertTrue(supplier.calls.empty())
        self.assertEqual(self.query("SELECT count(*) FROM operator_audit WHERE action='diagnostics.discover_models_authorized' "
                                    "AND target_id='discovery-only' AND login='discovery-catalog'"), "4")

    def seed(self, gateway, provider_key):
        self.discover_before_first_endpoint(gateway)
        self.put(gateway, "vendors/managed", {"name": "Managed fixture"})
        self.put(gateway, "models/managed-model", {"vendorId": "managed", "displayName": "Managed", "category": "chat"})
        self.put(gateway, PROVIDER, {"name": "Local upstream", "baseUrl": f"http://{HOST}:{self.supplier.server_port}",
                                     "managedApiKey": provider_key})
        for endpoint in (ENDPOINT, "endpoints/managed-b"):
            self.put(gateway, endpoint, {"modelId": "managed-model", "providerId": "managed-relay",
                                        "protocols": ["openai-chat"], "enabled": True})
        wait_for(lambda: self.detail(gateway, ENDPOINT)["validationStatus"], lambda s: s == "passed", "Protocol approval", timeout=35)
        self.put(gateway, "publications/managed-public", {"modelId": "managed-model", "active": True,
                                                         "endpoints": [{"endpointId": "managed-a"}]})
        self.model_key = issue_model_key(gateway, self.admin, ["managed-public"])

    def upstream_accepts(self, gateway, expected, header="Authorization"):
        def sent():
            with post(gateway, "/gateway/v1/chat/completions", {"model": "managed-public", "messages": [{"role": "user", "content": "hello"}]},
                      {"Authorization": "Bearer " + self.model_key}) as reply:
                reply.read()
                if reply.status in (403, 404, 503):
                    return False
                self.assertEqual(reply.status, 200)
            try:
                path, _, headers, _ = self.supplier.calls.get_nowait()
            except Empty:
                return False  # A request may still have used the previous catalog revision.
            self.assertEqual(path, "/chat/completions")
            credentials = {k.lower(): v for k, v in headers.items()
                           if k.lower() in ("authorization", "x-api-key", "x-goog-api-key", "api-key")}
            if expected is None:
                return not credentials
            value = "Bearer " + expected if header == "Authorization" else expected
            return len(credentials) == 1 and secrets.compare_digest(credentials.get(header.lower(), ""), value)
        wait_for(sent, bool, "updated upstream credentials", timeout=32)

    def custom_auth(self, gateway, key):
        custom = {"mode": "header", "header": "Api-Key"}
        no_key = {"mode": "none"}
        for name in ("AUTHORIZATION", "x-api-key", "Host", "x-gateway-key-id", "anthropic-version", "x\r\nother"):
            self.put(gateway, PROVIDER, {"providerAuth": {"mode": "header", "header": name}}, expect=400)
        self.put(gateway, "providers/deepseek-official", {"providerAuth": no_key}, expect=400)
        self.put(gateway, PROVIDER, {"providerAuth": no_key}, expect=400)
        transport = "/admin/v1/api/outbound/"
        call(gateway, "PUT", transport + ENDPOINT, self.admin, {"upstreamHeaders": {"api-key": "assigned"}}, expect=204)
        self.put(gateway, PROVIDER, {"providerAuth": custom}, expect=400)
        call(gateway, "PUT", transport + ENDPOINT, self.admin, {}, expect=204)
        self.put(gateway, PROVIDER, {"providerAuth": custom}, expect=400)
        call(gateway, "PUT", transport + ENDPOINT, self.admin, {"upstreamHeaders": {}}, expect=204)
        self.put(gateway, PROVIDER, {"providerAuth": custom})
        for target in (PROVIDER, ENDPOINT):
            call(gateway, "PUT", transport + target, self.admin,
                 {"upstreamHeaderGenerators": {"API-KEY": "unix-seconds"}}, expect=400)
        call(gateway, "PUT", transport + PROVIDER, self.admin, {"upstreamHeaders": {"X-Route": "local"}}, expect=204)
        self.assertEqual(self.detail(gateway, PROVIDER)["providerAuth"], custom)
        self.upstream_accepts(gateway, key, "Api-Key")
        self.put(gateway, PROVIDER, {"apiKeyEnv": "FIXTURE_UPSTREAM_KEY"})
        self.upstream_accepts(gateway, self.env_key, "Api-Key")
        self.put(gateway, PROVIDER, {"apiKeyEnv": "", "providerAuth": no_key})
        self.put(gateway, ENDPOINT, {"managedApiKey": key}, expect=400)
        self.assertEqual(self.detail(gateway, PROVIDER)["credentialMode"], "anonymous")
        self.upstream_accepts(gateway, None)
        self.put(gateway, PROVIDER, {"managedApiKey": key, "providerAuth": {"mode": "default"}})
        self.upstream_accepts(gateway, key)

    def no_secrets(self, value, label):
        data = value if isinstance(value, bytes) else json.dumps(value).encode()
        self.assertFalse(any(secret.encode() in data for secret in self.secrets), f"Plaintext in {label}")

    def surfaces(self, gateway):
        entries = call(gateway, "GET", CATALOG + "providers?page=1&size=100", self.admin)["items"]
        self.no_secrets(entries, "provider list")
        self.assertTrue(all("credentialFingerprint" not in entry for entry in entries))
        self.no_secrets(self.detail(gateway, ENDPOINT), "endpoint detail")
        self.assertNotIn("credentialCiphertext", self.detail(gateway, PROVIDER))
        audit = self.query("SELECT row_to_json(a) FROM operator_audit a WHERE target_id IN ('managed-a','managed-relay')")
        self.assertIn("fingerprint", audit)
        self.no_secrets(audit, "operator audit")
        persisted = self.query("SELECT row_to_json(p) FROM catalog_provider p WHERE id='managed-relay' UNION ALL "
                               "SELECT row_to_json(e) FROM catalog_endpoint e WHERE id='managed-a'")
        self.no_secrets(persisted, "PG catalog rows")
        def previews():
            return [r for r in jsonl_rows(self.root, "inference") if r.get("event") in ("send_to_provider", "send_to_provider_delta")]
        self.no_secrets(wait_for(previews, bool, "stored outbound diagnostic", timeout=18), "send_to_provider")
        for path in self.root.rglob("*"):
            if path.is_file() and path.suffix in (".log", ".json", ".jsonl"):
                self.no_secrets(path.read_bytes(), path.name)

    def rotate_override_clear(self, gateway, provider_key, version):
        row = self.detail(gateway, PROVIDER)
        self.assertEqual((row["credentialMode"], row["credentialMask"], row["credentialKeyVersion"]),
                         ("managed", provider_key[:4] + "****" + provider_key[-4:], version))
        self.assertNotIn("credentialFingerprint", row)
        self.assertEqual(self.detail(gateway, ENDPOINT)["credentialMode"], "inherit")
        self.upstream_accepts(gateway, provider_key)
        override = self.new_secret()
        self.put(gateway, ENDPOINT, {"managedApiKey": override})
        self.put(gateway, ENDPOINT, {"managedApiKey": None, "profile": None})
        self.upstream_accepts(gateway, override)
        second = self.new_secret()
        self.put(gateway, PROVIDER, {"managedApiKey": second})
        self.put(gateway, ENDPOINT, {"clearManagedApiKey": True})
        self.upstream_accepts(gateway, second)
        self.put(gateway, ENDPOINT, {"apiKeyEnv": "FIXTURE_UPSTREAM_KEY"})
        self.upstream_accepts(gateway, self.env_key)
        self.put(gateway, ENDPOINT, {"apiKeyEnv": ""})
        self.upstream_accepts(gateway, second)
        sealed = "SELECT credential_ciphertext FROM catalog_provider WHERE id='managed-relay'"
        before_move = self.query(sealed)
        self.supplier = self.stack.enter_context(fake_deepseek())
        self.put(gateway, PROVIDER, {"baseUrl": f"http://{HOST}:{self.supplier.server_port}"})
        self.upstream_accepts(gateway, second)
        self.assertEqual(self.query(sealed), before_move)
        audit = self.query("SELECT row_to_json(a) FROM operator_audit a WHERE target_id='managed-relay'")
        self.assertIn(hashlib.sha256(second.encode()).hexdigest()[:16], audit)
        return second

    def test_embedded_hot_updates(self):
        gateway = self.node(self.stack, "gateway", "embedded", {**self.db, KEK: self.old,
                            "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, "FIXTURE_UPSTREAM_KEY": self.env_key})
        first = self.new_secret()
        self.seed(gateway, first)
        current = self.rotate_override_clear(gateway, first, "v1")
        self.custom_auth(gateway, current)
        self.surfaces(gateway)
        team = self.query("SELECT team_id FROM account_member WHERE portal_access AND NOT deleted ORDER BY create_time DESC LIMIT 1").strip()
        members = "/admin/v1/api/accounts/teams/" + team + "/members"
        page = call(gateway, "GET", members + "?page=1&size=1", self.admin)
        self.assertEqual((page["total"], len(page["items"])), (1, 1))
        user = page["items"][0]
        self.assertEqual(call(gateway, "GET", members + "?q=" + user["id"], self.admin)["items"], [user])
        call(gateway, "GET", members + "?page=10002&size=1", self.admin, expect=400)
        catalog_only = provision_operator(gateway, self.admin, "catalog-reader", ["catalog"])["sessionToken"]
        call(gateway, "GET", members, catalog_only, expect=403)

    def control(self, stack, name, config):
        return self.node(stack, "control", name, {**self.db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, **config})

    def cluster(self, stack, name, keyring):
        control = self.control(stack, name + "-control", {KEK: keyring})
        url = f"http://{HOST}:{control}"
        protocol = self.node(stack, "protocol", name + "-protocol", {"CONTROL_BASE_URL": url, KEK: keyring, "FIXTURE_UPSTREAM_KEY": self.env_key})
        gateway = self.node(stack, "gateway", name + "-gateway", {"CONTROL_BASE_URL": url, "GATEWAY_CONTROL_MODE": "remote",
                            "GATEWAY_CONTROL_BASE_URL": url, "GATEWAY_PROTOCOL_MODE": "remote",
                            "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"})
        return control, gateway

    def test_remote_keyring_rollout_and_mismatched_replica(self):
        first = self.new_secret()
        with ExitStack() as initial:
            control = self.control(initial, "empty-control", {})
            self.assertEqual(get_json(control, "/readyz")[0], 200)
            error = self.put(control, PROVIDER, {"name": "Missing KEK", "managedApiKey": first}, expect=409)
            self.assertIn(KEK, error["message"])
        with ExitStack() as initial:
            control, gateway = self.cluster(initial, "old", self.old)
            self.seed(gateway, first)
            self.upstream_accepts(gateway, first)
        control, gateway = self.cluster(self.stack, "rolled", "v2:" + self.new + ",v1:" + self.old)
        self.upstream_accepts(gateway, first)
        rotated = self.new_secret()
        self.put(gateway, PROVIDER, {"managedApiKey": rotated})
        latest = self.rotate_override_clear(gateway, rotated, "v2")
        snapshot = call(control, "GET", "/internal/catalog/snapshot", self.internal)
        self.no_secrets(snapshot, "service catalog snapshot")
        sealed = next(r["managedCredential"] for r in snapshot["providers"] if r["id"] == "managed-relay")
        self.assertEqual(set(sealed), {"version", "ciphertext"})
        self.assertEqual(sealed["version"], "v2")
        self.assertEqual(set(snapshot["credentialKeyChecks"]), {"v2"})
        view = call(control, "GET", "/internal/routing/view", self.internal)["targets"]
        self.assertEqual(view["managed-a"]["credentialScope"], view["managed-b"]["credentialScope"])
        self.surfaces(gateway)
        with ExitStack() as faulty:
            bad = self.node(faulty, "protocol", "wrong-protocol", {"CONTROL_BASE_URL": f"http://{HOST}:{control}",
                            KEK: "v2:" + self.old, "FIXTURE_UPSTREAM_KEY": self.env_key})
            ready = wait_for(lambda: get_json(bad, "/readyz"), lambda r: r[0] == 503 and KEK in str(r[1]),
                             "mismatched Protocol readiness", timeout=20)
            self.no_secrets(ready, "failed readiness")
            headers = {"Authorization": "Bearer " + self.internal, "X-Request-Id": "credential-readiness",
                       "X-Attempt-Id": "credential-readiness-attempt", "X-Gateway-Endpoint-Id": "managed-a",
                       "X-Request-Deadline-Ms": str(int(time.time() * 1000) + 30000)}
            with post(bad, "/internal/chat/completions", {"model": "managed-public", "messages": [{"role": "user", "content": "hello"}]},
                      headers) as refused:
                self.assertEqual(refused.status, 503)
            self.assertTrue(self.supplier.calls.empty(), "The mismatched replica contacted the supplier")
            missing = self.control(faulty, "missing-control", {})
            wait_for(lambda: get_json(missing, "/readyz"), lambda r: r[0] == 503 and KEK in str(r[1]),
                     "missing Control readiness", timeout=20)
        self.upstream_accepts(gateway, latest)


if __name__ == "__main__":
    unittest.main()
