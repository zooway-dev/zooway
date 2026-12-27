package org.zooway.control.pricing

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.id.UuidV7
import org.zooway.control.PostgresFixture
import org.zooway.control.pricing.admin.PricePublicationGuard
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal class PricingTest {
    private val mapper = JsonMapper.builder().build()
    private fun bd(value: String) = BigDecimal(value)
    private fun rates(hit: String, miss: String, output: String) = Rates(bd(hit), bd(miss), bd(output))
    private fun tokens(write: Long? = null) = mapper.createObjectNode().apply {
        put("status", "consistent"); put("inputTokens", 300_000); put("cacheHitTokens", 100_000)
        put("cacheMissTokens", 200_000); put("outputTokens", 50_000); put("totalTokens", 350_000)
        if (write != null) put("cacheWriteTokens", write)
    }
    private fun amount(value: String, actual: BigDecimal?) = assertEquals(0, bd(value).compareTo(requireNotNull(actual)))

    @Test fun `Ark charges the actual service tier once even when the requested tier differs`() {
        val base = rates("1", "4", "8")
        val card = Tariff("CNY", base.copy(native = mapOf("flex.cacheHit" to bd(".5"),
            "flex.cacheMiss" to bd("2"), "flex.output" to bd("4"))), bd("1.5"), emptyMap())
        val usage = tokens().put("providerId", "volcengine-ark-beijing").put("requestedServiceTier", "fast")
        fun charge() = priceUsage(card, bd(".4"), usage, emptyMap())
        assertEquals("missing_usage", charge().status)
        usage.put("serviceTier", "default")
        amount(".78", charge().amount)
        usage.put("serviceTier", "flex")
        amount(".39", charge().amount)
        usage.put("serviceTier", "fast")
        assertEquals("missing_price", charge().status)
    }

    @Test fun `channel offers keep per-currency discounted ranges and distinguish a missing card from true zero`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            catalog(pg, "chat", "openai-chat", "A", "B", "C", "D")
            val team = UuidV7.create()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'quoted')", team)
            pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote)
                VALUES ('public','A','model',true)""")
            val admin = pricingAdmin(pg.db, pg.tx)
            val prices = PricingQuery(pg.db)
            val costs = EndpointCostsQuery(pg.db)
            admin.group("half", GroupVersion(bd(".5")))
            admin.team(team, TeamVersion("half"))
            admin.card("free", CardVersion("CNY", rates("0","0","0")))
            admin.card("retail", CardVersion("CNY", rates("2","4","8")))
            admin.card("other", CardVersion("USD", rates("2","4","16")))
            admin.endpoint("A", "SALE", EndpointVersion("COST_PLUS", currency="CNY", multiplier=bd("1.2")))
            admin.endpoint("B", "SALE", EndpointVersion(cardId="retail"))
            admin.endpoint("C", "SALE", EndpointVersion(cardId="other"))
            val at = admin.policy("public", PolicyVersion(listOf(QuoteRule("channel", "ENDPOINT_LIST")),
                guestMode="ENDPOINT_LIST")).effectiveAt
            val next = at.plusSeconds(60)
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId="free",effectiveAt=next))
            val unpriced = costs.costs("A", at).single()
            assertEquals("DEFAULT_ZERO", unpriced["priceSource"])
            assertEquals("COST_PLUS", unpriced["saleMode"])
            assertNull(unpriced["cardId"])
            assertEquals(listOf("public"), unpriced["publicModels"])
            val free = costs.costs(null, next).single { it["endpointId"] == "A" }
            assertEquals("CARD", free["priceSource"])
            assertEquals("free", free["cardId"])
            assertEquals("CNY", free["currency"])
            assertTrue(costs.costs("missing", next).isEmpty())
            amount("0", prices.purchase("A", next, tokens()).amount)
            assertEquals("DEFAULT_ZERO", prices.purchase("A", at, tokens()).detail["priceSource"])
            assertEquals("missing_price", prices.receivable(team, "public", at, "A", at, tokens()).status)
            assertEquals(emptyList<Any>(), prices.teamQuote(team, "public", listOf("A"), at)!!["prices"])
            assertEquals(emptyList<Any>(), prices.guestQuote("public", listOf("A"), "MAX", at)!!["prices"])
            val explicitZero = prices.receivable(team, "public", next, "A", next, tokens())
            assertEquals("priced", explicitZero.status)
            amount("0", explicitZero.amount)

            val ids = listOf("C", "A", "B", "B", "D")
            val quote = pg.mapper.valueToTree<JsonNode>(prices.teamQuote(team, "public", ids, next))
            val cny = quote.at("/prices/0")
            val usd = quote.at("/prices/1")
            assertEquals(2, quote["prices"].size())
            assertEquals("CNY", cny["currency"].asString())
            amount("0", cny.at("/payableRates/min/output").decimalValue())
            amount("4", cny.at("/payableRates/max/output").decimalValue())
            amount("8", cny.at("/listRates/max/output").decimalValue())
            assertEquals("USD", usd["currency"].asString())
            assertEquals(usd.at("/payableRates/min"), usd.at("/payableRates/max"))
            amount("8", usd.at("/payableRates/min/output").decimalValue())
            val guest = pg.mapper.valueToTree<JsonNode>(prices.guestQuote("public", ids, "MAX", next))
            amount("8", guest.at("/prices/0/rates/output").decimalValue())
            assertEquals(emptyList<Any>(), prices.teamQuote(team, "public", listOf("D"), next)!!["prices"])
            assertNull(prices.teamQuote(team, "unknown", ids, next))
        }
    }

    private fun catalog(pg: PostgresFixture, category: String, api: String, vararg endpoints: String) {
        pg.db.update("INSERT INTO catalog_vendor(id,name) VALUES ('vendor','vendor')")
        pg.db.update("""INSERT INTO catalog_model(id,vendor_id,model_code,display_name,category,input_modalities,output_modalities,capabilities)
            VALUES ('model','vendor','model','Model',?,'{}','{}','{}')""", category)
        pg.db.update("INSERT INTO catalog_provider(id,name) VALUES ('provider','provider')")
        for (id in endpoints) pg.db.update("""INSERT INTO catalog_endpoint(id,provider_id,model_id,protocols,enabled,validation_status,approved_protocols)
            VALUES (?,'provider','model',ARRAY[?]::text[],true,'passed',ARRAY[?]::text[])""", id, api, api)
        pg.db.update("INSERT INTO catalog_publication VALUES ('public','model',true,true,'AVG','{}','{}')")
    }

    private fun racePublication(publish: () -> VersionStamp) {
        val start = CyclicBarrier(2)
        val attempt = java.util.concurrent.Callable {
            start.await(10, TimeUnit.SECONDS)
            try {
                publish()
                201
            } catch (e: ResponseStatusException) {
                e.statusCode.value()
            }
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val results = listOf(pool.submit(attempt), pool.submit(attempt))
            assertEquals(listOf(201, 409), results.map { it.get(20, TimeUnit.SECONDS) }.sorted())
        }
    }

    @Test fun `first pricing cannot replace another publication or bind a stale quote`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            catalog(pg, "chat", "openai-chat", "A", "B")
            val admin = pricingAdmin(pg.db, pg.tx)
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1", Long::class.java)!!
            val first = PricePublicationGuard(createOnly = true)
            val card = CardVersion("CNY", rates("0", "0", "0"))
            racePublication { admin.card("free", card, guard = first) }
            assertEquals(1, admin.history("cards", "free").size)
            val original = admin.card("offer", card)
            val price = admin.card("offer", card.copy(rates = rates("1", "2", "4")))
            val binding = first.copy(expectedCardVersionId = price.versionId, expectedCatalogRevision = revision)
            val purchase = EndpointVersion(cardId = "offer")
            val sale = PolicyVersion(listOf(QuoteRule("default", "FIXED_LIST", "offer")))
            fun status(code: Int, act: () -> Unit) =
                assertEquals(code, assertThrows(ResponseStatusException::class.java, act).statusCode.value())
            status(400) { admin.policy("public", sale, first) }
            status(409) { admin.policy("public", sale, binding.copy(expectedCatalogRevision = revision + 1)) }
            status(409) { admin.endpoint("A", "PURCHASE", purchase, guard = binding.copy(expectedCardVersionId = original.versionId)) }
            val future = Instant.now().plusSeconds(600)
            admin.card("offer", card.copy(effectiveAt = future))
            assertEquals(listOf(false, true, true), admin.history("cards", "offer").map { it["started"] })
            admin.endpoint("B", "PURCHASE", purchase.copy(effectiveAt = future))
            status(409) { admin.endpoint("B", "PURCHASE", purchase, guard = binding) }
            racePublication { admin.endpoint("A", "PURCHASE", purchase, guard = binding) }
            racePublication { admin.policy("public", sale, binding) }
            assertEquals(1, admin.history("endpoints", "A").size)
            assertEquals(1, admin.history("models", "public").size)
            // The normal editor can still intentionally publish a replacement.
            admin.policy("public", sale)
            assertEquals(2, admin.history("models", "public").size)
        }
    }

    private fun diagnosticCatalog(pg: PostgresFixture): UUID {
        catalog(pg, "chat", "openai-chat", "A")
        pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote,route_order)
            VALUES ('public','A','model',true,0)""")
        return pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state WHERE singleton", UUID::class.java)!!
    }

    @Test fun `a diagnostic fallback never enters guest or customer pricing and yields to applicable commercial terms`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val payer = diagnosticCatalog(pg)
            val customer = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'customer')", customer)
            val admin = pricingAdmin(pg.db, pg.tx)
            val prices = PricingQuery(pg.db)
            admin.group("staff", GroupVersion(bd("0.50")))
            val terms = admin.team(payer, TeamVersion("staff", setOf("ops")))
            admin.team(customer, TeamVersion("staff", setOf("ops")))
            val price = admin.card("diagnosis", CardVersion("CNY", rates("1", "4", "8.0000000001")))
            admin.card("normal", CardVersion("CNY", rates("2", "4", "8")))
            val regular = QuoteRule("contract", "CONTRACT_NET", "normal")
            val before = admin.policy("public", PolicyVersion(listOf(regular.copy(tag = "client")), "FIXED_LIST", "normal")).effectiveAt
            val future = before.plusSeconds(120)
            admin.policy("public", PolicyVersion(listOf(regular), effectiveAt = future))
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1", Long::class.java)!!
            val guard = PricePublicationGuard(true, price.versionId, revision)
            val binding = DiagnosticVersion(payer, "diagnosis", terms.versionId)
            racePublication { admin.diagnostic("public", binding, guard) }
            val now = Instant.now()
            val diagnostic = admin.history("diagnostics", "public").single()
            assertEquals(2, admin.history("models", "public").size)
            assertEquals(prices.guestQuote("public", listOf("A"), "AVG", before),
                prices.guestQuote("public", listOf("A"), "AVG", now))
            assertNull(prices.previewRates(TeamTerms(), "public", setOf("A"), now).rule)
            assertEquals("diagnosis", prices.previewRates(prices.membership(payer, now), "public", setOf("A"), now).rule?.cardId)
            val later = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'later')", later)
            admin.team(later, TeamVersion("staff", setOf("ops")))
            val receipts = prices.forReceipts()
            fun charge(team: UUID, at: Instant) = receipts.receivable(team, "public", at, "A", at, tokens())
            val actual = charge(payer, now)
            amount("0.6500000000025", actual.amount)
            assertEquals(diagnostic.getValue("version_id").toString(), actual.detail["diagnosticPriceVersion"].toString())
            assertEquals("missing_price", charge(payer, before).status)
            for (id in listOf(customer, later)) {
                assertNull(prices.teamQuote(id, "public", listOf("A"), Instant.now()))
                assertEquals("missing_price", charge(id, Instant.now()).status)
                amount("1.4", charge(id, future).amount)
            }
            amount("1.4", charge(payer, future).amount)
            assertEquals(actual, charge(payer, now))
        }
    }

    @Test fun `diagnostic binding rejects unauthorized customers stale terms and matching incomplete ordinary prices`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val payer = diagnosticCatalog(pg)
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'customer')", other)
            val admin = pricingAdmin(pg.db, pg.tx)
            val price = admin.card("diagnosis", CardVersion("CNY", rates("0", "0", "0")))
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1", Long::class.java)!!
            val guard = PricePublicationGuard(true, price.versionId, revision)
            val binding = DiagnosticVersion(payer, "diagnosis")
            fun reject(v: DiagnosticVersion, g: PricePublicationGuard = guard) {
                val ex = assertThrows(ResponseStatusException::class.java) { admin.diagnostic("public", v, g) }
                assertEquals(409, ex.statusCode.value())
            }
            reject(binding.copy(teamId = other))
            reject(binding, guard.copy(expectedCardVersionId = UUID.randomUUID()))
            reject(binding, guard.copy(expectedCatalogRevision = revision + 1))
            pg.db.update("UPDATE operator_system_state SET diagnostic_auto_grant=false,last_update_time=clock_timestamp()")
            reject(binding)
            pg.db.update("UPDATE account_team SET granted_models=ARRAY['public'],last_update_time=clock_timestamp() WHERE id=?", payer)
            val terms = admin.team(payer, TeamVersion(tags = setOf("ops")))
            reject(binding)
            admin.policy("public", PolicyVersion(listOf(QuoteRule("partial", "ENDPOINT_LIST", tag = "ops"))))
            reject(binding.copy(expectedTermsVersionId = terms.versionId))
            assertTrue(admin.history("diagnostics", "public").isEmpty())
            assertEquals(1, admin.history("models", "public").size)
        }
    }

    @Test fun `publishing price references checks the named card and group in Control before saving a version`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            catalog(pg, "chat", "openai-chat", "A")
            val admin = pricingAdmin(pg.db,pg.tx)
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')",team)
            admin.group("retired", GroupVersion())
            pg.db.update("UPDATE pricing_group SET deleted=true WHERE id='retired'")
            val endpointRule = QuoteRule("retail","ENDPOINT_LIST")
            fun rejected(field: String, action: () -> Unit) {
                val ex = assertThrows(ResponseStatusException::class.java, action)
                assertEquals(409, ex.statusCode.value())
                assertEquals("UNKNOWN_PRICING_REFERENCE", ex.body.properties?.get("code"))
                assertEquals(field, ex.body.properties?.get("field"))
            }
            rejected("groupId") { admin.team(team, TeamVersion(groupId="retired")) }
            rejected("cardId") { admin.endpoint("A","PURCHASE", EndpointVersion(cardId="unknown")) }
            rejected("guestCardId") { admin.policy("public", PolicyVersion(emptyList(),"FIXED_LIST","unknown")) }
            rejected("rules[1].groupId") { admin.policy("public", PolicyVersion(listOf(endpointRule,endpointRule.copy(id="vip",groupId="absent")))) }
            rejected("rules[0].cardId") { admin.policy("public", PolicyVersion(listOf(QuoteRule("vip","CONTRACT_NET","unknown")))) }
            assertTrue(admin.history("models","public").isEmpty())
            admin.team(team, TeamVersion(tags=setOf("contract")))
            admin.policy("public", PolicyVersion(listOf(endpointRule)))
            assertEquals("", pg.db.queryForObject("SELECT group_id FROM pricing_team_terms WHERE team_id=?", String::class.java,team))
            assertEquals("", pg.db.queryForObject("SELECT rules->0->>'card_id' FROM pricing_policy_version WHERE public_model='public'", String::class.java))
        }
    }

    @Test fun `PostgreSQL price defaults are unset and reject other negative or nonfinite values`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val id = UUID.randomUUID()
            pg.db.update("INSERT INTO pricing_card(id) VALUES ('draft')")
            val stored = pg.db.queryForMap("""INSERT INTO pricing_card_version(version_id,card_id,effective_at,currency,multiplier)
                VALUES (?,'draft',now(),'CNY',1) RETURNING cache_hit,cache_miss,cache_write,cache_write_1h,output""", id)
            for (value in stored.values) amount("-1", value as BigDecimal)
            for (invalid in listOf("-2","-0.25","NaN","Infinity")) {
                assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) {
                    pg.db.update("UPDATE pricing_card_version SET output=?::numeric WHERE version_id=?", invalid,id)
                }
            }
            val admin = pricingAdmin(pg.db,pg.tx)
            for (rates in listOf(Rates(output=bd("-0.25")), Rates(native=mapOf("audioInput" to bd("-2"))))) {
                assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                    admin.card("draft",CardVersion("CNY",rates))
                }.statusCode.value())
            }
        }
    }

    @Test fun `an endpoint without a purchase card uses zero cost and still bills its team contract`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            catalog(pg, "chat", "openai-chat", "A")
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'customer')", team)
            val admin = pricingAdmin(pg.db, pg.tx)
            val prices = PricingQuery(pg.db)
            admin.card("contract", CardVersion("CNY", rates("1", "4", "8")))
            val at = admin.policy("public", PolicyVersion(listOf(QuoteRule("net", "CONTRACT_NET", "contract")))).effectiveAt
            val cost = prices.purchase("A", at, tokens())
            assertEquals("priced", cost.status)
            amount("0", cost.amount)
            assertEquals("DEFAULT_ZERO", cost.detail["priceSource"])
            amount("1.30", prices.receivable(team, "public", at, "A", at, tokens()).amount)
            assertEquals("missing_usage", prices.purchase("A", at, null).status)
            assertEquals("missing_price", prices.purchase("unknown-endpoint", at, tokens()).status)
            val next = at.plusSeconds(60)
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId = "contract", effectiveAt = next))
            admin.endpoint("A", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = bd("2"), effectiveAt = next))
            admin.policy("public", PolicyVersion(listOf(QuoteRule("channel", "ENDPOINT_LIST")), effectiveAt = next))
            assertEquals(cost, prices.purchase("A", at, tokens()))
            amount("1.30", prices.purchase("A", next, tokens()).amount)
            val quotedAt = next.plusSeconds(60)
            admin.card("partial", CardVersion("CNY", Rates(cacheMiss = bd("2")), effectiveAt = quotedAt))
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId = "partial", effectiveAt = quotedAt))
            val quote = pg.mapper.valueToTree<JsonNode>(prices.teamQuote(team, "public", listOf("A"), quotedAt))
            assertEquals(0, quote.at("/prices/0/payableRates/min/output").decimalValue().signum())
            amount("4", quote.at("/prices/0/payableRates/min/cacheMiss").decimalValue())
            amount(".8", prices.receivable(team, "public", quotedAt, "A", quotedAt, tokens()).amount)
        }
    }

    @Test fun `retiring a price card hides it from current quotes while a late attempt keeps its purchase rate`() {
        PostgresFixture.dml().use { pg ->
            catalog(pg, "chat", "openai-chat", "A")
            val admin = pricingAdmin(pg.db, pg.tx)
            val prices = PricingQuery(pg.db)
            admin.card("rate", CardVersion("CNY", rates("1", "4", "8")))
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId = "rate"))
            admin.policy("public", PolicyVersion(emptyList(), guestMode = "FIXED_LIST", guestCardId = "rate"))
            val submittedAt = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val original = prices.purchase("A", submittedAt, tokens())
            assertEquals("priced", original.status)
            pg.db.update("UPDATE pricing_card SET deleted=true,last_update_time=clock_timestamp() WHERE id='rate'")
            val after = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            assertTrue(admin.history("cards", null).isEmpty())
            assertTrue(admin.history("cards", "rate").isEmpty())
            assertEquals(emptyList<Any>(), prices.guestQuote("public", listOf("A"), "MAX", after)!!["prices"])
            val unconfigured = prices.purchase("A", after, tokens())
            amount("0", unconfigured.amount)
            assertEquals("DEFAULT_ZERO", unconfigured.detail["priceSource"])
            assertEquals("missing_usage", prices.purchase("A", after, null).status)
            assertEquals(original, prices.purchase("A", submittedAt, tokens()))
        }
    }

    @Test fun `cache creation replaces its share of misses and preserves exact decimal amounts`() {
        val card = Tariff("CNY", rates("1", "4", "8").copy(cacheWrite = bd("5.125")), bd("1.2"), emptyMap())
        val cost = priceUsage(card, bd("0.20"), tokens(50_000), emptyMap())
        assertEquals("priced", cost.status)
        // (0.1 + 0.6 + 0.25625 + 0.4) * 1.2 * 0.2
        amount("0.3255", cost.amount)
        val json: JsonNode = mapper.valueToTree(cost.detail)
        assertEquals(150_000, json.at("/lines/cacheMiss/tokens").intValue())
        assertEquals(50_000, json.at("/lines/cacheWrite/tokens").intValue())
        assertEquals("missing_usage", priceUsage(card, BigDecimal.ONE, tokens(), emptyMap()).status)
        assertEquals("missing_usage", priceUsage(card, BigDecimal.ONE, tokens(201_000), emptyMap()).status)
        assertEquals("missing_usage", priceUsage(card, BigDecimal.ONE, tokens().put("status", "incomplete"), emptyMap()).status)
        amount("1.56", priceUsage(card.copy(rates = card.rates.copy(cacheWrite = bd("4.00"))), BigDecimal.ONE, tokens(), emptyMap()).amount)
        assertEquals("missing_price", priceUsage(card.copy(rates = card.rates.copy(output = null)), BigDecimal.ONE, tokens(0), emptyMap()).status)
    }

    @Test fun `catalog aggregates each currency column with explicit zeros and missing rates`() {
        val rates = listOf(Rates(bd("0"), bd("1.0"), native = mapOf("videoSecond" to bd("0"), "textInput" to bd("2"))),
            Rates(null, bd("2.00"), bd("4"), native = mapOf("videoSecond" to bd("1.5"))))
        amount("0", aggregate(rates, "AVG").cacheHit)
        amount("1.5", aggregate(rates, "AVG").cacheMiss)
        amount("4", aggregate(rates, "MIN").output)
        amount("2", aggregate(rates, "MAX").cacheMiss)
        assertNull(aggregate(rates, "MAX").cacheWrite)
        amount("0.75", aggregate(rates, "AVG").native["videoSecond"])
        amount("2", aggregate(rates, "AVG").native["textInput"])
        assertFalse(mapper.valueToTree<JsonNode>(rates("1", "2", "3")).has("native"))
    }

    @Test fun `Kimi TTL rates split writes without adding input tokens`() {
        val rates = rates("1", "4", "8").copy(cacheWrite = bd("5"), cacheWrite1h = bd("10"))
        val tariff = Tariff("CNY", rates, BigDecimal.ONE, emptyMap())
        val observed = tokens(50_000).put("cacheWrite1hTokens", 20_000)
        val quote = priceUsage(tariff, BigDecimal.ONE, observed, emptyMap())
        // 100k hits, 150k ordinary, 30k short writes, 20k long writes, 50k output.
        amount("1.45", quote.amount)
        amount("1.30", priceUsage(tariff.copy(rates = rates.copy(cacheWrite = null, cacheWrite1h = null)),
            BigDecimal.ONE, observed, emptyMap()).amount)
        assertEquals("missing_usage", priceUsage(tariff, BigDecimal.ONE, tokens(50_000), emptyMap()).status)
        assertEquals("missing_usage", priceUsage(tariff, BigDecimal.ONE, observed.put("cacheWrite1hTokens", 60_000), emptyMap()).status)
    }

    @Test fun `prepaid markup needs an active cost card on every candidate including a fallback`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'prepaid')", team)
            catalog(pg, "chat", "openai-chat", "A", "B")
            pg.db.update("UPDATE catalog_model SET context_window=4096,max_output_tokens=512 WHERE id='model'")
            pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote)
                VALUES ('public','A','model',true),('public','B','model',true)""")
            val admin = pricingAdmin(pg.db, pg.tx)
            val pricing = PricingQuery(pg.db)
            admin.card("list", CardVersion("CNY", rates("1","2","4")))
            admin.card("free", CardVersion("CNY", rates("0","0","0")))
            admin.endpoint("A", "SALE", EndpointVersion(cardId = "list"))
            admin.endpoint("B", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = bd("2")))
            admin.policy("public", PolicyVersion(listOf(QuoteRule("channel", "ENDPOINT_LIST"))))
            fun now() = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            fun quote(at: Instant, vararg ids: String) = pricing.prepaidChatQuote(team, "public", "openai-chat", ids.toList(), at, 16)
            val missing = now()
            val independent = quote(missing, "A").amount
            assertTrue(independent.signum() > 0)
            assertThrows(ResponseStatusException::class.java) { quote(missing, "A", "B") }
            assertThrows(ResponseStatusException::class.java) { quote(missing, "B", "A") }
            admin.endpoint("B", "PURCHASE", EndpointVersion(cardId = "free"))
            val active = now()
            amount("0", quote(active, "B").amount)
            assertEquals(0, independent.compareTo(quote(active, "A", "B").amount))
            pg.db.update("UPDATE pricing_card SET deleted=true,last_update_time=clock_timestamp() WHERE id='free'")
            assertThrows(ResponseStatusException::class.java) { quote(now(), "A", "B") }
            assertEquals("missing_price", pricing.receivable(team, "public", active, "B", now(), tokens()).status)
            amount("0", pricing.receivable(team, "public", active, "B", now(), tokens(), endpointPriceAt = active).amount)
        }
    }

    @Test fun `prepaid authorization covers the most expensive allowed endpoint and cache bucket under the team contract`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'prepaid')", team)
            catalog(pg, "chat", "openai-chat", "A", "B", "C")
            pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote)
                VALUES ('public','A','model',false),('public','B','model',false),('public','C','model',false)""")
            val admin = pricingAdmin(pg.db, pg.tx)
            val pricing = PricingQuery(pg.db)
            admin.group("S", GroupVersion(bd("0.2")))
            admin.team(team, TeamVersion(groupId = "S"))
            admin.policy("public", PolicyVersion(listOf(QuoteRule("list", "ENDPOINT_LIST"))))
            val expensive = CardVersion("CNY", rates("1", "2", "4").copy(cacheWrite = bd("7"), cacheWrite1h = bd("9")), bd("2"))
            admin.card("A-list", expensive)
            admin.card("B-list", CardVersion("CNY", rates("7", "5", "15")))
            for (id in listOf("A", "B")) admin.endpoint(id, "SALE", EndpointVersion(cardId = "$id-list"))
            val accepted = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            fun quote(vararg endpoints: String, at: Instant = accepted, limit: Long? = null) =
                pricing.prepaidChatQuote(team, "public", "openai-chat", endpoints.toList(), at, limit)
            assertThrows(ResponseStatusException::class.java) { quote("A") }
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000 WHERE id='model'")
            val grant = quote("B", "A")
            amount("3.76", grant.amount)
            assertEquals(1000000L, grant.maxInputTokens)
            assertEquals(100000L, grant.maxOutputTokens)
            val short = quote("B", "A", limit = 16)
            amount("3.6000256", short.amount)
            assertEquals(16L, short.maxOutputTokens)
            assertEquals(grant.maxInputTokens, short.maxInputTokens)
            assertEquals(grant, quote("A", "B", limit = Long.MAX_VALUE))
            assertThrows(ResponseStatusException::class.java) { quote("A", limit = 0) }
            amount("1.7", quote("B").amount)
            assertThrows(ResponseStatusException::class.java) { quote("B", "C") }
            val next = accepted.plusSeconds(60)
            admin.card("B-list", CardVersion("USD", rates("10", "10", "40"), effectiveAt = next))
            assertThrows(ResponseStatusException::class.java) { quote("B", "A", at = next) }
            val late = pricing.receivable(team, "public", accepted, "B", next, tokens(), endpointPriceAt = accepted)
            assertEquals("CNY", late.currency)
            assertEquals(next, late.detail["attemptStartedAt"])
            assertEquals(accepted, late.detail["endpointPriceAt"])
            admin.policy("public", PolicyVersion(listOf(QuoteRule("net", "CONTRACT_NET", "A-list")), effectiveAt = next))
            amount("9.4", quote("B", "A", at = next).amount)
        }
    }

    @Test fun `prepaid Ark covers the reported tier even when it differs from the requested tier`() {
        val endpoint = PrepaidEndpoint("A", "volcengine-ark-beijing", 1_000_000, 100_000)
        val native = mutableMapOf<String, BigDecimal>()
        for (tier in listOf("flex", "fast", "scale")) {
            native["$tier.cacheHit"] = bd("1")
            native["$tier.cacheMiss"] = bd("1")
            native["$tier.output"] = bd("4")
        }
        native["scale.cacheWrite1h"] = bd("20")
        val tariff = Tariff("CNY", rates("1", "2", "8").copy(native = native), bd("2"), emptyMap())
        amount("8.16", prepaidTextAmount(tariff, bd("0.2"), endpoint, endpoint.maxOutputTokens))
        native.remove("flex.output")
        assertThrows(ResponseStatusException::class.java) { prepaidTextAmount(tariff, bd("0.2"), endpoint, endpoint.maxOutputTokens) }
    }

    @Test fun `media authorizations use the teams sale rule and the currently bound endpoint limits`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'studio')", team)
            catalog(pg, "image", "openai-images", "A", "B")
            pg.db.update("UPDATE catalog_model SET model_code='qwen-image-3.0' WHERE id='model'")
            pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote)
                VALUES ('public','A','model',false)""")
            val admin = pricingAdmin(pg.db, pg.tx)
            val pricing = PricingQuery(pg.db)
            val card = Rates(native = mapOf("imageOutput.qima_output_1k" to bd("2"), "imageInput.qima_input_1k" to bd(".5"),
                "imageInput.qima_input_2k" to bd("5")))
            admin.card("retail", CardVersion("CNY", card, bd("1.5")))
            admin.group("S", GroupVersion(bd(".2")))
            admin.team(team, TeamVersion(groupId = "S"))
            admin.policy("public", PolicyVersion(listOf(QuoteRule("retail", "FIXED_LIST", "retail"))))
            val at = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            fun quote(endpoint: String = "A", whenAccepted: Instant = at) =
                pricing.prepaidMediaQuote(team, "public", "openai-images", listOf(endpoint), whenAccepted)
            assertThrows(ResponseStatusException::class.java) { quote() }
            val limits = MediaPrepaidLimits(2, 1, null, null, false, "1024x1024", null)
            val supplied = limits.forTarget("operator-override", "different-model", "different-route")
            assertThrows(ResponseStatusException::class.java) { admin.setMediaLimits("A", "openai-images", supplied) }
            admin.setMediaLimits("A", "openai-images", limits)
            admin.setMediaLimits("B", "openai-images", limits)
            assertEquals(limits, admin.mediaLimits("A", "openai-images"))
            pg.db.update("UPDATE catalog_endpoint SET provider_endpoint_id='ep-wire' WHERE id='A'")
            assertThrows(ResponseStatusException::class.java) { quote() }
            admin.setMediaLimits("A", "openai-images", limits)
            assertEquals(limits.forTarget("provider", "qwen-image-3.0", "ep-wire"), quote().limits)
            amount("2.7", quote().amount)
            assertThrows(ResponseStatusException::class.java) { quote("B") }
            val later = at.plusSeconds(60)
            admin.policy("public", PolicyVersion(listOf(QuoteRule("net", "CONTRACT_NET", "retail")), effectiveAt = later))
            amount("9", quote(whenAccepted = later).amount)
            admin.retireMediaLimits("A", "openai-images")
            assertThrows(ResponseStatusException::class.java) { quote() }
        }
    }

    @Test fun `declared reconciliation is checked with zero missing and signed long boundaries`() {
        val max = Long.MAX_VALUE
        val valid = tokens(0).put("cacheHitTokens", 0).put("cacheMissTokens", max).put("inputTokens", max)
            .put("outputTokens", 0).put("totalTokens", max)
        assertEquals("consistent", tokenUsageStatus(valid))
        assertEquals("incomplete", tokenUsageStatus(valid.deepCopy().putNull("outputTokens")))
        assertEquals("inconsistent", tokenUsageStatus(valid.deepCopy().put("cacheHitTokens", 1)))
        assertEquals("inconsistent", tokenUsageStatus(valid.deepCopy().put("cacheWriteTokens", -1)))
        assertEquals("inconsistent", tokenUsageStatus(valid.deepCopy().put("totalTokens", max.toBigInteger() + java.math.BigInteger.ONE)))
        assertEquals("unknown", tokenUsageStatus(null))
    }

    @Test fun `historical group contract and attempt prices remain scoped to the accepted team`() {
        PostgresFixture.dml().use { pg ->
            val enterprise = UUID.randomUUID()
            val personal = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'enterprise'),(?, 'personal')", enterprise, personal)
            catalog(pg, "chat", "openai-chat", "B", "C", "D")
            val admin = pricingAdmin(pg.db, pg.tx)
            val service = PricingQuery(pg.db)
            admin.group("S", GroupVersion(bd("0.20")))
            admin.team(enterprise, TeamVersion("S", setOf("contract")))
            assertEquals("S", pg.db.queryForObject("SELECT group_id FROM $CURRENT_TEAM_TERMS terms WHERE team_id=?", String::class.java, enterprise))
            val buy = admin.card("buy", CardVersion("CNY", rates("0.5", "2", "4"), bd("2")))
            admin.endpoint("B", "PURCHASE", EndpointVersion(cardId = "buy"))
            admin.endpoint("B", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = bd("1.2")))
            admin.card("fixed", CardVersion("CNY", rates("0", "2", "4")))
            admin.endpoint("C", "SALE", EndpointVersion(cardId = "fixed"))
            admin.card("usd", CardVersion("USD", rates("20", "30", "40")))
            admin.endpoint("D", "SALE", EndpointVersion(cardId = "usd"))
            admin.card("net", CardVersion("CNY", rates("1", "1", "1")))
            val group = QuoteRule("group", "ENDPOINT_LIST", groupId = "S")
            val net = QuoteRule("contract", "CONTRACT_NET", "net", tag = "contract")
            val standard = QuoteRule("default", "FIXED_LIST", "fixed")
            val original = admin.policy("public", PolicyVersion(listOf(group, net, standard), "ENDPOINT_LIST"))
            val at = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val next = at.plusSeconds(60)
            admin.group("S", GroupVersion(bd("0.40"), next))
            admin.card("buy", CardVersion("CNY", rates("1", "4", "8"), bd("2"), next))
            admin.policy("public", PolicyVersion(listOf(net, group, standard), "FIXED_LIST", "fixed", next, "REVIEW"))
            admin.team(enterprise, TeamVersion(effectiveAt = next.plusSeconds(60)))
            assertThrows(ResponseStatusException::class.java) { admin.card("buy", CardVersion("CNY", rates("0", "0", "0"), effectiveAt = at)) }
            assertEquals(2, admin.history("cards", "buy").size)

            val purchase = service.purchase("B", at, tokens())
            amount("1.30", purchase.amount)
            assertEquals(buy.versionId, purchase.detail["cardVersion"])
            fun sell(team: UUID, accepted: Instant, attempted: Instant) = service.receivable(team, "public", accepted, "B", attempted, tokens())
            amount("0.312", sell(enterprise, at, at).amount)
            val late = sell(enterprise, at, next)
            amount("0.624", late.amount)
            assertEquals(original.versionId, late.detail["policyVersion"])
            amount("0.35", sell(enterprise, next, next).amount)
            amount("0.6", sell(personal, next, next).amount)
            assertEquals("missing_team", sell(UUID.randomUUID(), at, at).status)
            amount("0.6", sell(enterprise, next.plusSeconds(61), next.plusSeconds(61)).amount)
            assertEquals("WAIVE", service.undeliveredPolicy("public", at))
            assertEquals("WAIVE", service.undeliveredPolicy("public", next.minusNanos(1)))
            assertEquals("REVIEW", service.undeliveredPolicy("public", next))
            assertEquals("WAIVE", service.undeliveredPolicy("absent", next))

            val guest: JsonNode = pg.mapper.valueToTree(service.guestQuote("public", listOf("B", "C", "C", "D"), "AVG", at))
            assertEquals(2, guest["prices"].size())
            assertEquals("CNY", guest.at("/prices/0/currency").asString())
            amount("3.4", guest.at("/prices/0/rates/cacheMiss").decimalValue())
            amount("30", guest.at("/prices/1/rates/cacheMiss").decimalValue())
            val teamOffer: JsonNode = pg.mapper.valueToTree(service.teamQuote(enterprise, "public", listOf("B", "C"), at))
            amount("0.96", teamOffer.at("/prices/0/payableRates/max/cacheMiss").decimalValue())
            val contract: JsonNode = pg.mapper.valueToTree(service.teamQuote(enterprise, "public", listOf("B"), next))
            assertEquals("CONTRACT_NET", contract["mode"].asString())
            assertFalse(contract.has("discount"))
            amount("1", contract.at("/prices/0/payableRates/cacheMiss").decimalValue())
            val publicFixed: JsonNode = pg.mapper.valueToTree(service.guestQuote("public", listOf("B"), "MIN", next))
            assertEquals("FIXED", publicFixed["aggregation"].asString())
            amount("2", publicFixed.at("/prices/0/rates/cacheMiss").decimalValue())
        }
    }

    @Test fun `native cards use exact historical versions for cost plus and the teams net contract`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'video')", team)
            catalog(pg, "video-generation", "dashscope-video", "A", "B")
            val admin = pricingAdmin(pg.db, pg.tx)
            val service = PricingQuery(pg.db)
            val original = pg.mapper.readValue("""{"currency":"CNY","rates":{"native":{"videoSecond":0.123456789123456789}},"multiplier":2}""",
                CardVersion::class.java)
            val first = admin.card("buy", original)
            val freeSeconds = Rates(native = mapOf("videoSecond" to bd("0"), "videoInputImage" to bd("0.04")))
            admin.card("other", CardVersion("CNY", freeSeconds))
            admin.endpoint("B", "SALE", EndpointVersion(cardId = "other"))
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId = "buy"))
            admin.endpoint("A", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = bd("1.5")))
            admin.group("group", GroupVersion(bd("0.8")))
            admin.team(team, TeamVersion("group"))
            val list = admin.policy("public", PolicyVersion(listOf(QuoteRule("list", "ENDPOINT_LIST")), "ENDPOINT_LIST"))
            val at = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val next = at.plusSeconds(60)
            val second = admin.card("buy", original.copy(rates = Rates(native = mapOf("videoSecond" to bd("0.25"))), effectiveAt = next))
            admin.card("net", CardVersion("CNY", Rates(native = mapOf("videoSecond" to bd("0.07"))), bd("9")))
            admin.policy("public", PolicyVersion(listOf(QuoteRule("net", "CONTRACT_NET", "net")), effectiveAt = next))

            val event = pg.mapper.readTree("""{"event":"media_upstream_result","api":"dashscope-video","taskStatus":"SUCCEEDED",
                "model":"wan2.7-t2v","usageFinal":true,"usage":{"duration":3}}""")
            val purchase = service.purchaseNative("A", at, event)
            amount("0.740740734740740734", purchase.amount)
            assertEquals(first.versionId, purchase.detail["cardVersion"])
            assertEquals(second.versionId, service.purchaseNative("A", next, event).detail["cardVersion"])
            fun sell(accepted: Instant, started: Instant) = service.receivableNative(team, "public", accepted, "A", started, event)
            amount("0.8888888816888888808", sell(at, at).amount)
            val laterAttempt = sell(at, next)
            amount("1.8", laterAttempt.amount)
            assertEquals(list.versionId, laterAttempt.detail["policyVersion"])
            amount("0.21", sell(next, next).amount)

            val historical = admin.history("cards", "buy").last()
            assertEquals(first.versionId, historical["version_id"])
            val saved: JsonNode = pg.mapper.valueToTree(historical)
            amount("0.123456789123456789", saved.at("/rates/native/videoSecond").decimalValue())
            val guest: JsonNode = pg.mapper.valueToTree(service.guestQuote("public", listOf("A", "B"), "AVG", at))
            assertEquals("MIXED", guest["unit"].asString())
            assertEquals("PER_SECOND", guest.at("/nativeUnits/videoSecond").asString())
            assertEquals("PER_IMAGE", guest.at("/nativeUnits/videoInputImage").asString())
            amount("0.1851851836851851835", guest.at("/prices/0/rates/native/videoSecond").decimalValue())
            val offer: JsonNode = pg.mapper.valueToTree(service.teamQuote(team, "public", listOf("A"), at))
            assertEquals("PER_SECOND", offer["unit"].asString())
            amount("0.2962962938962962936", offer.at("/prices/0/payableRates/max/native/videoSecond").decimalValue())
            for ((key, value) in listOf("duration" to "1", "videoSecond" to "-0.5", "videoSecond" to "1E-19")) {
                val error = assertThrows(ResponseStatusException::class.java) {
                    admin.card("bad", CardVersion("CNY", Rates(native = mapOf(key to bd(value)))))
                }
                assertEquals(400, error.statusCode.value())
            }
            assertTrue(admin.history("cards", "bad").isEmpty())
        }
    }
}
