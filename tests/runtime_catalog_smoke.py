"""Publish through Gateway and observe two live consumers switching to the new physical endpoint."""
import secrets
import time
import unittest
from contextlib import ExitStack
from pathlib import Path

from accounts_smoke import call, issue_model_key, postgres, wait_for_model_key
from chat_chain_smoke import HOST, fake_deepseek, post, service, service_directory


class RuntimeCatalogSmoke(unittest.TestCase):
    def test_single_jvm_and_catalog_restart(self):
        with service_directory() as directory, fake_deepseek() as supplier, postgres() as (db, _, _):
            root = Path(directory)
            admin = secrets.token_urlsafe(32)
            env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_CATALOG_REFRESH_INTERVAL": "200ms",
                   "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "100ms", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "2s", "STUDIO_TEST_KEY": "local-only",
                   "DEEPSEEK_API_KEY": "local-only", "DEEPSEEK_BASE_URL": f"http://{HOST}:{supplier.server_port}"}
            with service("gateway", env, root, real_catalog=True) as gateway:
                call(gateway, "GET", "/internal/catalog/snapshot", expect=404)
                call(gateway, "GET", "/admin/catalog/providers", expect=401)
                self.publish(gateway, admin, supplier.server_port)
                self.key = issue_model_key(gateway, admin, ["deepseek-flash", "studio-public"])
                self.assert_media_routes(gateway)
                self.assertIn("deepseek-flash", self.models(gateway))
                self.expect_route(gateway, supplier, "supplier-a")
                self.order(gateway, admin, ["b", "a"])
                self.expect_route(gateway, supplier, "supplier-b")
            with service("gateway", env, root, real_catalog=True) as restarted:
                wait_for_model_key(restarted, self.key)
                self.expect_route(restarted, supplier, "supplier-b")

    def assert_media_routes(self, gateway):
        # All published URL shapes must reach the model validator even on a team with no media models.
        for path in ("/gateway/v1/images/generations", "/gateway/api/v3/images/generations", "/gateway/api/v3/contents/generations/tasks",
                     "/gateway/api/v1/services/aigc/multimodal-generation/generation",
                     "/gateway/api/v1/services/aigc/image-generation/generation",
                     "/gateway/api/v1/services/aigc/video-generation/video-synthesis"):
            with self.subTest(path=path):
                error = call(gateway, "POST", path, self.key, body={}, expect=400)
                self.assertEqual(error.get("error", error)["message"], "Expected a media model")
        cursor = call(gateway, "GET", "/gateway/api/v1/tasks", self.key)
        self.assertEqual((cursor["data"], cursor["has_more"]), ([], False))
        numbered = call(gateway, "GET", "/gateway/api/v3/contents/generations/tasks", self.key)
        self.assertEqual((numbered["items"], numbered["total"]), ([], 0))
        call(gateway, "DELETE", "/gateway/api/v1/tasks/not-mine", self.key, expect=405)

    def test_remote_consumers_reload_and_refuse_new_calls_on_control_outage(self):
        with service_directory() as directory, ExitStack() as stack:
            root = Path(directory)
            supplier = stack.enter_context(fake_deepseek())
            admin, service_token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            db, _, _ = stack.enter_context(postgres())
            env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": service_token,
                   "CONTROL_CATALOG_REFRESH_INTERVAL": "200ms"}
            control_stack = stack.enter_context(ExitStack())
            control = control_stack.enter_context(service("control", env, root, real_catalog=True))
            base = f"http://{HOST}:{control}"
            runtime = {"CONTROL_BASE_URL": base, "CONTROL_ACCOUNTS_SERVICE_TOKEN": service_token,
                       "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "100ms", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "2s",
                       "CONTROL_CATALOG_REFRESH_INTERVAL": "200ms"}
            protocol = stack.enter_context(service("protocol", {**runtime, "STUDIO_TEST_KEY": "local-only",
                                           "BAILIAN_ENABLED": "false", "ARK_ENABLED": "false"}, root, real_catalog=True))
            gateway_env = {**runtime, "GATEWAY_CONTROL_MODE": "remote", "GATEWAY_CONTROL_BASE_URL": base,
                           "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"}
            gateway = stack.enter_context(service("gateway", gateway_env, root, real_catalog=True))
            self.publish(gateway, admin, supplier.server_port)
            self.key = issue_model_key(gateway, admin, ["studio-public"])
            self.assert_media_routes(gateway)
            self.expect_route(gateway, supplier, "supplier-a")
            self.order(gateway, admin, ["a", "b"], api_endpoints={"openai-chat": ["studio-b", "studio-a"],
                                                                  "openai-responses": ["studio-a"]})
            self.expect_route(gateway, supplier, "supplier-b")
            supplier.json_reply = 200, {"id": "resp-example", "object": "response", "status": "completed",
                                       "model": "supplier-a", "output": [], "usage": {"input_tokens": 2, "output_tokens": 1, "total_tokens": 3}}
            result = call(gateway, "POST", "/gateway/v1/responses", self.key, body={"model": "studio-public", "input": "hi"})
            self.assertEqual(result["model"], "studio-public")
            path, sent, _, _ = supplier.calls.get(timeout=2)
            self.assertEqual((path, sent["model"]), ("/responses", "supplier-a"))
            supplier.json_reply = None
            self.order(gateway, admin, ["a", "b"], api_endpoints={"openai-chat": ["studio-a"]})
            self.expect_route(gateway, supplier, "supplier-a")
            call(gateway, "POST", "/gateway/v1/responses", self.key, body={"model": "studio-public", "input": "hi"}, expect=404)
            self.endpoint(gateway, admin, "a", "supplier-a", provider_endpoint_id="ep-studio")
            self.expect_route(gateway, supplier, "ep-studio")
            self.endpoint(gateway, admin, "a", "supplier-a-updated")
            saved = call(gateway, "GET", "/admin/catalog/endpoints/studio-a", admin)
            self.assertEqual((saved["upstreamModel"], saved["providerEndpointId"]), ("supplier-a-updated", "ep-studio"))
            self.expect_route(gateway, supplier, "ep-studio")
            self.endpoint(gateway, admin, "a", "supplier-a-updated", provider_endpoint_id="")
            self.expect_route(gateway, supplier, "supplier-a-updated")
            self.order(gateway, admin, ["a", "b"])
            self.endpoint(gateway, admin, "a", "supplier-a-updated", enabled=False)
            self.expect_route(gateway, supplier, "supplier-b")
            self.order(gateway, admin, [], active=False)
            self.wait_for(lambda: "studio-public" not in self.models(gateway))
            def grant_withdrawn():
                with post(gateway, "/gateway/v1/chat/completions", self.prompt(), {"Authorization": "Bearer " + self.key}) as response:
                    response.read()
                    # A retired route can yield 404 while the last grant is still valid. Authorization runs first once refreshed.
                    self.assertIn(response.status, (403, 404))
                    self.assertTrue(supplier.calls.empty())
                    return response.status == 403
            self.wait_for(grant_withdrawn)
            self.order(gateway, admin, ["b"])
            self.expect_route(gateway, supplier, "supplier-b")
            control_stack.close()
            time.sleep(2.1)
            call(gateway, "GET", "/gateway/v1/models", self.key, expect=503)
            call(gateway, "POST", "/gateway/v1/chat/completions", self.key, body=self.prompt(), expect=503)
            self.assertTrue(supplier.calls.empty())
            cold = root / "cold"
            cold.mkdir()
            with service("gateway", gateway_env, cold, real_catalog=True) as fresh_gateway:
                call(fresh_gateway, "GET", "/gateway/v1/models", self.key, expect=503)

    @staticmethod
    def prompt():
        return {"model": "studio-public", "messages": [{"role": "user", "content": "local fixture"}]}

    def models(self, port):
        return {entry["id"] for entry in call(port, "GET", "/gateway/v1/models", self.key)["data"]}

    @staticmethod
    def wait_for(check):
        limit = time.monotonic() + 12
        while not check():
            if time.monotonic() >= limit:
                raise AssertionError("Catalog change never reached the runtime")
            time.sleep(0.12)

    def expect_route(self, port, supplier, wire_model):
        self.wait_for(lambda: "studio-public" in self.models(port))
        def matches():
            # Gateway can observe the new publication one refresh before the remote Protocol.
            try:
                reply = call(port, "POST", "/gateway/v1/chat/completions", self.key, body=self.prompt())
            except AssertionError as error:
                if "got 503" in str(error):
                    return False
                raise
            self.assertEqual(reply["model"], "studio-public")
            path, body, headers, _ = supplier.calls.get(timeout=2)
            self.assertEqual((path, headers["Authorization"]), ("/chat/completions", "Bearer local-only"))
            return body["model"] == wire_model
        self.wait_for(matches)

    @staticmethod
    def put(port, admin, path, body):
        call(port, "PUT", "/admin/catalog/" + path, admin, body, expect=204)

    def publish(self, port, admin, supplier):
        self.put(port, admin, "vendors/studio", {"name": "Studio"})
        self.put(port, admin, "models/studio-model", {"vendorId": "studio", "displayName": "Studio", "category": "chat"})
        self.put(port, admin, "providers/test-relay", {"name": "Test relay", "baseUrl": f"http://{HOST}:{supplier}", "apiKeyEnv": "STUDIO_TEST_KEY"})
        self.endpoint(port, admin, "a", "supplier-a")
        self.endpoint(port, admin, "b", "supplier-b")
        self.order(port, admin, ["a", "b"])

    def endpoint(self, port, admin, key, wire_model, enabled=True, provider_endpoint_id=None):
        self.put(port, admin, "endpoints/studio-" + key, {"providerId": "test-relay", "modelId": "studio-model",
                 "upstreamModel": wire_model, "providerEndpointId": provider_endpoint_id,
                 "protocols": ["openai-chat", "openai-responses"], "enabled": enabled})

    def order(self, port, admin, keys, active=True, api_endpoints=None):
        self.put(port, admin, "publications/studio-public", {"modelId": "studio-model", "active": active,
                 "apiEndpoints": api_endpoints or {},
                 "endpoints": [{"endpointId": "studio-" + key} for key in keys]})


if __name__ == "__main__":
    unittest.main()
