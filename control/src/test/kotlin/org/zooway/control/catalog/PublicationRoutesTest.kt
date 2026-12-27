package org.zooway.control.catalog

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.internal.access.GatewayAccessController
import org.zooway.control.api.internal.routing.RuntimeCatalogController
import org.zooway.control.api.portal.catalog.CatalogDirectoryController
import org.zooway.control.asTestOperator
import org.zooway.control.catalog.runtime.ModelDirectoryFacade
import org.zooway.control.catalog.runtime.ModelDirectoryQuery
import org.zooway.control.pricing.*
import org.zooway.control.routing.pools.BusinessPoolPreviewQuery
import java.math.BigDecimal
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class PublicationRoutesTest {
    private val key = UUID.randomUUID().toString()
    private val service = UUID.randomUUID().toString()
    private val tokens = CatalogTokens(key, service)
    private val admin = MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization", "Bearer $key") }
    private val internal = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $service") }
    private val chat = "openai-chat"
    private val responses = "openai-responses"
    private val name = "studio"

    private fun checkRoutes(store: CatalogFixture, visible: (Map<String, Set<String>>, Int?) -> Unit) {
        val api = store.admin(tokens)
        val snapshots = RuntimeCatalogController(tokens, store.runtime)
        val source = CatalogEndpoint("kimi-official", "kimi-k3", setOf(chat, responses))
        for (id in listOf("A", "B")) api.endpoint(admin, id, source)
        api.endpoint(admin, "C", source.copy(protocols = setOf(chat)))
        store.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id IN ('A','B','C')")
        val published = CatalogPublication("kimi-k3", listOf(PublishedEndpoint("A", true), PublishedEndpoint("B", true)),
            guestVisible = true, guestPriceMode = "MAX", apiEndpoints = mapOf(chat to listOf("B", "A"), responses to listOf("A")))
        api.publication(admin, name, published)
        api.publication(admin, "other", published.copy(apiEndpoints = mapOf(responses to listOf("B"))))
        fun current(model: String = name) = snapshots.snapshot(internal).body!!.publications().single { it.publicModel() == model }
        assertEquals(published.apiEndpoints, current().apiEndpoints())
        assertEquals(published.apiEndpoints, api.detail(admin, "publications", name)["apiEndpoints"])
        assertEquals(mapOf(responses to listOf("B")), current("other").apiEndpoints())
        visible(mapOf(chat to setOf("A", "B"), responses to setOf("A")), 20)

        val version = snapshots.snapshot(internal).headers.eTag
        for (invalid in listOf(published.copy(apiEndpoints = mapOf(chat to listOf("A", "A"))),
                published.copy(apiEndpoints = mapOf(chat to listOf("C"))),
                published.copy(endpoints = published.endpoints.orEmpty() + PublishedEndpoint("C"), apiEndpoints = mapOf(responses to listOf("C"))))) {
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) { api.publication(admin, name, invalid) }.statusCode)
        }
        assertEquals(version, snapshots.snapshot(internal).headers.eTag)
        api.endpoint(admin, "A", source.copy(enabled = false))
        assertEquals(mapOf(chat to listOf("B"), responses to emptyList()), current().apiEndpoints())
        visible(mapOf(chat to setOf("B")), 20)
        api.endpoint(admin, "A", source.copy(enabled = true))
        store.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='A'")
        api.publication(admin, name, published.copy(apiEndpoints = mapOf(chat to listOf("A"))))
        assertEquals(listOf("A"), current().endpointIds())
        visible(mapOf(chat to setOf("A")), 10)
        api.publication(admin, name, published.copy(apiEndpoints = mapOf(chat to emptyList())))
        assertEquals(mapOf(chat to emptyList<String>()), current().apiEndpoints())
        assertTrue(current().endpointIds().isEmpty())
        visible(emptyMap(), null)
        api.publication(admin, name, published.copy(apiEndpoints = emptyMap()))
        assertEquals(listOf("A", "B"), current().endpointIds())
        visible(mapOf(chat to setOf("A", "B"), responses to setOf("A", "B")), 20)
        val alternate = CatalogPublication("kimi-k3.1-pro", listOf(PublishedEndpoint("kimi-k31-pro")))
        api.publication(admin, name, alternate)
        assertEquals("kimi-k3.1-pro", current().modelId())
        assertEquals(2, store.db.queryForObject("""SELECT count(*) FROM catalog_publication_endpoint
            WHERE public_model=? AND deleted AND model_id='kimi-k3'""", Int::class.java, name))
        api.publication(admin, name, published.copy(apiEndpoints = emptyMap()))
        assertEquals(listOf("A", "B"), current().endpointIds())
        assertEquals(3, store.db.queryForObject("SELECT count(*) FROM catalog_publication_endpoint WHERE public_model=?", Int::class.java, name))
        store.revisions.change { store.db.update("UPDATE catalog_publication SET deleted=true WHERE public_model=?", name) }
        assertFalse(snapshots.snapshot(internal).body!!.publications().any { it.publicModel() == name })
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { api.detail(admin, "publications", name) }.statusCode)
        visible(emptyMap(), null)
    }

    @Test
    fun `Bedrock Converse publishes only explicitly mapped client APIs after validation`() {
        PostgresFixture.dml().use { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val config = store.admin(tokens)
            val runtime = RuntimeCatalogController(tokens, store.runtime)
            val mapped = CatalogEndpoint("amazon-bedrock", "kimi-k3", setOf(BEDROCK_CONVERSE),
                protocolConversions = mapOf(chat to BEDROCK_CONVERSE))
            config.endpoint(admin, "bedrock", mapped)
            val publication = CatalogPublication("kimi-k3", listOf(PublishedEndpoint("bedrock")), guestVisible = true)
            config.publication(admin, name, publication)
            assertTrue(pg.db.protocolSupport(arrayOf(name))[name].isNullOrEmpty())
            runtime.validation(internal, runtime.snapshot(internal).body!!.revision(),
                listOf(org.zooway.common.catalog.RuntimeCatalog.EndpointCheck("bedrock", null)))
            val endpoint = runtime.snapshot(internal).body!!.endpoints().single { it.id() == "bedrock" }
            assertEquals(setOf(BEDROCK_CONVERSE), endpoint.protocols())
            assertEquals(setOf(chat), endpoint.approvedProtocols())
            val capability = pg.db.protocolSupport(arrayOf(name)).getValue(name).single()
            assertEquals(chat, capability.protocol)
            assertEquals("converted", capability.mode)
            assertEquals(BEDROCK_CONVERSE, capability.conversions.single().outboundProtocol)
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                config.publication(admin, name, publication.copy(apiEndpoints = mapOf(BEDROCK_CONVERSE to listOf("bedrock"))))
            }.statusCode)
        }
    }

    @Test
    fun `candidate edits keep a draft and its contract tags until explicitly changed`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = CatalogFixture(pg.db, pg.tx).admin(tokens)
            val type = "kimi-k3"
            api.endpoint(admin, "standby", CatalogEndpoint("kimi-official", type, setOf(chat)))
            api.publication(admin, name, CatalogPublication(type, listOf(PublishedEndpoint(type, true)),
                active = false, contractTags = setOf("signed"), apiEndpoints = mapOf(chat to listOf(type))))
            api.publication(admin, name, CatalogPublication(endpoints = listOf(PublishedEndpoint("standby"), PublishedEndpoint(type))))
            val draft = api.detail(admin, "publications", name)
            assertEquals(false, draft["active"])
            assertEquals(listOf("signed"), draft["contractTags"])
            assertEquals(mapOf(chat to listOf(type)), draft["apiEndpoints"])
            assertEquals(listOf(PublishedEndpoint("standby", false, type), PublishedEndpoint(type, true, type)), draft["endpoints"])
            assertTrue(pg.db.publicationEndpoints().getValue(name).isEmpty())
            api.publication(admin, name, CatalogPublication(contractTags = emptySet(), apiEndpoints = emptyMap(), endpoints = emptyList()))
            val cleared = api.detail(admin, "publications", name)
            assertEquals(emptyList<String>(), cleared["contractTags"])
            assertEquals(emptyList<PublishedEndpoint>(), cleared["endpoints"])
            assertEquals(emptyMap<String, List<String>>(), cleared["apiEndpoints"])
        }
    }

    @Test
    fun mixedTextPreviewAndSaveKeepRealModelsOrderedWithoutReducingActivePromises() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val store = CatalogFixture(pg.db, pg.tx)
            val api = store.admin(tokens)
            val primary = CatalogModel("moonshot", "Large", "chat", contextWindow = 131072L, maxOutputTokens = 8192L,
                inputModalities = setOf("text", "image"), outputModalities = setOf("text"), capabilities = setOf("tools", "vision"))
            api.model(admin, "large", primary)
            api.model(admin, "small", primary.copy(displayName = "Small", contextWindow = 32768L, maxOutputTokens = 4096L,
                inputModalities = setOf("text"), capabilities = setOf("tools")))
            api.endpoint(admin, "a", CatalogEndpoint("kimi-official", "large", setOf(chat, responses, "openai-batch")))
            api.endpoint(admin, "b", CatalogEndpoint("deepseek-official", "small", setOf(chat, "openai-batch")))
            val single = CatalogPublication("large", listOf(PublishedEndpoint("a", true)), guestVisible = true)
            val mixed = single.copy(endpoints = listOf(PublishedEndpoint("a", true), PublishedEndpoint("b")),
                apiEndpoints = mapOf(chat to listOf("b", "a"), responses to listOf("a")), allowMixedModels = true)
            fun version() = store.publicationQuery.revision()
            fun reject(body: CatalogPublication, revision: Long? = version()) {
                val before = version()
                assertEquals(409, assertThrows(ResponseStatusException::class.java) {
                    api.publication(admin, name, body, revision)
                }.statusCode.value())
                assertEquals(before, version())
            }
            reject(mixed)
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id IN ('a','b')")
            reject(mixed.copy(allowMixedModels = false))
            reject(mixed.copy(endpoints = listOf(PublishedEndpoint("a"), PublishedEndpoint("b", modelId = "large"))))
            reject(mixed.copy(apiEndpoints = emptyMap()))
            reject(mixed.copy(apiEndpoints = mapOf(chat to listOf("b"))))
            reject(mixed.copy(apiEndpoints = mapOf("openai-batch" to listOf("a", "b"))))
            reject(mixed, null)
            api.publication(admin, name, single)
            reject(mixed)
            api.publication(admin, name, CatalogPublication(active = false))
            val before = version()
            val draft = mixed.copy(active = true)
            val preview = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(api.preview(admin, name, draft))
            assertEquals(before, version())
            assertEquals(before, preview.path("catalogRevision").longValue())
            assertEquals(32768L, preview.at("/mixedRoutes/openai-chat/contextWindow").longValue())
            assertEquals(4096L, preview.at("/mixedRoutes/openai-chat/maxOutputTokens").longValue())
            assertEquals("deepseek-official", preview.at("/endpoints/1/providerId").asString(""))
            assertTrue(preview.at("/endpoints/1/publicQuote").isBoolean)
            assertFalse(preview.at("/endpoints/1/publicQuote").booleanValue())
            api.publication(admin, name, draft, before)
            reject(draft, before)
            reject(CatalogPublication(allowMixedModels = false))
            api.publication(admin, name, CatalogPublication(contractTags = setOf("signed")))
            val saved = api.detail(admin, "publications", name)
            assertEquals(true, saved["allowMixedModels"])
            assertEquals(listOf(PublishedEndpoint("a", true, "large"), PublishedEndpoint("b", false, "small")), saved["endpoints"])
            assertEquals(mapOf(chat to setOf("a", "b"), responses to setOf("a")), pg.db.publicationEndpoints()[name])
            assertEquals(listOf("b", "a"), BusinessPoolPreviewQuery(pg.db).published(name, chat).toList())
            fun current() = store.runtimeQuery.snapshot(version(), emptyMap()).publications().single { it.publicModel() == name }
            assertEquals(emptyList<String>(), current().apiEndpoints()[chat])
            assertEquals(listOf("b", "a"), current().mixedRoutes().getValue(chat).endpointIds())
            assertEquals(409, assertThrows(ResponseStatusException::class.java) {
                api.model(admin, "small", CatalogModel(maxOutputTokens = 2048))
            }.statusCode.value())
            api.endpoint(admin, "b", CatalogEndpoint(enabled = false))
            assertEquals(listOf("a"), current().mixedRoutes().getValue(chat).endpointIds())
            val directory = ModelDirectoryQuery(pg.db, pg.tx)
            val public = directory.consistent { cards(visible(null, null, name), null, null, 0)!!.rows.single() }
            assertEquals(32768L, public["contextWindow"])
            assertEquals(4096L, public["maxOutputTokens"])
            assertEquals(listOf("tools"), public["capabilities"])
            assertEquals(listOf("text"), public["inputModalities"])
            assertFalse(public.containsKey("endpoints"))
            api.publication(admin, name, single.copy(apiEndpoints = emptyMap(), allowMixedModels = false))
            assertTrue(current().mixedRoutes().isEmpty())
            assertEquals(listOf("a"), current().endpointIds())
        }
    }

    @Test
    fun `endpoint edits preserve omitted and null settings until explicitly cleared`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val catalog = CatalogFixture(pg.db, pg.tx)
            val api = catalog.admin(tokens)
            val conversions = mapOf("anthropic-messages" to chat)
            val support = mapOf(chat to mapOf("tools" to false))
            api.endpoint(admin, "guarded", CatalogEndpoint("kimi-official", "kimi-k3", setOf(chat),
                requestStreamUsage = false, protocolConversions = conversions, capabilitySupport = support))
            fun detail() = api.detail(admin, "endpoints", "guarded")
            fun edit(json: String) = api.endpoint(admin, "guarded", pg.mapper.readValue(json, CatalogEndpoint::class.java))
            edit("""{"providerId":"kimi-official","modelId":"kimi-k3","protocols":["openai-chat"],"profile":null}""")
            edit("""{"capabilitySupport":null,"protocolConversions":null,"enabled":null,"requestStreamUsage":null}""")
            assertEquals(conversions, detail()["protocolConversions"])
            assertEquals(pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(support), detail()["capabilitySupport"])
            assertEquals(false, detail()["requestStreamUsage"])
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) { edit("""{"protocolConversions":{}}""") }.statusCode)
            edit("""{"enabled":false}""")
            edit("""{"capabilitySupport":{},"protocolConversions":{},"inheritStreamUsage":true}""")
            assertEquals(false, detail()["enabled"])
            assertEquals(emptyMap<String,String>(), detail()["protocolConversions"])
            assertEquals(pg.mapper.createObjectNode(), detail()["capabilitySupport"])
            assertNull(detail()["requestStreamUsage"])
        }
    }

    @Test
    fun `converted protocols appear only after approval and directory explains a mixed candidate pool`() {
        PostgresFixture.dml().use { pg ->
            val catalog = CatalogFixture(pg.db, pg.tx)
            val config = catalog.admin(tokens)
            val runtime = RuntimeCatalogController(tokens, catalog.runtime)
            val msg = "anthropic-messages"
            val gemini = "google-gemini"
            val viaChat = CatalogEndpoint("kimi-official", "kimi-k3", setOf(chat), protocolConversions = mapOf(msg to chat))
            config.endpoint(admin, "bridge", viaChat)
            config.endpoint(admin, "native", CatalogEndpoint("kimi-official", "kimi-k3", setOf(msg)))
            config.publication(admin, name, CatalogPublication("kimi-k3", listOf(PublishedEndpoint("bridge"), PublishedEndpoint("native")),
                guestVisible = true, apiEndpoints = mapOf(msg to listOf("native","bridge"))))
            fun snapshot() = runtime.snapshot(internal).body!!
            fun support() = pg.db.protocolSupport(arrayOf(name))[name].orEmpty()
            fun approve(id: String) = runtime.validation(internal, snapshot().revision(),
                listOf(org.zooway.common.catalog.RuntimeCatalog.EndpointCheck(id, null)))
            assertTrue(support().isEmpty())
            approve("bridge")
            assertEquals(listOf("bridge"), snapshot().publications().single { it.publicModel() == name }.apiEndpoints()[msg])
            assertEquals("converted", support().single().mode)
            assertEquals(chat, support().single().conversions.single().outboundProtocol)
            assertTrue(support().single().conversions.single().limitations.isNotEmpty())
            approve("native")
            assertEquals("mixed", support().single().mode)
            config.endpoint(admin, "bridge", viaChat.copy(protocolConversions = mapOf(msg to chat, gemini to chat)))
            val pending = snapshot().endpoints().single { it.id() == "bridge" }
            assertEquals(setOf(chat, msg), pending.approvedProtocols())
            assertEquals(setOf(chat), pending.protocols())
            assertEquals("mixed", support().single().mode)
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                config.endpoint(admin, "bridge", viaChat)
            }.statusCode)
            assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                config.endpoint(admin, "invalid", viaChat.copy(protocolConversions = mapOf(msg to gemini)))
            }.statusCode)
        }
    }

    @Test
    fun `Postgres directory price and team permissions use only sources published for each API`() {
        PostgresFixture.dml().use { pg ->
            val env = MockEnvironment().withProperty("control.accounts.admin-token", key).withProperty("control.accounts.service-token", service)
            val credentials = AccountFixture(pg.db, pg.tx).credentials(env)
            val directory = CatalogDirectoryController(credentials, ModelDirectoryFacade(ModelDirectoryQuery(pg.db, pg.tx), PricingQuery(pg.db)))
            val gateway = GatewayAccessController(credentials, AccountFixture(pg.db, pg.tx).gatewayAccess)
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,granted_models) VALUES (?,'Studio',ARRAY[?::text])", team, name)
            val prices = pricingAdmin(pg.db, pg.tx)
            var priced = false
            checkRoutes(CatalogFixture(pg.db, pg.tx)) { expected, amount ->
                if (!priced) {
                    for ((id, value) in mapOf("A" to 10, "B" to 20)) {
                        prices.card(id, CardVersion("CNY", Rates(output = BigDecimal.valueOf(value.toLong()))))
                        prices.endpoint(id, "SALE", EndpointVersion(cardId = id))
                    }
                    prices.policy(name, PolicyVersion(emptyList(), guestMode = "ENDPOINT_LIST"))
                    priced = true
                }
                val access = gateway.access(internal).body!!
                assertEquals(expected, access.publicationEndpoints()[name])
                assertEquals(expected.isNotEmpty(), name in access.teamModels()[team].orEmpty())
                for (protocol in listOf(chat, responses)) for (id in listOf("A", "B")) {
                    assertEquals(id in expected[protocol].orEmpty(), pg.db.queryForObject("SELECT ${publishedEndpointAllowed("?", "?", "?")}",
                        Boolean::class.java, name, protocol, id))
                }
                val guest = MockHttpServletRequest()
                if (amount == null) assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) {
                    directory.detail(guest, null, name) }.statusCode)
                else {
                    val details = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(directory.detail(guest, null, name).body)
                    assertEquals(expected.keys, details["protocols"].values().map {
                        assertTrue(it.isString)
                        it.stringValue()
                    }.toSet())
                    assertEquals(amount, details["price"]["prices"][0]["rates"]["output"].intValue())
                }
            }
        }
    }
}
