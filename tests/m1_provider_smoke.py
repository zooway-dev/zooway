"""Check factory key presence on the responding Protocol without fetching models."""
import json
import secrets
import unittest
from unittest.mock import patch

import accounts_smoke
from accounts_smoke import AccountsFixture, call, provision_operator
from chat_chain_smoke import HOST, gateway_pair
from managed_provider_keys_smoke import model_directory


PATH = "/admin/v1/api/diagnostics/providers/preset-credentials"
FACTORY = ("deepseek-official", "kimi-official", "bailian-beijing", "volcengine-ark-beijing",
           "amazon-bedrock", "google-vertex", "openrouter")


class M1ProviderSmoke(AccountsFixture):
    @classmethod
    def start_services(cls, resources):
        cls.directory = resources.enter_context(model_directory())

        def with_key(env, key):
            # AccountsFixture replaces the complete Spring provider list with its A/B/C loopback suppliers.
            config = json.loads(env["SPRING_APPLICATION_JSON"])
            for provider, name in (("deepseek-official", "DEEPSEEK_API_KEY"), ("kimi-official", "MOONSHOT_API_KEY")):
                config["protocol"]["providers"].append({
                    "id": provider, "api-key-env": name, "base-url": f"http://{HOST}:{cls.directory.server_port}",
                    "protocols": [{"id": "openai-chat"}],
                })
            return {**env, key: secrets.token_urlsafe(32), "SPRING_APPLICATION_JSON": json.dumps(config)}

        def separate_instances(root, protocol_env, embedded_env, remote_env):
            return gateway_pair(root, with_key(protocol_env, "DEEPSEEK_API_KEY"),
                                with_key(embedded_env, "MOONSHOT_API_KEY"), remote_env)

        with patch.object(accounts_smoke, "gateway_pair", separate_instances):
            super().start_services(resources)

    def test_flags_are_local_read_only_and_catalog_only(self):
        reader = provision_operator(self.remote, self.admin, "preset-reader", ["catalog"])["sessionToken"]
        denied = provision_operator(self.remote, self.admin, "preset-denied", ["audit", "operations"])["sessionToken"]
        revision = "SELECT revision FROM catalog_global_policy WHERE id=1"
        before = self.query_db(revision)
        for gateway, configured in ((self.remote, "deepseek-official"), (self.embedded, "kimi-official")):
            call(gateway, "GET", PATH, expect=401)
            call(gateway, "GET", PATH, denied, expect=403)
            for path in (PATH, PATH + "?providerId=A&apiKeyEnv=MOCK_MODEL_KEY"):
                flags = call(gateway, "GET", path, reader)
                self.assertEqual(set(flags), set(FACTORY))
                for provider in FACTORY:
                    self.assertEqual(set(flags[provider]), {"configured"})
                    self.assertIs(flags[provider]["configured"], provider == configured)
        self.assertEqual(self.query_db(revision), before)
        self.assertTrue(self.directory.calls.empty(), "presence checks fetched the model list")
        self.assertTrue(all(server.calls.empty() for server in self.upstreams.values()), "unexpected inference")
        # A concurrent destination edit must not redirect the first operator's connection check.
        provider = "/admin/v1/api/catalog/providers/first-discovery"
        directory = "/admin/v1/api/diagnostics/providers/first-discovery/discover-models"
        base = f"http://{HOST}:{self.directory.server_port}"
        call(self.control, "POST", provider, reader,
             {"name": "Discovery", "baseUrl": base + "/first", "apiKeyEnv": "MOCK_MODEL_KEY"}, expect=204)
        seen = call(self.remote, "GET", provider, reader)["catalogRevision"]
        call(self.control, "PUT", provider, reader, {"baseUrl": base + "/second"}, expect=204)
        for gateway in (self.remote, self.embedded):
            call(gateway, "POST", directory + f"?expectedRevision={seen}", reader, expect=409)
        self.assertTrue(self.directory.calls.empty(), "discovery followed an unreviewed destination edit")
        current = call(self.remote, "GET", provider, reader)["catalogRevision"]
        for gateway, query in ((self.remote, f"?expectedRevision={current}"), (self.embedded, "")):
            self.assertTrue(call(gateway, "POST", directory + query, reader)["ok"])
            self.assertEqual(self.directory.calls.get(timeout=2)[0], "/second/models")


if __name__ == "__main__":
    unittest.main()
