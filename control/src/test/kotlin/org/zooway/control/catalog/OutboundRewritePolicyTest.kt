package org.zooway.control.catalog

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.access.ModelKeyHeaderService
import org.zooway.control.catalog.policy.IsolationInput
import org.zooway.control.config.SystemConfigRepo
import tools.jackson.databind.node.ObjectNode

internal class OutboundRewritePolicyTest {
    private val provider = "deepseek-official"
    private val endpoint = "ds-flash"
    private fun patch(text: String) = catalogJson.readValue(text, ObjectNode::class.java)
    private val trace = """{"rewrite":{"body":{"openai-chat":[{"op":"set","path":"metadata.trace","generator":"uuid-v7"}]},
        "requestHeaders":[{"name":"X-Partner-Trace","from":"X-Ticket"}],
        "responseHeaders":[{"name":"X-Upstream-Request-Id","from":"x-request-id"}]}}"""

    @Test fun editsAreScopedVersionedAndPublishedWithoutChangingExistingTransport() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val service = CatalogOutboundSettings(store)
            val before = store.runtimeQuery.revision()
            service.transport("providers", provider, patch("""{"upstreamHeaders":{"X-Existing":"keep"},"proxy":{"type":"direct"}}"""), before)
            val stale = assertThrows(ResponseStatusException::class.java) {
                service.transport("providers", provider, patch(trace), before)
            }
            assertEquals(HttpStatus.CONFLICT, stale.statusCode)
            service.transport("providers", provider, patch(trace), before + 1)
            service.transport("providers", provider, patch("""{"upstreamHeaderGenerators":{"X-Stamp":"unix-millis"},"rewrite":null}"""))
            service.transport("endpoints", endpoint, patch("""{"rewrite":{"body":{"openai-chat":[]},"responseHeaders":[]}}"""))
            val snapshot = checkNotNull(store.runtimeQuery.snapshot(store.runtimeQuery.revision(), emptyMap()).outbound())
            val saved = snapshot.providers().getValue(provider)
            assertEquals(mapOf("X-Existing" to "keep"), saved.upstreamHeaders())
            assertEquals("direct", saved.proxy().type())
            assertEquals("uuid-v7", saved.rewrite().body().getValue("openai-chat").single().generator())
            assertEquals(patch(trace).get("rewrite"), store.listings.detail("providers", provider)["rewrite"])
            val local = snapshot.endpoints().getValue(endpoint).rewrite()
            assertEquals(0, local.body().getValue("openai-chat").size)
            assertEquals(0, local.responseHeaders().size)
            assertNull(local.requestHeaders())
            service.transport("providers", provider, patch("""{"proxy":{"type":"inherit"},"rewrite":{}}"""))
            val cleared = store.listings.detail("providers", provider)
            assertNull(cleared["rewrite"])
            assertNull(cleared["proxy"])
            assertEquals(patch("""{"X-Stamp":"unix-millis"}"""), cleared["upstreamHeaderGenerators"])
        }
    }

    @Test fun conflictingHeadersAreRejectedInEitherEditOrderAndRolledBack() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val service = CatalogOutboundSettings(store)
            val fixed = patch("""{"upstreamHeaders":{"x-partner-trace":"blocked"}}""")
            service.transport("endpoints", endpoint, fixed)
            val before = store.runtimeQuery.revision()
            assertThrows(ResponseStatusException::class.java) { service.transport("providers", provider, patch(trace)) }
            assertNull(store.listings.detail("providers", provider)["rewrite"])
            assertEquals(before, store.runtimeQuery.revision())
            service.transport("endpoints", endpoint, patch("""{"upstreamHeaders":{}}"""))
            service.transport("providers", provider, patch(trace))
            assertThrows(ResponseStatusException::class.java) { service.transport("endpoints", endpoint, fixed) }
            assertThrows(ResponseStatusException::class.java) {
                service.security(IsolationInput(extraBlockedUpstreamHeaders = listOf("X-TICKET")))
            }
            assertFalse("X-TICKET" in service.security().extraBlockedUpstreamHeaders)
            assertEquals(before + 2, store.runtimeQuery.revision())
        }
    }

    @Test fun aliasAddedAfterAForwardingRuleCannotOpenACredentialPath() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val service = CatalogOutboundSettings(store)
            val keys = ModelKeyHeaderService(SystemConfigRepo(pg.db), store.revisions)
            service.transport("providers", provider, patch("""{"rewrite":{"requestHeaders":[
                {"name":"X-Stainless-*"},{"name":"X-Trace","from":"X-App"}]}}"""))
            val version = store.runtimeQuery.revision()
            keys.update(ModelKeyHeaderService.Update(listOf("X-Other")))
            for (alias in listOf("X-Stainless-Custom", "X-app", "X-TRACE")) {
                val rejected = assertThrows(ResponseStatusException::class.java) {
                    keys.update(ModelKeyHeaderService.Update(listOf(alias)))
                }
                assertEquals(HttpStatus.BAD_REQUEST, rejected.statusCode)
                assertEquals(listOf("x-other"), keys.current().additionalHeaders)
            }
            assertEquals(version, store.runtimeQuery.revision())
        }
    }

    @Test fun rejectsUnknownFieldsReservedAliasesInvalidGroupsAndSecrets() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val service = CatalogOutboundSettings(store)
            SystemConfigRepo(pg.db).patchSite(mapOf("additionalKeyHeaders" to listOf("x-site-credential")))
            val before = store.runtimeQuery.revision()
            for (rules in listOf(
                """{"body":{"openai-chat":[{"op":"set","path":"stream","value":true}]}}""",
                """{"body":{"openai-chat":[{"op":"set","path":"user","generator":"env"}]}}""",
                """{"body":{"openai-chat":[null]}}""", """{"body":{"openai-chat":null}}""",
                """{"body":{"unknown-api":[]}}""", """{"unknown":[]}""",
                """{"requestHeaders":[{"from":"x-site-credential","name":"X-Partner"}]}""",
                """{"requestHeaders":[{"name":"X-Site-*"}]}""",
                """{"requestHeaders":[{"name":"X-gateway-*"}]}""",
                """{"responseHeaders":[{"name":"X-Other-*","from":"X-Ratelimit-*"}]}""",
                """{"responseHeaders":[{"from":"Set-Cookie","name":"X-Partner"}]}""",
                """{"requestHeaders":[{"name":"X-Trace","value":"x","extra":"typo"}]}""")) {
                val rejected = assertThrows(ResponseStatusException::class.java) {
                    service.transport("endpoints", endpoint, patch("""{"rewrite":$rules}"""))
                }
                assertEquals(HttpStatus.BAD_REQUEST, rejected.statusCode, rules)
            }
            val supplier = "custom-rewrite"
            store.items.provider(supplier, CatalogParty(name = "partner", baseUrl = "https://provider.example",
                apiKeyEnv = "EXAMPLE_KEY", providerAuth = RuntimeCatalog.ProviderAuth("header", "X-Ticket", null)))
            assertThrows(ResponseStatusException::class.java) { service.transport("providers", supplier, patch(trace)) }
            assertEquals(before + 1, store.runtimeQuery.revision())
            val details = store.listings.detail("providers", supplier)
            assertNotNull(details["providerAuth"])
            assertNull(details["rewrite"])
        }
    }
}
