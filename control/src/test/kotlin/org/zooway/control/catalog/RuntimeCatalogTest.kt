package org.zooway.control.catalog

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.admin.catalog.RetryPoliciesController
import org.zooway.control.api.internal.routing.RuntimeCatalogController
import org.zooway.control.asTestOperator
import org.zooway.common.catalog.RuntimeCatalog.ChatFailover
import org.zooway.common.catalog.RuntimeCatalog.EndpointCheck
import org.zooway.common.catalog.RuntimeCatalog.TaskRetryRule
import org.zooway.control.PostgresFixture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

internal class RuntimeCatalogTest {
    private val admin = UUID.randomUUID().toString()
    private val service = UUID.randomUUID().toString()
    private val tokens = CatalogTokens(admin, service)
    private fun request(token: String) = MockHttpServletRequest().also { it.addHeader(HttpHeaders.AUTHORIZATION, "Bearer $token"); if (token == admin) it.asTestOperator() }
    private val retryOverrides = listOf(TaskRetryRule("kimi-official", 504, "overloaded", 1), TaskRetryRule(null, 429, null, 0))
    private val kimiProCandidates = listOf("kimi-k31-pro", "kimi-k31-pro-batch", "bl-kimi-k3.1-pro",
        "ark-kimi-k3-1-pro-261024", "bl-kimi-kimi-k3.1-pro")
    private val chatPolicy = ChatFailover(setOf(429, 503), mapOf("ds-flash" to setOf(504), "ds-pro" to emptySet()))

    @Test fun `prompt prefixes retain scope order and only replace a version on change or restoration`() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val prefixes = SystemPromptPrefixes(store)
            prefixes.write("global", "", "general", false)
            prefixes.write("endpoint", "ds-pro", "special", false)
            prefixes.write("endpoint", "ds-flash", "other", false)
            val original = prefixes.list()
            assertEquals(listOf("ds-flash", "ds-pro", ""), original.map { it.target() })
            val revision = store.runtimeQuery.revision()
            prefixes.write("endpoint", "ds-pro", "special", false)
            prefixes.write("endpoint", "ds-pro", null, false)
            assertEquals(original, prefixes.list())
            assertEquals(revision, store.runtimeQuery.revision())

            prefixes.write("endpoint", "ds-pro", null, true)
            prefixes.write("endpoint", "ds-pro", null, true)
            assertEquals(listOf(original.first(), original.last()), prefixes.list())
            assertEquals(revision + 1, store.runtimeQuery.revision())
            prefixes.write("endpoint", "ds-pro", "special", false)
            val restored = prefixes.list()[1]
            assertNotEquals(original[1].version(), restored.version())
            prefixes.write("endpoint", "ds-pro", "edited", false)
            val edited = store.runtime.snapshot { false }.second!!.systemPromptPrefixes()
            assertEquals(3, edited.size)
            assertEquals("edited", edited[1].prefix())
            assertNotEquals(restored.version(), edited[1].version())
            assertEquals(listOf(original.first(), original.last()), listOf(edited.first(), edited.last()))
            assertEquals(revision + 3, store.runtimeQuery.revision())
            assertEquals(3, pg.db.queryForObject("SELECT jsonb_array_length(system_prompt_prefixes) FROM catalog_global_policy", Int::class.java))
        }
    }

    @Test
    fun `reopening the catalog preserves its published provider`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            store.db.update("UPDATE catalog_provider SET name='Published name' WHERE id='kimi-official'")
            pg.reconnect()
            val api = store.admin(tokens)
            assertEquals("Published name", api.detail(request(admin), "providers", "kimi-official")["name"])
            assertEquals(listOf(TaskRetryRule(null, 429, null, 2)), store.runtimeQuery.taskRetryRules())
            assertEquals(ChatFailover(emptySet(), emptyMap()), store.runtimeQuery.chatFailover())
        }
    }

    private fun checkTaskRetryPublication(store: CatalogFixture) {
        val api = RetryPoliciesController(tokens, store.retry)
        val snapshots = RuntimeCatalogController(tokens, store.runtime)
        val seeded = api.rules(request(admin))
        assertEquals(listOf(TaskRetryRule(null, 429, null, 2)), seeded.body)
        val editor = request(admin).apply { addHeader(HttpHeaders.IF_MATCH, seeded.headers.eTag!!) }
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) {
            api.replace(request(service), emptyList())
        }.statusCode)
        api.replace(editor, retryOverrides)
        val cached = request(service).apply { addHeader(HttpHeaders.IF_NONE_MATCH, seeded.headers.eTag!!) }
        val published = snapshots.snapshot(cached)
        assertEquals(retryOverrides, published.body!!.taskRetryRules())
        assertEquals(HttpStatus.PRECONDITION_FAILED, assertThrows(ResponseStatusException::class.java) {
            api.replace(editor, emptyList())
        }.statusCode)
        for (invalid in listOf(retryOverrides + retryOverrides.first(), listOf(TaskRetryRule("missing", 504, null, 1)),
            listOf(TaskRetryRule(null, 200, null, 1)), listOf(TaskRetryRule(null, 504, null, -1)))) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                api.replace(request(admin), invalid)
            }.statusCode)
        }
        assertEquals(published.headers.eTag, api.rules(request(admin)).headers.eTag)
    }

    private fun checkChatFailoverPublication(store: CatalogFixture) {
        val api = RetryPoliciesController(tokens, store.retry)
        val stored = api.chat(request(admin))
        assertEquals(ChatFailover(emptySet(), emptyMap()), stored.body)
        assertThrows(ResponseStatusException::class.java) { api.chat(request(service), chatPolicy) }
        val editor = request(admin).apply { addHeader(HttpHeaders.IF_MATCH, stored.headers.eTag!!) }
        api.chat(editor, chatPolicy)
        val published = RuntimeCatalogController(tokens, store.runtime).snapshot(request(service))
        assertEquals(chatPolicy, published.body!!.chatFailover())
        assertEquals(published.headers.eTag, api.chat(request(admin)).headers.eTag)
        assertNotEquals(stored.headers.eTag, published.headers.eTag)
        assertEquals(HttpStatus.PRECONDITION_FAILED, assertThrows(ResponseStatusException::class.java) {
            api.chat(editor, ChatFailover(emptySet(), emptyMap()))
        }.statusCode)
        val invalid = listOf(ChatFailover(setOf(403), emptyMap()), ChatFailover(emptySet(), mapOf("missing" to setOf(500))),
            ChatFailover(emptySet(), mapOf("ds-flash" to setOf(200))))
        for (bad in invalid) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) { api.chat(request(admin), bad) }.statusCode)
        }
        assertEquals(published.headers.eTag, api.chat(request(admin)).headers.eTag)
    }

    @Test
    fun `catalog reopens with the edited candidate order and the same revision`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val snapshots = RuntimeCatalogController(tokens, store.runtime)
            val api = store.admin(tokens)
            val seeded = snapshots.snapshot(request(service))
            val rows = seeded.body!!
            assertEquals(kimiProCandidates, rows.publications().single { it.publicModel() == "kimi-k3.1-pro" }.endpointIds())
            assertEquals(listOf("bl-kimi-k3.1-pro"), rows.publications().single { it.publicModel() == "bailian/kimi-k3.1-pro" }.endpointIds())
            assertEquals("kimi-chat", rows.publications().single { it.publicModel() == "kimi-k3.1-pro" }.requestProfiles()["openai-chat"])
            val cached = request(service).apply { addHeader(HttpHeaders.IF_NONE_MATCH, seeded.headers.eTag!!) }
            assertEquals(HttpStatus.NOT_MODIFIED, snapshots.snapshot(cached).statusCode)
            assertThrows(ResponseStatusException::class.java) { snapshots.snapshot(request(admin)) }
            assertThrows(ResponseStatusException::class.java) { api.page(request(service), "models", null, null, null) }
            val operator = request(admin)
            api.provider(operator, "my-provider", CatalogParty("Local", baseUrl = "http://localhost:8199/v1", apiKeyEnv = "MY_PROVIDER_KEY"))
            api.endpoint(operator, "my-source", CatalogEndpoint("my-provider", "kimi-k3.1-pro", setOf("openai-chat"),
                upstreamModel = "model-at-source", apiKeyEnv = "MY_SOURCE_KEY"))
            snapshots.validation(request(service), snapshots.snapshot(request(service)).body!!.revision(),
                listOf(EndpointCheck("my-source", null)))
            api.publication(operator, "kimi-k3.1-pro", CatalogPublication("kimi-k3.1-pro", listOf(PublishedEndpoint("my-source"),
                PublishedEndpoint("kimi-k31-pro")), requestProfiles = mapOf("openai-chat" to "kimi-chat")))
            val edited = snapshots.snapshot(cached).body!!
            assertTrue(edited.revision() > rows.revision())
            assertEquals(listOf("my-source", "kimi-k31-pro"), edited.publications().single { it.publicModel() == "kimi-k3.1-pro" }.endpointIds())
            assertEquals("http://localhost:8199/v1", edited.providers().single { it.id() == "my-provider" }.baseUrl())
            assertEquals("MY_SOURCE_KEY", edited.endpoints().single { it.id() == "my-source" }.apiKeyEnv())
            assertEquals("kimi-chat", (api.detail(operator, "publications", "kimi-k3.1-pro")["requestProfiles"] as Map<*, *>)["openai-chat"])
            checkTaskRetryPublication(store)
            checkChatFailoverPublication(store)
            val rev = snapshots.snapshot(request(service)).body!!.revision()
            pg.reconnect()
            assertEquals(rev, snapshots.snapshot(request(service)).body!!.revision())
            assertEquals(retryOverrides, RetryPoliciesController(tokens, store.retry).rules(request(admin)).body)
            assertEquals(chatPolicy, RetryPoliciesController(tokens, store.retry).chat(request(admin)).body)
            api.endpoint(request(admin), "my-source", CatalogEndpoint("my-provider", "kimi-k3.1-pro", setOf("openai-chat"), false))
            val changed = snapshots.snapshot(request(service)).body!!
            assertEquals(false, changed.endpoints().single { it.id() == "my-source" }.enabled())
            assertEquals(listOf("kimi-k31-pro"), changed.publications().single { it.publicModel() == "kimi-k3.1-pro" }.endpointIds())
        }
    }

    @Test
    fun `only the checked configuration is routable and historical protocols survive an offline edit`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val db = CatalogFixture(pg.db, pg.tx)
            val snapshots = RuntimeCatalogController(tokens, db.runtime)
            val api = db.admin(tokens)
            val operator = request(admin)
            val internal = request(service)
            val original = CatalogEndpoint("kimi-official", "kimi-k3", setOf("openai-batch"))
            api.endpoint(operator, "review", original)
            api.publication(operator, "pending", CatalogPublication("kimi-k3", listOf(PublishedEndpoint("review"))))
            fun snapshot() = snapshots.snapshot(internal).body!!
            fun visible() = snapshot().publications().any { it.publicModel() == "pending" }
            val first = snapshot().revision()
            assertFalse(visible())
            val expanded = original.copy(protocols = setOf("openai-batch", "openai-chat"))
            api.endpoint(operator, "review", expanded)
            val ok = listOf(EndpointCheck("review", null))
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) { snapshots.validation(internal, first, ok) }.statusCode)
            snapshots.validation(internal, snapshot().revision(), listOf(EndpointCheck("review", "Unconfigured profile")))
            assertFalse(visible())
            val failed = snapshot().revision()
            snapshots.validation(internal, failed, listOf(EndpointCheck("review", "Credential unavailable")))
            assertEquals(failed, snapshot().revision())
            assertEquals("Unconfigured profile", api.detail(operator, "endpoints", "review")["validationError"])
            snapshots.validation(internal, snapshot().revision(), ok)
            assertTrue(visible())
            api.endpoint(operator, "review", expanded.copy(providerEndpointId = "ep-replacement"))
            assertEquals("rechecking", api.detail(operator, "endpoints", "review")["validationStatus"])
            assertTrue(visible())
            snapshots.validation(internal, snapshot().revision(), listOf(EndpointCheck("review", "Credential unavailable")))
            assertFalse(visible())
            assertEquals("Credential unavailable", api.detail(operator, "endpoints", "review")["validationError"])
            snapshots.validation(internal, snapshot().revision(), ok)
            val smaller = original.copy(protocols = setOf("openai-chat"))
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) { api.endpoint(operator, "review", smaller) }.statusCode)
            api.endpoint(operator, "review", expanded.copy(enabled = false))
            api.endpoint(operator, "review", smaller)
            assertFalse(visible())
            api.endpoint(operator, "review", CatalogEndpoint(enabled = true))
            snapshots.validation(internal, snapshot().revision(), ok)
            val endpoint = snapshot().endpoints().single { it.id() == "review" }
            assertEquals(setOf("openai-chat"), endpoint.protocols())
            assertTrue("openai-batch" in endpoint.taskProtocols())
            assertTrue(visible())
        }
    }

    @Test
    fun `merged factory models keep the original channel name and request contract for every snapshot alias`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val snapshot = CatalogFixture(pg.db, pg.tx).runtime.snapshot { false }.second!!
            val publications = snapshot.publications().associateBy { it.publicModel() }
            val endpoints = snapshot.endpoints().associateBy { it.id() }
            val chat = mapOf("openai-chat" to "bailian-chat")
            val bailian = chat + mapOf("openai-responses" to "bailian-responses", "anthropic-messages" to "bailian-messages")
            val ark = mapOf("openai-chat" to "ark-chat", "openai-responses" to "ark-responses", "anthropic-messages" to "ark-messages")
            val arkKimi = ark + ("openai-chat" to "ark-kimi-chat")

            fun alias(model: String, name: String, id: String, profiles: Map<String, String>) {
                val publication = publications.getValue(name)
                val endpoint = endpoints.getValue(id)
                assertEquals(model, publication.modelId(), name)
                assertEquals(listOf(id), publication.endpointIds(), name)
                assertEquals(profiles, publication.requestProfiles(), name)
                assertEquals(model, endpoint.modelId(), id)
                assertEquals(name, endpoint.upstreamModel(), id)
                assertEquals(profiles.keys, endpoint.protocols(), id)
                assertEquals(profiles, endpoint.requestProfiles(), id)
                assertTrue(id in publications.getValue(model).endpointIds(), id)
            }

            alias("deepseek-v4.1-flash", "deepseek-v4-1-flash-260910", "ark-deepseek-v4-1-flash-260910", ark)
            alias("deepseek-v4.1-flash", "vanchin/deepseek-v4.1-flash", "bl-vanchin-deepseek-v4.1-flash", chat)
            alias("deepseek-v4.1-flash-1017", "deepseek-v4-1-flash-261017", "ark-deepseek-v4-1-flash-261017", ark)
            alias("deepseek-v4.1-flash-1017", "vanchin/deepseek-v4.1-flash-1017", "bl-vanchin-deepseek-v4.1-flash-1017", chat)
            alias("deepseek-v4-pro-0813", "deepseek-v4-pro-ga-260813", "ark-deepseek-v4-pro-ga-260813", ark)
            alias("deepseek-v4-pro-0813", "vanchin/deepseek-v4-pro-0813", "bl-vanchin-deepseek-v4-pro-0813", chat)
            alias("deepseek-v4-flash-0731", "deepseek-v4-flash-ga-260731", "ark-deepseek-v4-flash-ga-260731", ark)
            alias("kimi-k3.1-pro", "kimi-k3-1-pro-261024", "ark-kimi-k3-1-pro-261024", arkKimi)
            alias("kimi-k3.1-pro", "kimi/kimi-k3.1-pro", "bl-kimi-kimi-k3.1-pro", chat)
            alias("kimi-k3", "kimi/kimi-k3", "bl-kimi-kimi-k3", chat)
            alias("glm-5.3", "ZHIPU/GLM-5.3", "bl-zhipu-glm-5.3", chat)
            alias("glm-5.3-flash", "ZHIPU/GLM-5.3-Flash", "bl-zhipu-glm-5.3-flash", chat)
            alias("glm-5.3-flash", "glm-5-3-flash-260828", "ark-glm-5-3-flash-260828", ark)
            alias("qwen3.8-max-0902", "qwen3.8-max-2026-09-02", "bl-qwen3.8-max-2026-09-02", bailian)
            for (id in listOf("bl-qwen3.8-max-0902", "bl-qwen3.8-max-2026-09-02")) {
                assertEquals(131_072L, endpoints.getValue(id).maxOutputTokens() ?: -1L, id)
            }
            // A positive cap would rewrite uploaded Batch files even for postpaid teams.
            for (id in kimiProCandidates + listOf("kimi-k3", "kimi-k3-batch", "bl-kimi-k3", "bl-kimi-kimi-k3")) {
                assertNull(endpoints.getValue(id).maxOutputTokens(), id)
            }
            assertEquals(false, endpoints.getValue("ark-deepseek-v4-1-flash-261017").requestStreamUsage())

            for (name in listOf("deepseek-v4-1-flash-economy-261017", "deepseek-flash", "deepseek-v4-pro",
                "kimi-k3.1-pro-prime", "kimi/kimi-k3.1-pro-highspeed", "glm-5.3-prime", "ZHIPU/GLM-5.3-FlashX", "qwen3.8-max")) {
                assertEquals(name, publications.getValue(name).modelId())
            }
        }
    }

    @Test
    fun `PostgreSQL startup seeds the model directory once and preserves operator changes`() {
        PostgresFixture.open().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val snapshots = RuntimeCatalogController(tokens, store.runtime)
            val api = store.admin(tokens)
            val initial = snapshots.snapshot(request(service)).body!!
            assertEquals(393_216L, initial.endpoints().single { it.id() == "ds-flash" }.maxOutputTokens() ?: -1L)
            assertEquals(1_048_576L, pg.db.endpointContextWindow("ds-flash"))
            api.model(request(admin), "deepseek-flash", CatalogModel(
                contextWindow = 32_768, maxOutputTokens = 512, description = "Custom limits"))
            api.model(request(admin), "deepseek-v4-pro", CatalogModel(contextWindow = -1, maxOutputTokens = -1))
            val kimi = initial.publications().single { it.publicModel() == "kimi-k3.1-pro" }
            assertEquals(kimiProCandidates, kimi.endpointIds())
            checkTaskRetryPublication(store)
            checkChatFailoverPublication(store)
            api.provider(request(admin), "kimi-official", CatalogParty("Studio Kimi", baseUrl = "https://example.invalid/v1", apiKeyEnv = "STUDIO_KIMI_KEY"))
            val edited = snapshots.snapshot(request(service)).body!!
            assertEquals(512L, edited.endpoints().single { it.id() == "ds-flash" }.maxOutputTokens() ?: -1L)
            assertNull(edited.endpoints().single { it.id() == "ds-pro" }.maxOutputTokens())
            pg.migrate()
            val reopened = snapshots.snapshot(request(service)).body!!
            assertEquals(edited, reopened)
            val flash = api.detail(request(admin), "models", "deepseek-flash")
            assertEquals(32_768L, flash["contextWindow"])
            assertEquals(512L, flash["maxOutputTokens"])
            assertEquals("Custom limits", flash["description"])
            assertEquals(-1L, pg.db.endpointContextWindow("ds-pro"))
            assertEquals("STUDIO_KIMI_KEY", reopened.providers().single { it.id() == "kimi-official" }.apiKeyEnv())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE cardinality(granted_models)>0", Int::class.java))
        }
    }
}
