package org.zooway.control.catalog

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.access.AccessSnapshot
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.*
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.management.AccountAdministrationService.Models
import org.zooway.control.accounts.management.AccountAdministrationService.NewTeam
import org.zooway.control.api.internal.access.GatewayAccessController
import org.zooway.control.api.admin.billing.PricingController
import org.zooway.control.api.portal.catalog.CatalogDirectoryController
import org.zooway.control.asTestOperator
import org.zooway.control.catalog.publication.ModelFilter
import org.zooway.control.catalog.runtime.ModelDirectoryFacade
import org.zooway.control.catalog.runtime.ModelDirectoryQuery
import org.zooway.control.pricing.*
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal class CatalogDirectoryTest {
    private fun request(token: String? = null) = MockHttpServletRequest().also {
        if (token != null) it.addHeader("Authorization", "Bearer $token")
    }
    private fun status(expected: HttpStatus, action: () -> Unit) =
        assertEquals(expected, assertThrows(ResponseStatusException::class.java, action).statusCode)

    private val guest = request()
    private val adminToken = UUID.randomUUID().toString()
    private val serviceToken = UUID.randomUUID().toString()
    private val admin = request(adminToken).asTestOperator()
    private val gateway = request(serviceToken)
    private val vision = CatalogModel("vendor", "Vision reader", "chat", modelCode = "vendor-vision-v2", description = "Reads diagrams",
        version = "v2", contextWindow = 32768, maxOutputTokens = 4096, inputModalities = setOf("text", "image"),
        outputModalities = setOf("text"), capabilities = setOf("tools"), releaseDate = LocalDate.of(2025, 8, 1),
        lifecycle = "preview", tags = setOf("vision"), documentationUrl = "https://example.org/spec", license = "Apache-2.0")
    private val route = CatalogEndpoint("internal-provider", "vision", setOf("openai-chat"), upstreamModel = "private-wire-id")
    private val published = CatalogPublication("vision", listOf(PublishedEndpoint("ep-a", true), PublishedEndpoint("ep-b", false)),
        guestVisible = true, guestPriceMode = "MIN")

    private inner class Catalog(val pg: PostgresFixture) {
        val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", adminToken)
            .withProperty("control.accounts.service-token", serviceToken))
        val config = CatalogFixture(pg.db, pg.tx).admin(CatalogTokens(adminToken, serviceToken))
        val directory = CatalogDirectoryController(credentials, ModelDirectoryFacade(ModelDirectoryQuery(pg.db, pg.tx), PricingQuery(pg.db)))
        val prices = pricingAdmin(pg.db, pg.tx)
        init {
            config.vendor(admin, "vendor", CatalogParty("Author"))
            config.provider(admin, "internal-provider", CatalogParty("Private source"))
            config.model(admin, "vision", vision)
            config.endpoint(admin, "ep-a", route)
            config.endpoint(admin, "ep-b", route.copy(protocols = setOf("openai-responses")))
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id IN ('ep-a','ep-b')")
        }
    }

    @Test
    fun `reference edits preserve exact strings and unrelated metadata while restricting both read paths`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            val pricing = PricingController(c.credentials, c.prices, EndpointCostsQuery(pg.db))
            fun viewer(vararg permissions: String) = request(adminToken).apply {
                setAttribute(OperatorIdentity::class.java.name, OperatorIdentity(UUID.randomUUID(), "staff", permissions.toSet()))
            }
            val catalogOnly = viewer("catalog")
            val priceOnly = viewer("pricing")
            val audit = viewer("audit")
            fun write(json: String, actor: MockHttpServletRequest = admin) = c.config.model(actor, "vision",
                CatalogModel(purchaseReference = catalogJson.readTree(json)))
            fun reference() = c.config.detail(admin, "models", "vision")["purchaseReference"]
            pg.db.update("""UPDATE catalog_model SET metadata='{"future":{"extra":null}}' WHERE id='vision'""")
            val miss = "0.200000000000000001"
            val out = "0.200000000000000002"
            write("""{"currency":"USD","cacheMiss":"$miss","cacheHit":"0","output":"1"}""")
            write("""{"cacheMiss":null,"output":"$out"}""")
            write("null", catalogOnly)
            c.config.model(catalogOnly, "vision", CatalogModel(version = "v3"))
            val expected = mapOf("currency" to "USD", "cacheMiss" to miss, "cacheHit" to "0", "output" to out)
            assertEquals(expected, reference())
            assertEquals(expected, pricing.endpointCosts(priceOnly, "ep-a", null).single()["purchaseReference"])
            assertFalse(pricing.endpointCosts(audit, "ep-a", null).single().containsKey("purchaseReference"))
            assertFalse(pricing.endpointCosts(priceOnly, "ep-a", Instant.now()).single().containsKey("purchaseReference"))
            for (actor in listOf(catalogOnly, audit)) {
                assertFalse(c.config.detail(actor, "models", "vision").containsKey("purchaseReference"))
                assertFalse(c.config.page(actor, "models", 1, 5, "Vision reader").toString().contains("purchaseReference"))
                status(HttpStatus.FORBIDDEN) { write("""{"cacheMiss":""}""", actor) }
            }
            for (bad in listOf("[]", """{"currency":"EUR"}""", """{"extra":"1"}""", """{"output":0.1}""",
                """{"output":"-1"}""", """{"cacheHit":"1e1"}""", """{"output":"0.1234567890123456789"}""")) {
                status(HttpStatus.BAD_REQUEST) { write(bad) }
            }
            assertEquals(expected, reference())
            c.config.publication(admin, "vision", published)
            for (response in listOf(c.directory.detail(guest, null, "vision").body, c.directory.list(guest, null, ModelFilter()).body)) {
                assertFalse(response.toString().contains("purchaseReference"))
                assertFalse(response.toString().contains(miss))
            }
            write("""{"cacheMiss":"","cacheHit":"","output":""}""")
            assertNull(reference())
            assertTrue(pg.db.queryForObject("""SELECT metadata='{"future":{"extra":null}}'::jsonb FROM catalog_model WHERE id='vision'""",
                Boolean::class.java)!!)
        }
    }

    @Test
    fun `publication display overrides select the same card for search facets ranking and detail and never edit siblings`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            fun detail(name: String = "vision") = c.directory.detail(guest, null, name).body!!
            fun listing(filter: ModelFilter) = c.directory.list(guest, null, filter).body!!
            c.config.model(admin, "vision", CatalogModel(tags = setOf("featured", "vision", "hot"), releaseDate = LocalDate.now()))
            c.config.publication(admin, "vision", published.copy(badges = listOf("new"), lifecycle = "deprecated"))
            c.config.publication(admin, "alias", published)
            pg.db.update("""UPDATE catalog_publication SET metadata=metadata || '{"other":{"hold":null}}' WHERE public_model='vision'""")
            c.config.model(admin, "competing", vision.copy(modelCode = "competing", tags = setOf("hot"), releaseDate = LocalDate.of(2020, 1, 1)))
            c.config.endpoint(admin, "competing", route.copy(modelId = "competing"))
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='competing'")
            c.config.publication(admin, "competing", CatalogPublication("competing", listOf(PublishedEndpoint("competing")), guestVisible = true))
            val page = listing(ModelFilter(q = "deprecated", tag = "new", lifecycle = "deprecated"))
            assertEquals(detail(), (page["items"] as List<*>).single())
            assertEquals(mapOf("chat" to 1L), (page["facets"] as Map<*, *>)["categories"])
            assertEquals(listOf("vision", "new"), detail()["tags"])
            assertEquals(false, detail()["autoNew"])
            assertEquals(0L, listing(ModelFilter(q = "featured"))["total"])
            assertEquals(detail("competing"), (listing(ModelFilter(size = 1))["items"] as List<*>).single())
            val alias = detail("alias")
            assertEquals(listOf("featured", "hot", "vision"), alias["tags"])
            assertEquals("preview", alias["lifecycle"])
            c.config.publication(admin, "vision", CatalogPublication(badges = emptyList()))
            assertEquals(listOf("vision"), detail()["tags"])
            assertEquals(false, detail()["autoNew"])
            assertEquals("deprecated", detail()["lifecycle"])
            assertEquals(0L, listing(ModelFilter(tag = "new"))["total"])
            c.config.publication(admin, "vision", CatalogPublication(lifecycle = ""))
            assertNull(detail()["lifecycle"])
            for (invalid in listOf(CatalogPublication(badges = listOf("other")), CatalogPublication(lifecycle = "sold"),
                CatalogPublication(badges = emptyList(), inheritBadges = true),
                CatalogPublication(lifecycle = "active", inheritLifecycle = true))) {
                status(HttpStatus.BAD_REQUEST) { c.config.publication(admin, "vision", invalid.copy(guestVisible = false)) }
            }
            c.config.publication(admin, "vision", CatalogPublication(inheritBadges = true))
            assertNull(detail()["lifecycle"])
            assertEquals(true, detail()["autoNew"])
            assertEquals(alias["tags"], detail()["tags"])
            c.config.publication(admin, "vision", CatalogPublication(inheritLifecycle = true))
            assertEquals("preview", detail()["lifecycle"])
            assertEquals(alias, detail("alias"))
            assertEquals(detail(), (listing(ModelFilter(size = 1))["items"] as List<*>).single())
            assertTrue(pg.db.queryForObject("""SELECT metadata='{"other":{"hold":null}}'::jsonb FROM catalog_publication WHERE public_model='vision'""",
                Boolean::class.java)!!)
        }
    }

    @Test
    fun `factory promotions populate only the chosen models and retain guest visibility defaults`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val promoted = pg.db.queryForList("""SELECT m.id, unnest(m.tags) AS tag FROM catalog_model m
                WHERE cardinality(m.tags)>0 ORDER BY m.id""").map { it["id"] to it["tag"] }
            assertEquals(listOf("deepseek-flash" to "hot", "kimi-k3" to "new", "qwen3.8-flash" to "recommended"), promoted)
            assertEquals(0, pg.db.queryForObject("""SELECT count(*) FROM catalog_publication p
                JOIN catalog_model m ON p.model_id=m.id WHERE cardinality(m.tags)>0 AND p.guest_visible""", Int::class.java))
        }
    }

    @Test
    fun `factory realtime speech models are discoverable separately from audio processing`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            val realtime = setOf("qwen-audio-3.1-realtime-plus", "qwen-audio-3.1-realtime-flash")
            pg.db.update("""UPDATE catalog_endpoint SET enabled=true,validation_status='passed',approved_protocols=protocols
                WHERE 'dashscope-realtime'=ANY(protocols)""")
            pg.db.update("UPDATE catalog_publication SET active=true,guest_visible=true WHERE model_id=ANY(?::text[])", realtime.toTypedArray())
            val page: JsonNode = pg.mapper.valueToTree(c.directory.list(guest, null, ModelFilter(category = "realtime")).body)
            assertEquals(realtime, page["items"].values().map { it["publicModel"].asString() }.toSet())
            assertTrue(page["items"].values().all { it["category"].asString() == "realtime" })
            assertEquals(0L, c.directory.list(guest, null, ModelFilter(category = "audio")).body!!["total"])
        }
    }

    // Independent of the factory JSON. Unknown fields must remain unknown even for a sibling snapshot.
    private fun expectedLimits(id: String) = when (id) {
        "deepseek-flash", "deepseek-v4-pro" -> 1_048_576L to 393_216L
        "kimi-k3.1-pro-prime", "kimi/kimi-k3.1-pro-highspeed", "stepfun/step-5-preview" ->
            1_048_576L to 1_048_576L
        "antdigital/Ling-3.1-flash" -> 1_048_576L to 262_144L
        "glm-5.3", "glm-5.3-prime", "glm-5.2-fast-preview", "ZHIPU/GLM-5.3-FlashX",
        "xiaomi/mimo-v2.6-pro-ultraspeed" -> 1_048_576L to 131_072L
        "qwen4-max", "qwen3.8-max", "qwen3.8-max-0902", "qwen3.8-flash", "qwen3.8-27b",
        "qwen3.8-2.4t-a95b", "qwen3.7-flash", "qwen3.7-flash-2026-07-15" -> 1_000_000L to 131_072L
        "qwen-audio-3.1-realtime-flash", "qwen-audio-3.1-realtime-plus" -> 262_144L to 16_384L
        "unisound/unisound-u2" -> 163_840L to 65_536L
        "MiniMax/MiniMax-M3.1-Flash", "deepseek-v4.1-flash", "deepseek-v4.1-flash-1017",
        "deepseek-v4-pro-0813" -> 1_000_000L to -1L
        "kimi-k3", "kimi-k3.1-pro", "glm-5.3-flash", "glm-5-2-260617", "doubao-seed-2-1-lite-260915",
        "doubao-seed-2-1-pro-260915", "doubao-seed-evolving", "deepseek-v4-1-flash-economy-261017" ->
            1_048_576L to -1L
        "qwen3.8-omni-flash" -> -1L to 131_072L
        else -> -1L to -1L
    }

    @Test
    fun `factory descriptions and discovery fields include only verified common limits`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val modalities = setOf("text", "image", "audio", "video")
            val capabilities = setOf("reasoning", "tool-calling", "vision", "prompt-caching", "async-task", "realtime-websocket")
            val rows = pg.db.query("""SELECT id,$CARD_COLUMNS FROM catalog_model m WHERE NOT deleted""",
                { row, _ -> catalogRow(row) })
            assertEquals(52, rows.size)
            for (row in rows) {
                val id = row["id"].toString()
                val name = row["displayName"] as String
                assertTrue(name.isNotBlank() && name != id, id)
                assertTrue((row["description"] as String).trim().length in 30..70, id)
                for (key in listOf("inputModalities", "outputModalities")) {
                    val values = row[key] as List<*>
                    assertTrue(values.isNotEmpty() && values.all { it in modalities }, id)
                }
                val supported = row["capabilities"] as List<*>
                assertTrue(supported.all { it in capabilities }, id)
                // Compare the published category to the seed's capabilities, independently of the adapter names.
                val output = row["outputModalities"]
                when {
                    "realtime-websocket" in supported -> assertEquals("realtime", row["category"], id)
                    output == listOf("image") -> assertEquals("image", row["category"], id)
                    output == listOf("video") -> assertEquals("video", row["category"], id)
                }
                val (context, outputLimit) = expectedLimits(id)
                assertEquals(context, row["contextWindow"], id)
                assertEquals(outputLimit, row["maxOutputTokens"], id)
            }
            val image = rows.single { it["id"] == "qwen-image-3.0" }
            assertTrue((image["documentationUrl"] as String).startsWith("https://help.aliyun.com/"))
            assertEquals(listOf("image"), image["outputModalities"])
            assertTrue("reasoning" in (rows.single { it["id"] == "qwen3.8-flash" }["capabilities"] as List<*>))
        }
    }

    @Test
    fun `factory vendors group Qwen and Wan under the same name in admin search and guest facets`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val names = pg.db.queryForList("SELECT id,name FROM catalog_vendor WHERE NOT deleted").associate { it["id"] to it["name"] }
            assertEquals(mapOf(
                "alibaba" to "阿里巴巴", "deepseek" to "深度求索 DeepSeek", "doubao" to "字节豆包",
                "moonshot" to "月之暗面 Kimi", "zhipu" to "智谱 AI", "minimax" to "MiniMax", "kling" to "快手可灵",
                "antdigital" to "蚂蚁数科", "stepfun" to "阶跃星辰", "xiaomi" to "小米", "unisound" to "云知声",
            ), names)
            val c = Catalog(pg)
            val adminPage: JsonNode = pg.mapper.valueToTree(c.config.page(admin, "models", 1, 100, "阿里巴巴"))
            val families = pg.db.queryForList("SELECT id FROM catalog_model WHERE id LIKE 'qwen%' OR id LIKE 'wan%'", String::class.java)
            assertTrue(families.containsAll(listOf("qwen3.8-flash", "wan3.0-video")))
            assertEquals(families.size, adminPage["total"].asInt())
            assertEquals(families.toSet(), adminPage["items"].values().map { it["id"].asString() }.toSet())
            assertTrue(adminPage["items"].values().all { it["vendorId"].asString() == "alibaba" && it["vendorName"].asString() == "阿里巴巴" })
            val flash: JsonNode = pg.mapper.valueToTree(c.config.page(admin, "models", 1, 1, "DeepSeek V4.1 Flash"))
            assertEquals("deepseek-v4.1-flash", flash["items"][0]["id"].asString())
            assertEquals(3, flash["total"].asInt())
            val editions: JsonNode = pg.mapper.valueToTree(c.config.page(admin, "models", 1, 3, "deepseek v4.1 flash"))
            assertEquals("deepseek-v4.1-flash", editions["items"][0]["id"].asString())
            assertEquals(setOf("deepseek-v4.1-flash", "deepseek-v4-1-flash-economy-261017", "deepseek-v4.1-flash-1017"),
                editions["items"].values().map { it["id"].asString() }.toSet())
            pg.db.update("""UPDATE catalog_endpoint SET enabled=true, validation_status='passed', approved_protocols=protocols
                WHERE model_id IN ('qwen3.8-flash','wan3.0-video')""")
            pg.db.update("UPDATE catalog_publication SET active=true,guest_visible=true WHERE public_model IN ('qwen3.8-flash','wan3.0-video')")
            val page: JsonNode = pg.mapper.valueToTree(c.directory.list(guest, null, ModelFilter(vendorIds=listOf("alibaba"))).body)
            assertEquals(setOf("qwen3.8-flash", "wan3.0-video"), page["items"].values().map { it["publicModel"].asString() }.toSet())
            val vendor = page["facets"]["vendors"].values().single()
            assertEquals("alibaba", vendor["id"].asString())
            assertEquals("阿里巴巴", vendor["name"].asString())
            assertEquals(2, vendor["count"].asInt())
        }
    }

    @Test
    fun `promotion tiers sort before pagination while newest mixes dates and months independently of tags`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            fun card(id: String, day: String? = null, month: String? = null, vararg tags: String) {
                c.config.model(admin, id, vision.copy(modelCode = id, releaseDate = day?.let(LocalDate::parse),
                    releaseMonth = month, tags = tags.toSet()))
                c.config.endpoint(admin, id, route.copy(modelId = id))
                pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id=?", id)
                c.config.publication(admin, id, CatalogPublication(id, listOf(PublishedEndpoint(id)), guestVisible = true))
            }
            card("rank-featured", "2025-09-01", "2030-01", "featured", "hot")
            card("rank-recommended", null, "2025-10", "recommended")
            card("rank-hot", null, "2026-01", "new", "hot")
            card("rank-new", "2026-04-02", null, "new")
            card("rank-a", "2026-05-01", null, "hotfix", "renew", "unfeatured")
            card("rank-b", "2026-05-01")
            card("rank-month", null, "2026-05")
            card("rank-absent")
            // The writer normalizes tags. Exercise older, mixed-case rows in this test schema as well.
            pg.db.update("UPDATE catalog_model SET tags=ARRAY['hOt','FEATURED'] WHERE id='rank-featured'")
            pg.db.update("UPDATE catalog_model SET tags=ARRAY['New','HOT'] WHERE id='rank-hot'")

            fun names(filter: ModelFilter): List<String> {
                val page = requireNotNull(c.directory.list(guest, null, filter).body)
                assertEquals(8L, page["total"])
                return (page["items"] as List<*>).map { (it as Map<*, *>)["publicModel"] as String }
            }
            val first = ModelFilter(q = "rank-", size = 3)
            assertEquals(listOf("rank-recommended", "rank-featured", "rank-hot"), names(first))
            assertEquals(listOf("rank-new", "rank-a", "rank-b"), names(first.copy(page = 1)))
            assertEquals(listOf("rank-month", "rank-absent"), names(first.copy(page = 2)))
            assertEquals(listOf("rank-a", "rank-b", "rank-month", "rank-new", "rank-hot", "rank-recommended",
                "rank-featured", "rank-absent"), names(first.copy(sort = "newest", size = 20)))
        }
    }

    @Test
    fun `facets count visible publications independently of pagination and a retirement removes new routes`() {
        PostgresFixture.dml().use { pg ->
            val c = Catalog(pg)
            c.config.vendor(admin,"vendor",CatalogParty("Author",logoUrl="https://brand.example/logo.svg"))
            c.config.publication(admin,"fixture-alpha",published)
            c.config.publication(admin,"fixture-beta",published.copy(guestVisible=false))
            val filters = ModelFilter(q="fixture-", vendorIds=listOf("vendor","absent"), modalities=listOf("image","text"),
                protocols=listOf("openai-chat","unavailable"), capabilities=listOf("tools"),minContext=8192,sort="newest")
            val first: JsonNode = pg.mapper.valueToTree(c.directory.list(guest,null,filters).body)
            assertEquals(1,first["total"].asInt())
            assertEquals("https://brand.example/logo.svg",first["items"][0]["vendor"]["logoUrl"].asString())
            assertEquals(1,first["facets"]["protocols"]["openai-chat"].asInt())
            val beyond: JsonNode = pg.mapper.valueToTree(c.directory.list(guest,null,filters.copy(page=2)).body)
            assertEquals(0,beyond["items"].size())
            assertEquals(first["facets"],beyond["facets"])
            val search: JsonNode = pg.mapper.valueToTree(c.config.page(admin,"publications",2,1,"fixture-"))
            assertEquals(2,search["total"].asInt())
            assertEquals("fixture-beta",search["items"][0]["publicModel"].asString())
            c.config.retire(admin,"endpoints","ep-a")
            c.config.retire(admin,"endpoints","ep-b")
            assertEquals(0L,c.directory.list(guest,null,filters).body!!["total"])
            assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM catalog_endpoint WHERE id IN ('ep-a','ep-b') AND deleted",Int::class.java))
        }
    }

    @Test
    fun `admin edits model facts and only selected public sale prices reach filtered pages and details`() {
        PostgresFixture.dml().use { pg ->
            val c = Catalog(pg)
            with(c.config) {
                publication(admin, "/public/vision", published)
                // Keep two distinct cards for the second-page pricing and cross-model link assertions.
                model(admin, "other", vision.copy(modelCode = "vendor-vision-other"))
                endpoint(admin, "wrong-model", route.copy(modelId = "other"))
                pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='wrong-model'")
                publication(admin, "another", published.copy(modelId = "other",
                    endpoints = listOf(PublishedEndpoint("wrong-model")), guestPriceMode = "NONE"))
                provider(admin, "another-provider", CatalogParty("Alternate source"))
                for (change in listOf(route.copy(modelId = "other"), route.copy(providerId = "another-provider"))) {
                    val conflict = assertThrows(ResponseStatusException::class.java) { endpoint(admin, "ep-a", change) }
                    assertEquals(HttpStatus.CONFLICT, conflict.statusCode)
                    assertTrue(conflict.reason!!.contains("new endpoint ID"))
                    assertEquals("ENDPOINT_BINDING_IMMUTABLE", conflict.body.properties?.get("code"))
                }
                assertEquals("internal-provider", detail(admin, "endpoints", "ep-a")["providerId"])
                assertEquals("vision", detail(admin, "endpoints", "ep-a")["modelId"])
                val overlap = route.copy(protocols = setOf("openai-chat", "openai-responses"), providerEndpointId = "private-wire-endpoint")
                endpoint(admin, "ep-b", overlap)
                pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='ep-b'")
                assertEquals("private-wire-endpoint", detail(admin, "endpoints", "ep-b")["providerEndpointId"])
                val error = assertThrows(ResponseStatusException::class.java) {
                    publication(admin, "public/vision", published.copy(endpoints = listOf(PublishedEndpoint("wrong-model"))))
                }
                assertEquals(HttpStatus.CONFLICT, error.statusCode)
                assertEquals("PUBLICATION_ENDPOINT_MODEL_MISMATCH", error.body.properties?.get("code"))
                assertEquals("接入点 wrong-model 不属于模型 vision", error.reason)
                val english = assertThrows(ResponseStatusException::class.java) {
                    UiLanguage.EN.inContext {
                        publication(admin, "public/vision", published.copy(endpoints = listOf(PublishedEndpoint("wrong-model"))))
                    }
                }
                assertEquals("Endpoint wrong-model belongs to a different model than vision", english.reason)
                assertEquals(published.endpoints!!.map { it.copy(modelId = "vision") },
                    detail(admin, "publications", "/public/vision")["endpoints"])
                assertEquals("private-wire-id", (page(admin, "endpoints", null, null, null) as List<*>).filterIsInstance<Map<*, *>>().single { it["id"] == "ep-a" }["upstreamModel"])
                assertEquals(vision.contextWindow, detail(admin, "models", "vision")["contextWindow"])
                status(HttpStatus.UNAUTHORIZED) { page(guest, "endpoints", null, null, null) }
            }
            with(c.prices) {
                card("public-price", CardVersion("CNY", Rates(output = BigDecimal.TEN)))
                card("unlisted-price", CardVersion("CNY", Rates(output = BigDecimal.ONE)))
                endpoint("ep-a", "SALE", EndpointVersion(cardId = "public-price"))
                endpoint("ep-b", "SALE", EndpointVersion(cardId = "unlisted-price"))
                policy("public/vision", PolicyVersion(emptyList(), guestMode = "ENDPOINT_LIST"))
            }
            val filter = ModelFilter(q = "DIAGRAM", vendorId = "vendor", category = "chat", inputModality = "image",
                capability = "tools", tag = "vision", lifecycle = "preview", page = 1, size = 1)
            val page: JsonNode = pg.mapper.valueToTree(c.directory.list(guest, null, filter).body)
            assertEquals(2L, page["total"].longValue())
            val card = page["items"][0]
            assertEquals("public/vision", card["publicModel"].asString())
            assertEquals("vendor-vision-v2", card["modelCode"].asString())
            assertEquals(listOf("openai-chat", "openai-responses"), card["protocols"].values().map { it.asString() })
            assertEquals(2L, c.directory.list(guest, null, ModelFilter(q = "vendor-vision")).body!!["total"])
            assertEquals("2025-08-01", card["releaseDate"].asString())
            assertEquals(4096, card["maxOutputTokens"].intValue())
            assertEquals("Author", card["vendor"]["name"].asString())
            assertEquals(10, card["price"]["prices"][0]["rates"]["output"].intValue())
            val detail: JsonNode = pg.mapper.valueToTree(c.directory.detail(guest, null, "/public/vision").body)
            assertEquals(card, detail)
            for (privateValue in listOf("internal-provider", "private-wire-id", "private-wire-endpoint", "ep-b", "public-price", "purchase", "groupIds")) {
                assertFalse(card.toString().contains(privateValue), privateValue)
            }
            assertNull(c.directory.detail(guest, null, "another").body!!["price"])
            val outputImage = c.directory.list(guest, null, filter.copy(outputModality = "image")).body!!
            assertEquals(0L, outputImage["total"])
            assertTrue((outputImage["items"] as List<*>).isEmpty())
            c.config.retire(admin, "endpoints", "ep-b")
            assertEquals(listOf("openai-chat"), c.directory.detail(guest, null, "public/vision").body!!["protocols"])
            status(HttpStatus.BAD_REQUEST) { c.directory.list(guest, null, ModelFilter(size = 0)) }
        }
    }

    @Test
    fun `the model page and detail quote live and Batch endpoints separately for each audience`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val model = "kimi-k3"
            val batch = "kimi-k3-batch"
            val publications = CatalogFixture(pg.db, pg.tx).publications
            val directory = ModelDirectoryFacade(ModelDirectoryQuery(pg.db, pg.tx), PricingQuery(pg.db))
            assertFalse(pg.db.queryForObject("""SELECT public_quote FROM catalog_publication_endpoint
                WHERE public_model=? AND endpoint_id=?""", Boolean::class.java, model, batch)!!)
            pg.db.update("""UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols
                WHERE id IN (?,?)""", model, batch)
            val online = PublishedEndpoint(model, true)
            val publication = CatalogPublication(model, listOf(online, PublishedEndpoint(batch)), guestVisible = true, guestPriceMode = "MIN")
            publications.save(model, publication)
            val live = Rates(BigDecimal("1.20"), BigDecimal("4.80"), BigDecimal("19.20"))
            val offline = live.scaled(BigDecimal("0.5"))
            val pricing = pricingAdmin(pg.db, pg.tx)
            for ((id, rates) in listOf(model to live, batch to offline)) {
                pricing.card(id, CardVersion("CNY", rates))
                pricing.endpoint(id, "SALE", EndpointVersion(cardId = id))
            }
            pricing.policy(model, PolicyVersion(listOf(QuoteRule("retail", "ENDPOINT_LIST")), guestMode = "ENDPOINT_LIST"))

            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'member','test')", user)
            fun team(mode: String): UUID {
                val id = UUID.randomUUID()
                pg.db.update("""INSERT INTO account_team(id,name,billing_mode,granted_models)
                    VALUES (?,?,?,ARRAY[?::text])""", id, mode, mode, model)
                pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, id)
                return id
            }
            val postpaid = team("POSTPAID")
            val prepaid = team("PREPAID")
            fun entry(teamId: UUID?): JsonNode {
                val viewer = if (teamId == null) null else user
                val page = directory.list(viewer, teamId, ModelFilter(q = model, size = 1, sort = "price_asc"))
                val detail = directory.detail(viewer, teamId, model)
                assertEquals(1L, page["total"])
                assertEquals(detail, (page["items"] as List<*>).single())
                return pg.mapper.valueToTree(detail)
            }
            fun checkRange(price: JsonNode, expected: Rates) {
                val range = price.at("/prices/0/payableRates")
                assertEquals(pg.mapper.valueToTree<JsonNode>(expected.forDisplay()), range["min"])
                assertEquals(range["min"], range["max"])
            }
            assertTrue(entry(null)["batchPrice"].isNull)
            publications.save(model, publication.copy(endpoints = listOf(online, PublishedEndpoint(batch, true))))
            val visitor = entry(null)
            assertFalse(visitor["priceHidden"].booleanValue())
            assertEquals(pg.mapper.valueToTree<JsonNode>(live.forDisplay()), visitor.at("/price/prices/0/rates"))
            assertEquals(pg.mapper.valueToTree<JsonNode>(offline.forDisplay()), visitor.at("/batchPrice/prices/0/rates"))
            val contract = entry(postpaid)
            checkRange(contract["price"], live)
            checkRange(contract["batchPrice"], offline)
            val restricted = entry(prepaid)
            checkRange(restricted["price"], live)
            assertTrue(restricted["batchPrice"].isNull)
            pg.db.update("INSERT INTO catalog_prepaid_batch_grant(team_id,public_model,endpoint_id) VALUES (?,?,?)", prepaid, model, batch)
            assertEquals(contract, entry(prepaid))

            publications.save(model, publication.copy(guestPriceMode = "NONE"))
            val hidden = entry(null)
            assertTrue(hidden["priceHidden"].booleanValue())
            assertTrue(hidden["price"].isNull && hidden["batchPrice"].isNull)
            val negotiated = entry(postpaid)
            assertFalse(negotiated["priceHidden"].booleanValue())
            checkRange(negotiated["price"], live)
            checkRange(negotiated["batchPrice"], offline)

            // A publication routing only Batch keeps its original price field, even with an online endpoint linked.
            publications.save(model, CatalogPublication(apiEndpoints = mapOf("openai-batch" to listOf(batch))))
            val only = entry(prepaid)
            checkRange(only["price"], offline)
            assertEquals(only["batchPrice"], only["price"])
            publications.closeBatch(prepaid, model, batch)
            pricing.policy(model, PolicyVersion(listOf(QuoteRule("contract", "FIXED_LIST", model))))
            val revoked = entry(prepaid)
            assertTrue(revoked["batchPrice"].isNull)
            assertTrue(revoked["price"].isNull)
        }
    }

    @Test
    fun `a retained member identity cannot browse private models after disable or deletion`() {
        PostgresFixture.dml().use { pg ->
            val c = Catalog(pg)
            c.config.publication(admin, "team-private", published.copy(guestVisible = false))
            c.config.publication(admin, "guest-model", published)
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,granted_models) VALUES (?,'Team',ARRAY['team-private'])", team)
            val key = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            val directory = ModelDirectoryFacade(ModelDirectoryQuery(pg.db, pg.tx), PricingQuery(pg.db))
            fun listed() = directory.list(user, team, ModelFilter(q = "team-private"))["total"]
            fun detail() = directory.detail(user, team, "team-private")
            assertEquals(1L, listed())
            assertEquals("team-private", detail()["publicModel"])
            for ((state, deleted) in listOf("disabled" to false, "active" to true)) {
                pg.db.update("UPDATE account_user SET status=?,deleted=? WHERE id=?", state, deleted, user)
                status(HttpStatus.FORBIDDEN) { listed() }
                status(HttpStatus.FORBIDDEN) { detail() }
            }
            assertEquals("guest-model", directory.detail(null, null, "guest-model")["publicModel"])
            status(HttpStatus.NOT_FOUND) { directory.detail(null, null, "team-private") }
        }
    }

    private inner class Audience(val pg: PostgresFixture) {
        val catalog = Catalog(pg)
        val user = UUID.randomUUID()
        private val session = "lgs_" + UUID.randomUUID()
        val member = request(session)
        private val account = pg.portalAccount(catalog.credentials)
        val publicOnly = mapOf("scope-public" to true)
        val allPublished = publicOnly + mapOf("scope-mine" to false, "scope-other" to false)

        init {
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'reader','unused')", user)
            pg.db.update("INSERT INTO account_session VALUES (?,?,now()+interval '1 hour')", credentialDigest(session), user)
            val privateModel = published.copy(guestVisible = false, guestPriceMode = "NONE")
            catalog.config.publication(admin, "scope-public", published)
            catalog.config.publication(admin, "scope-mine", privateModel)
            catalog.config.publication(admin, "scope-other", privateModel)
            catalog.config.publication(admin, "scope-retired", privateModel.copy(active = false))
        }

        fun grantCatalog() {
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                SELECT id,login,'unused',ARRAY['catalog'],false FROM account_user WHERE id=?""", user)
        }

        fun checkOperator(expected: Boolean) {
            assertEquals(expected, account.me(member)["catalogOperator"])
            checkScope(if (expected) allPublished else publicOnly)
        }

        private fun aliases(expected: Map<String, Boolean>, id: String) =
            (expected - id).toSortedMap().map { (name, visible) -> mapOf("publicModel" to name, "guestVisible" to visible) }

        fun checkScope(expected: Map<String, Boolean>, team: UUID? = null, viewer: MockHttpServletRequest = member) {
            val page = catalog.directory.list(viewer, team, ModelFilter(q = vision.modelCode)).body!!
            val items = (page["items"] as List<*>).map { it as Map<*, *> }
            assertEquals(1L, page["total"])
            val card = items.single()
            val primary = if ("scope-public" in expected) "scope-public" else expected.keys.single()
            assertEquals(primary, card["publicModel"])
            assertEquals(expected.getValue(primary), card["guestVisible"])
            assertEquals(aliases(expected, primary), card["aliases"])
            val facets = page["facets"] as Map<*, *>
            val vendor = (facets["vendors"] as List<*>).single() as Map<*, *>
            assertEquals("vendor", vendor["id"])
            assertEquals(1L, vendor["count"])
            assertEquals(mapOf("chat" to 1L), facets["categories"])
            for ((id, visible) in expected) {
                val detail = catalog.directory.detail(viewer, team, id).body!!
                assertEquals(visible, detail["guestVisible"])
                assertEquals(id, detail["publicModel"])
                assertEquals(aliases(expected, id), detail["aliases"])
                if (id == primary) assertEquals(card, detail)
                if (!visible && team == null) {
                    assertNull(detail["price"])
                    assertNull(detail["batchPrice"])
                }
            }
            for (id in (allPublished.keys + "scope-retired") - expected.keys) {
                status(HttpStatus.NOT_FOUND) { catalog.directory.detail(viewer, team, id) }
            }
        }
    }

    @Test
    fun `choose the visible canonical publication before search pagination and all facets without merging protocols`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            a.grantCatalog()
            val c = a.catalog
            c.config.publication(admin, "vision", published.copy(guestVisible = false,
                endpoints = listOf(PublishedEndpoint("ep-a"))))
            c.config.publication(admin, "channel/alt", published.copy(endpoints = listOf(PublishedEndpoint("ep-b"))))
            val search = ModelFilter(q = "SCOPE-MINE", size = 1)
            val page = c.directory.list(a.member, null, search).body!!
            assertEquals(1L, page["total"])
            val main = (page["items"] as List<*>).single() as Map<*, *>
            assertEquals("vision", main["publicModel"])
            assertEquals(false, main["guestVisible"])
            assertEquals(listOf("openai-chat"), main["protocols"])
            assertEquals(c.directory.detail(a.member, null, "vision").body, main)
            assertEquals(listOf(
                mapOf("publicModel" to "channel/alt", "guestVisible" to true),
                mapOf("publicModel" to "scope-mine", "guestVisible" to false),
                mapOf("publicModel" to "scope-other", "guestVisible" to false),
                mapOf("publicModel" to "scope-public", "guestVisible" to true),
            ), main["aliases"])
            val facets = page["facets"] as Map<*, *>
            // The operator also sees the 52 seeded models. Only this fixture matches the search.
            assertEquals(53L, facets["totalVisible"])
            assertEquals(mapOf("chat" to 1L), facets["categories"])
            assertEquals(mapOf("image" to 1L, "text" to 1L), facets["modalities"])
            assertEquals(mapOf("tools" to 1L), facets["capabilities"])
            assertEquals(mapOf("openai-chat" to 1L), facets["protocols"])
            assertEquals(1L, ((facets["vendors"] as List<*>).single() as Map<*, *>)["count"])
            val tail = c.directory.list(a.member, null, search.copy(page = 1)).body!!
            assertEquals(emptyList<Any>(), tail["items"])
            assertEquals(facets, tail["facets"])
            val alias = c.directory.detail(a.member, null, "/channel/alt")
            assertEquals(HttpStatus.OK, alias.statusCode)
            assertEquals(listOf("openai-responses"), alias.body!!["protocols"])
            assertEquals(0L, c.directory.list(guest, null, search).body!!["total"])
            status(HttpStatus.NOT_FOUND) { c.directory.detail(guest, null, "scope-mine") }
            val visitor = c.directory.list(guest, null, ModelFilter(q = "scope-public", sort = "price_asc")).body!!
            val fallback = (visitor["items"] as List<*>).single() as Map<*, *>
            assertEquals("channel/alt", fallback["publicModel"])
            assertEquals(listOf(mapOf("publicModel" to "scope-public", "guestVisible" to true)), fallback["aliases"])
            assertFalse(visitor.toString().contains("scope-mine"))
        }
    }

    @Test
    fun `team selectors keep authorized names and their own protocols without changing the public directory`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            val config = a.catalog.config
            val directory = a.catalog.directory
            config.publication(admin, "vision", published.copy(endpoints = listOf(PublishedEndpoint("ep-a"))))
            config.publication(admin, "only/responses", published.copy(guestVisible = false,
                endpoints = listOf(PublishedEndpoint("ep-b"))))
            val id = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_team(id,name,granted_models)
                VALUES (?,'Both',ARRAY['vision','only/responses'])""", id)
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", a.user, id)
            val selector = ModelFilter(byPublication = true, category = "chat")
            val page = directory.list(a.member, id, selector).body!!
            assertEquals(2L, page["total"])
            assertEquals(2L, (page["facets"] as Map<*, *>)["totalVisible"])
            val choices = (page["items"] as List<*>).map { it as Map<*, *> }
            assertEquals(mapOf("vision" to listOf("openai-chat"), "only/responses" to listOf("openai-responses")),
                choices.associate { it["publicModel"] to it["protocols"] })
            val onlyAlias = selector.copy(protocols = listOf("openai-responses"))
            val filtered = directory.list(a.member, id, onlyAlias).body!!
            assertEquals(directory.detail(a.member, id, "only/responses").body, (filtered["items"] as List<*>).single())
            assertEquals(1L, directory.list(a.member, id, ModelFilter()).body!!["total"])
            assertEquals(1L, directory.list(guest, null, selector).body!!["total"])
            assertFalse(directory.list(guest, null, selector).body.toString().contains("only/responses"))
            status(HttpStatus.FORBIDDEN) { directory.list(a.member, UUID.randomUUID(), selector) }
        }
    }

    @Test
    fun `guests and an ordinary portal login named admin see only public models without a team`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            // The seeded operator keeps its original user ID. Only the portal login changes hands.
            pg.db.update("UPDATE account_user SET login='seeded-operator' WHERE login='admin'")
            assertEquals(1, pg.db.update("UPDATE account_user SET login='admin' WHERE id=?", a.user))
            a.checkScope(a.publicOnly, viewer = guest)
            a.checkOperator(false)
        }
    }

    @Test
    fun `catalog operators without teams see available private models but no private prices or retired models`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            a.grantCatalog()
            a.catalog.prices.card("internal", CardVersion("CNY", Rates(output = BigDecimal.TEN)))
            a.catalog.prices.endpoint("ep-a", "SALE", EndpointVersion(cardId = "internal"))
            val policy = PolicyVersion(emptyList(), guestMode = "ENDPOINT_LIST")
            a.catalog.prices.policy("scope-public", policy)
            a.catalog.prices.policy("scope-mine", policy)
            a.checkOperator(true)
            assertNotNull(a.catalog.directory.detail(a.member, null, "scope-public").body!!["price"])
            a.catalog.config.endpoint(admin, "ep-a", route.copy(enabled = false))
            a.catalog.config.endpoint(admin, "ep-b", route.copy(protocols = setOf("openai-responses"), enabled = false))
            assertEquals(0L, a.catalog.directory.list(a.member, null, ModelFilter(q = vision.modelCode)).body!!["total"])
            status(HttpStatus.NOT_FOUND) { a.catalog.directory.detail(a.member, null, "scope-mine") }
        }
    }

    @Test
    fun `the same portal session immediately loses private visibility on revocation disable or deletion`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            a.grantCatalog()
            a.checkOperator(true)
            pg.db.update("UPDATE operator_account SET permissions=ARRAY['finance'] WHERE user_id=?", a.user)
            a.checkOperator(false)
            pg.db.update("UPDATE operator_account SET permissions=ARRAY['catalog'] WHERE user_id=?", a.user)
            a.checkOperator(true)
            pg.db.update("UPDATE operator_account SET enabled=false WHERE user_id=?", a.user)
            a.checkOperator(false)
            pg.db.update("UPDATE operator_account SET enabled=true,deleted=true WHERE user_id=?", a.user)
            a.checkOperator(false)
            // A portal identity resolved just before a user is disabled cannot extend a directory read.
            pg.db.update("UPDATE operator_account SET deleted=false WHERE user_id=?", a.user)
            val directory = ModelDirectoryFacade(ModelDirectoryQuery(pg.db, pg.tx), PricingQuery(pg.db))
            for ((state, deleted) in listOf("disabled" to false, "active" to true)) {
                pg.db.update("UPDATE account_user SET status=?,deleted=? WHERE id=?", state, deleted, a.user)
                status(HttpStatus.UNAUTHORIZED) { a.catalog.directory.list(a.member, null, ModelFilter()) }
                status(HttpStatus.NOT_FOUND) { directory.detail(a.user, null, "scope-mine") }
            }
        }
    }

    @Test
    fun `the team lens enforces membership and grants even for a catalog operator`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Audience(pg)
            val mine = UUID.randomUUID()
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,granted_models) VALUES (?,'Mine',ARRAY['scope-mine'])", mine)
            pg.db.update("INSERT INTO account_team(id,name,granted_models) VALUES (?,'Other',ARRAY['scope-other'])", other)
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", a.user, mine)
            for (operator in listOf(false, true)) {
                if (operator) a.grantCatalog()
                a.checkOperator(operator)
                a.checkScope(mapOf("scope-mine" to false), team = mine)
                assertEquals(0L, a.catalog.directory.list(a.member, mine, ModelFilter(q = "scope-other")).body!!["total"])
                assertEquals(0L, a.catalog.directory.list(a.member, mine, ModelFilter(q = "scope-public")).body!!["total"])
                val own = a.catalog.directory.list(a.member, mine, ModelFilter(q = "scope-mine")).body!!
                assertEquals(a.catalog.directory.detail(a.member, mine, "scope-mine").body, (own["items"] as List<*>).single())
                status(HttpStatus.FORBIDDEN) { a.catalog.directory.list(a.member, other, ModelFilter()) }
                status(HttpStatus.FORBIDDEN) { a.catalog.directory.detail(a.member, other, "scope-other") }
            }
        }
    }

    @Test
    fun `all teams includes future customers but preserves explicit grants and audience fences`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            val fixture = AccountFixture(pg.db, pg.tx)
            val directory = fixture.administration
            val access = GatewayAccessController(c.credentials, fixture.gatewayAccess)
            fun models(id: UUID) = access.access(gateway).body!!.teamModels()[id].orEmpty()
            fun detail() = c.config.detail(admin, "publications", "studio")
            fun change(open: Boolean, version: Long) = c.config.publication(admin, "studio",
                CatalogPublication(openToAllTeams = open), expectedRevision = version)
            val payer = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val a = directory.createTeam(NewTeam("Operator diagnostics customer"), false).id
            val b = directory.createTeam(NewTeam("Second"), false).id
            c.config.publication(admin, "studio", published.copy(guestVisible = false))
            assertEquals(false, detail()["openToAllTeams"])
            assertEquals(0L, detail()["authorizedTeamCount"])
            assertTrue("studio" in models(payer))
            assertTrue("studio" !in models(a))
            directory.models(a, Models(setOf("studio", "static")))
            val observed = detail()["catalogRevision"] as Long
            val catalogOnly = request(adminToken).apply {
                setAttribute(OperatorIdentity::class.java.name, OperatorIdentity(UUID.randomUUID(), "catalog", setOf("catalog")))
            }
            status(HttpStatus.FORBIDDEN) {
                c.config.publication(catalogOnly, "studio", CatalogPublication(openToAllTeams = true))
            }
            change(true, observed)
            status(HttpStatus.CONFLICT) { change(false, observed) }
            val later = directory.createTeam(NewTeam("New"), false).id
            assertEquals(3L, detail()["authorizedTeamCount"])
            assertEquals(listOf("static", "studio"), directory.team(a)["effectiveModels"])
            assertTrue("studio" in models(later))
            assertEquals(emptyList<String>(), directory.team(b)["models"])
            status(HttpStatus.NOT_FOUND) { c.directory.detail(guest, null, "studio") }
            c.prices.group("S", GroupVersion())
            c.prices.team(b, TeamVersion(groupId = "S"))
            c.prices.team(later, TeamVersion(tags = setOf("VIP")))
            c.config.publication(admin, "studio", CatalogPublication(groupIds = setOf("S"), contractTags = setOf("VIP")))
            assertEquals(true, detail()["openToAllTeams"])
            assertEquals(2L, detail()["authorizedTeamCount"])
            assertTrue("studio" in models(payer))
            assertEquals(setOf("static"), models(a))
            assertTrue("studio" in models(b) && "studio" in models(later))
            status(HttpStatus.FORBIDDEN) {
                c.config.publication(catalogOnly, "studio", CatalogPublication(groupIds = emptySet()))
            }
            c.config.publication(admin, "studio", CatalogPublication(groupIds = emptySet(), contractTags = emptySet()))
            change(false, detail()["catalogRevision"] as Long)
            assertEquals(1L, detail()["authorizedTeamCount"])
            assertEquals(setOf("studio", "static"), models(a))
            assertTrue("studio" !in models(b) && "studio" !in models(later))
            c.config.publication(admin, "studio", CatalogPublication(active = false))
            assertEquals(0L, detail()["authorizedTeamCount"])
            assertTrue("studio" !in models(payer))
        }
    }

    @Test
    fun `diagnostic exclusions compare the original set and never grant a portal seat`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val c = Catalog(pg)
            val directory = AccountFixture(pg.db, pg.tx).administration
            val payer = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val customer = directory.createTeam(NewTeam("Operator diagnostics customer"), false).id
            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'member','unused')", user)
            status(HttpStatus.NOT_FOUND) { directory.addMember(payer, user) }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_member WHERE team_id=? AND user_id=?",
                Int::class.java, payer, user))
            val customers = directory.teamsPage(1, 1, "Operator diagnostics", excludeDiagnostic = true)
            assertEquals(1L, customers["total"])
            assertEquals(customer, ((customers["items"] as List<*>).single() as Map<*, *>)["id"])
            assertEquals(1L, directory.teamsPage(1, 1, diagnosticOnly = true)["total"])
            c.config.publication(admin, "studio", published)
            fun allowed() = "studio" in (directory.team(payer)["effectiveModels"] as List<*>)
            val disabled = Models(deniedModels = setOf("studio"), expectedDeniedModels = emptySet())
            assertTrue(allowed())
            directory.models(payer, disabled)
            assertFalse(allowed())
            status(HttpStatus.CONFLICT) { directory.models(payer, disabled) }
            status(HttpStatus.CONFLICT) { directory.models(customer, disabled) }
            status(HttpStatus.BAD_REQUEST) { directory.models(payer, Models(deniedModels = emptySet())) }
            status(HttpStatus.BAD_REQUEST) { directory.models(payer, disabled.copy(models = emptySet())) }
            status(HttpStatus.NOT_FOUND) { directory.models(payer, Models(setOf("studio"))) }
            assertEquals(listOf("studio"), directory.team(payer)["deniedModels"])
            directory.models(payer, Models(deniedModels = emptySet(), expectedDeniedModels = setOf("studio")))
            assertTrue(allowed())
            pg.db.update("UPDATE catalog_endpoint SET enabled=false WHERE id IN ('ep-a','ep-b')")
            assertFalse(allowed())
        }
    }

    @Test
    fun `membership group and tag grants fence all reads and affinity follows the active protocol and endpoint`() {
        PostgresFixture.dml().use { pg ->
            val c = Catalog(pg)
            val teams = List(3) { UUID.randomUUID() }
            val (personal, enterprise, outsider) = teams
            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'member','unused')", user)
            teams.forEach { pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", it, it.toString()) }
            for (team in listOf(personal, enterprise)) {
                pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, team)
                pg.db.update("UPDATE account_team SET granted_models=ARRAY['contract-only','legacy'] WHERE id=?", team)
            }
            val session = "lgs_" + UUID.randomUUID()
            pg.db.update("INSERT INTO account_session VALUES (?,?,now()+ interval '1 hour')", credentialDigest(session), user)
            val member = request(session)
            val api = "openai-chat"
            val key = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,retry_enabled,affinity_enabled)
                VALUES (?,?,'affinity',?,?,true,true)""", key, credentialDigest(key.toString()), user, enterprise)
            c.prices.group("S", GroupVersion())
            c.prices.team(enterprise, TeamVersion(groupId = "S"))
            c.prices.team(personal, TeamVersion(tags = setOf("vip"), effectiveAt = Instant.now().plusSeconds(3600)))
            val restricted = published.copy(guestVisible = false, groupIds = setOf("S"), contractTags = setOf("vip"))
            c.config.publication(admin, "contract-only", restricted)
            c.config.publication(admin, "public-no-grant", published)
            val access = GatewayAccessController(c.credentials, AccountFixture(pg.db, pg.tx).gatewayAccess)
            fun snapshot() = access.access(gateway).body!!
            fun detail(team: UUID?) = c.directory.detail(if (team == null) guest else member, team, "contract-only").body!!
            fun remember(endpoint: String) = access.remember(gateway, key, "contract-only", api, 1, AccessSnapshot.Preference(endpoint))
            fun preferred() = access.read(gateway, key, "contract-only", api, 1).body!!.endpointId()

            status(HttpStatus.UNAUTHORIZED) { c.directory.detail(guest, enterprise, "contract-only") }
            status(HttpStatus.FORBIDDEN) { detail(outsider) }
            status(HttpStatus.NOT_FOUND) { detail(null) }
            status(HttpStatus.NOT_FOUND) { detail(personal) }
            status(HttpStatus.NOT_FOUND) { c.directory.detail(member, enterprise, "public-no-grant") }
            assertEquals(0L, c.directory.list(guest, null, ModelFilter(q = "contract-only")).body!!["total"])
            assertEquals(0L, c.directory.list(member, personal, ModelFilter(q = "contract-only")).body!!["total"])
            assertEquals("contract-only", detail(enterprise)["publicModel"])
            assertEquals(setOf("legacy"), snapshot().teamModels()[personal])
            assertEquals(setOf("legacy", "contract-only"), snapshot().teamModels()[enterprise])
            assertEquals(mapOf(api to setOf("ep-a"), "openai-responses" to setOf("ep-b")),
                snapshot().publicationEndpoints()["contract-only"])
            assertFalse(snapshot().publicationEndpoints().containsKey("legacy"))
            val me: JsonNode = pg.mapper.valueToTree(pg.portalAccount(c.credentials).me(member))
            val personalModels = me["teams"].single { it["id"].asString() == personal.toString() }["models"]
            assertEquals(listOf("legacy"), personalModels.values().map { it.asString() })
            remember("ep-a")
            assertEquals("ep-a", preferred())
            remember("ep-b")
            assertEquals("ep-a", preferred())
            c.config.endpoint(admin, "ep-a", route.copy(enabled = false))
            assertNull(preferred())
            assertFalse(snapshot().publicationEndpoints().getValue("contract-only").containsKey(api))
            c.prices.team(enterprise, TeamVersion(tags = setOf("vip")))
            assertEquals("contract-only", detail(enterprise)["publicModel"])
            c.config.publication(admin, "contract-only", restricted.copy(active = false))
            status(HttpStatus.NOT_FOUND) { detail(enterprise) }
            assertEquals(setOf("legacy"), snapshot().teamModels()[enterprise])
            assertTrue(snapshot().publicationEndpoints().getValue("contract-only").isEmpty())
        }
    }
}
