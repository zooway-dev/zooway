package org.zooway.control.pricing.preview

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.id.UuidV7
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.management.AccountAdministrationService.GrantPreview
import org.zooway.control.accounts.management.AccountAdministrationService.Models
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.pricing.*
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class PricingPreviewTest {
    private val team = UuidV7.create()
    private val sample = PricingPreviewInput(team, inputTokens = 300_000, cacheHitTokens = 100_000, outputTokens = 50_000)

    private fun catalog(pg: PostgresFixture, api: String = "openai-chat"): PricingPreviewFacade {
        pg.db.update("INSERT INTO account_team(id,name,granted_models,billing_mode) VALUES (?, 'trial',ARRAY['studio'],'POSTPAID')", team)
        pg.db.update("""UPDATE system_config SET value=value || '{"defaultPersonalModels":["studio","retired"]}'::jsonb,
            last_update_time=clock_timestamp() WHERE config_key='site'""")
        pg.db.update("""INSERT INTO catalog_endpoint(id,provider_id,model_id,protocols,enabled,validation_status,approved_protocols)
            SELECT id,'kimi-official','kimi-k3',ARRAY[?]::text[],true,'passed',ARRAY[?]::text[]
            FROM unnest(ARRAY['A','B','C']) id""", api, api)
        pg.db.update("INSERT INTO catalog_publication(public_model,model_id,active) VALUES ('studio','kimi-k3',true)")
        pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote,route_order)
            VALUES ('studio','A','kimi-k3',true,1),('studio','B','kimi-k3',false,0),('studio','C','kimi-k3',true,2)""")
        val query = PricingPreviewQuery(pg.db, pg.tx, ControlDatabaseSettings("", "", ""))
        assertEquals("on", query.snapshot { pg.db.queryForObject("SHOW transaction_read_only", String::class.java)!! })
        return PricingPreviewFacade(query, PricingQuery(pg.db), EndpointCostsQuery(pg.db))
    }

    private fun amount(expected: String, actual: BigDecimal?) =
        assertEquals(0, BigDecimal(expected).compareTo(requireNotNull(actual)))

    @Test fun `product and customer projections leave grants intact and refuse stale prices before granting`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg)
            val directory = AccountFixture(pg.db, pg.tx).administration
            pg.db.update("UPDATE account_team SET granted_models='{}',last_update_time=clock_timestamp() WHERE id=?", team)
            pg.db.update("""UPDATE system_config SET value=value || '{"defaultPersonalModels":[]}'::jsonb,
                last_update_time=clock_timestamp() WHERE config_key='site'""")
            val prices = pricingAdmin(pg.db, pg.tx)
            val rates = Rates(BigDecimal.ONE, BigDecimal("4.000000000000000001"), BigDecimal.TEN)
            prices.card("delivery-card", CardVersion("CNY", rates))
            for (id in listOf("A", "B", "C")) prices.endpoint(id, "PURCHASE", EndpointVersion(cardId = "delivery-card"))
            prices.policy("studio", PolicyVersion(listOf(QuoteRule("public", "FIXED_LIST", "delivery-card"))))
            val product = PricingPreviewInput(targetMode = "personal_product", publicModel = "studio")
            val proposed = PricingPreviewInput(team, "proposed_team_grant", "studio", "openai-chat")
            assertFalse(preview.preview(product.copy(targetMode = "new_personal_user")).models.single().authorized)
            assertEquals(pg.db.queryForObject("SELECT revision::text FROM catalog_global_policy WHERE id=1", String::class.java),
                preview.preview(product).catalogRevision)
            assertTrue(preview.preview(product).models.single().apis.single().endpoints.all { it.saleReady })
            assertFalse(preview.preview(proposed.copy(targetMode = "team")).models.single().authorized)
            val checked = preview.preview(proposed)
            val old = requireNotNull(checked.grantRevision)
            amount("4.000000000000000001", checked.models.single().apis.single().endpoints.first().saleUnitRates?.cacheMiss)
            val grant = Models(setOf("studio"), emptySet(), grantPreview = GrantPreview("studio", "openai-chat", old))
            fun save(request: Models) = directory.models(team, request) {
                preview.verifyGrant(team, it.publicModel, it.api, it.revision)
            }
            assertThrows(ResponseStatusException::class.java) { save(grant.copy(models = setOf("studio", "other"))) }
            prices.card("delivery-card", CardVersion("CNY", rates.copy(cacheMiss = BigDecimal("4.000000000000000002"))))
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { save(grant) }.statusCode.value())
            assertEquals(emptyList<String>(), directory.team(team)["models"])
            val next = requireNotNull(preview.preview(proposed).grantRevision)
            assertNotEquals(old, next)
            save(grant.copy(grantPreview = GrantPreview("studio", "openai-chat", next)))
            assertTrue(preview.preview(proposed.copy(targetMode = "team")).models.single().authorized)
            assertFalse(preview.preview(product.copy(targetMode = "new_personal_user")).models.single().authorized)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_request", Int::class.java))
        }
    }

    @Test fun `proposed audience still rejects restricted products and noncommercial teams`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg)
            val proposal = PricingPreviewInput(team, "proposed_team_grant", "studio", "openai-chat")
            pg.db.update("UPDATE account_team SET granted_models='{}',last_update_time=clock_timestamp() WHERE id=?", team)
            pg.db.update("UPDATE catalog_publication SET contract_tags=ARRAY['signed'],last_update_time=clock_timestamp() WHERE public_model='studio'")
            val restricted = preview.preview(proposal)
            assertNull(restricted.grantRevision)
            assertFalse(restricted.models.single().authorized)
            assertFalse(preview.preview(proposal.copy(teamId = null, targetMode = "personal_product")).models.single().authorized)
            val key = pg.apiKey(team)
            pg.db.update("INSERT INTO referral_profile(user_id,personal_team_id) SELECT user_id,team_id FROM account_api_key WHERE id=?", key)
            val admin = AccountFixture(pg.db, pg.tx).administration
            assertEquals(true, admin.team(team)["personal"])
            assertEquals(0L, admin.teamsPage(1, 5, team.toString(), commercialOnly = true)["total"])
            assertThrows(ResponseStatusException::class.java) { preview.preview(proposal) }
            assertThrows(ResponseStatusException::class.java) { preview.preview(proposal.copy(publicModel = null)) }
            assertThrows(ResponseStatusException::class.java) { preview.preview(proposal.copy(at = java.time.Instant.now())) }
        }
    }

    @Test fun `personal retail terms project every saved default, distinguish missing from free and leave accounts untouched`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg)
            val admin = pricingAdmin(pg.db, pg.tx)
            admin.card("free", CardVersion("CNY", Rates(BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO)))
            admin.card("retail", CardVersion("CNY", Rates(BigDecimal("2"),BigDecimal("4"),BigDecimal("8"))))
            admin.endpoint("A", "PURCHASE", EndpointVersion(cardId = "free"))
            admin.endpoint("A", "SALE", EndpointVersion(cardId = "retail"))
            admin.endpoint("B", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = BigDecimal("1.2")))
            val at = admin.policy("studio", PolicyVersion(listOf(QuoteRule("public-list","ENDPOINT_LIST")),
                guestMode = "FIXED_LIST", guestCardId = "free")).effectiveAt
            // V1 seeds an operator diagnostics team and wallet. Compare full rows, including balances and timestamps.
            fun accounts() = pg.db.queryForMap("""SELECT
                (SELECT jsonb_agg(t ORDER BY t.id)::text FROM account_team t) AS teams,
                (SELECT jsonb_agg(w ORDER BY w.team_id)::text FROM billing_wallet w) AS wallets,
                (SELECT count(*) FROM account_api_key) AS keys,
                (SELECT count(*) FROM billing_request) AS requests""")
            val before = accounts()
            val input = sample.copy(teamId = null, targetMode = "new_personal_user", at = at)
            val result = preview.preview(input)
            assertEquals(listOf("retired","studio"), result.models.map { it.publicModel })
            assertFalse(result.models.first().authorized)
            val model = result.models.last()
            assertTrue(model.authorized)
            assertEquals("public-list", model.ruleId)
            val choices = model.apis.single().endpoints
            assertEquals(listOf("B","A","C"), choices.map { it.endpointId })
            assertEquals("DEFAULT_ZERO", choices[0].priceSource)
            assertEquals("COST_PLUS", choices[0].saleMode)
            assertFalse(choices[0].purchaseReady)
            amount("0", choices[0].purchaseAmount)
            assertFalse(choices[0].saleReady)
            assertNull(choices[0].saleAmount)
            assertTrue(choices[0].reasons.any { it.contains("采购成本未知") })
            assertTrue(choices[0].reasons.none { it.contains("币种不匹配") })
            assertTrue(choices[0].admissionIssues.isNotEmpty())
            assertNull(choices[0].grossProfit)
            assertEquals("CARD", choices[1].priceSource)
            assertTrue(choices[1].purchaseReady)
            amount("0", choices[1].purchaseAmount)
            amount("1.40", choices[1].saleAmount)
            amount("1.40", choices[1].grossProfit)
            assertFalse(choices[2].saleReady)
            assertNull(choices[2].saleAmount)
            assertTrue(choices[2].reasons.any { it.contains("未绑定") })
            val defaults = preview.preview(PricingPreviewInput(targetMode = "new_personal_user", at = at))
            val free = defaults.models.last().apis.single().endpoints.single { it.endpointId == "A" }
            assertTrue(free.saleReady && free.purchaseReady)
            assertNull(free.saleAmount)
            val usd = PricingPreviewQuery(pg.db, pg.tx, ControlDatabaseSettings("", "", "", personalWalletCurrency = "USD"))
            val mismatch = PricingPreviewFacade(usd, PricingQuery(pg.db), EndpointCostsQuery(pg.db)).preview(input)
            assertEquals("USD", mismatch.settlementCurrency)
            val blocked = mismatch.models.last().apis.single().endpoints.single { it.endpointId == "A" }
            assertFalse(blocked.saleReady)
            assertNull(blocked.grossProfit)
            assertTrue(blocked.reasons.any { it.contains("USD") })
            assertTrue(preview.preview(input.copy(api = "openai-responses")).models.last().apis.single().reasons.single().contains("未发布"))
            assertFalse(preview.preview(input.copy(publicModel = "other")).models.single().authorized)
            assertEquals(before, accounts())
        }
    }

    @Test fun `scheduled membership changes audience business pool and payable rates at the same instant`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg)
            val admin = pricingAdmin(pg.db, pg.tx)
            admin.group("enterprise", GroupVersion(BigDecimal("0.75")))
            admin.card("cost", CardVersion("CNY", Rates(BigDecimal("1"),BigDecimal("2"),BigDecimal("4"))))
            admin.card("retail", CardVersion("CNY", Rates(BigDecimal("2"),BigDecimal("4"),BigDecimal("8"))))
            admin.endpoint("B", "PURCHASE", EndpointVersion(cardId = "cost"))
            val now = admin.policy("studio", PolicyVersion(listOf(QuoteRule("member","FIXED_LIST","retail", tag = "contract")))).effectiveAt
            val then = now.plusSeconds(600)
            admin.team(team, TeamVersion("enterprise", setOf("contract"), then))
            pg.db.update("UPDATE catalog_publication SET group_ids=ARRAY['enterprise'] WHERE public_model='studio'")
            val pool = UuidV7.create()
            pg.db.update("""INSERT INTO routing_business_pool(id,public_model,api,business_id,audience,endpoints)
                VALUES (?,'studio','openai-chat','app','group:enterprise',ARRAY['B','C','A']),
                       (?,'studio','openai-chat','app',?,ARRAY['A','B'])""", UuidV7.create(), pool, "team:$team")
            val input = sample.copy(at = then, businessId = "app")
            assertFalse(preview.preview(input.copy(at = then.minusNanos(1_000))).models.single().authorized)
            val result = preview.preview(input)
            assertEquals("enterprise", result.groupId)
            val model = result.models.single()
            assertTrue(model.authorized)
            assertEquals("contract", model.matchedTag)
            amount(".75", model.discount)
            val endpoints = model.apis.single().endpoints
            assertEquals(listOf("A","B"), endpoints.map { it.endpointId })
            val b = endpoints.last()
            amount(".70", b.purchaseAmount)
            amount("1.05", b.saleAmount)
            amount(".35", b.grossProfit)
            val real = PricingQuery(pg.db).receivable(team, "studio", then, "B", then, input.sample().tokens)
            assertEquals(real.amount, b.saleAmount)
            pg.db.update("""UPDATE account_team SET pool_preferences=?::jsonb WHERE id=?""",
                """{"$pool":{"A":{"priority":2,"weight":1.0}}}""", team)
            val viaPath = preview.preview(input.copy(api = "chat/completions")).models.single().apis.single()
            assertEquals("openai-chat", viaPath.api)
            assertEquals(listOf("B", "A"), viaPath.endpoints.map { it.endpointId })
            assertEquals(listOf(0, 2), viaPath.endpoints.map { it.priority })
            val denied = preview.preview(input.copy(businessId = null)).models.single().apis.single()
            assertTrue(denied.endpoints.isEmpty())
            assertTrue(denied.reasons.single().contains("默认业务池"))
            assertFalse(preview.preview(input.copy(teamId = null, targetMode = "new_personal_user")).models.last().authorized)
        }
    }

    @Test fun `native second quantities retain precision contract net ignores list multiplier and currencies stay separate`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg, "dashscope-video")
            val admin = pricingAdmin(pg.db, pg.tx)
            val unit = "videoSecond.720p"
            admin.card("net", CardVersion("CNY", Rates(native = mapOf(unit to BigDecimal("0.600000000000000001"))), BigDecimal.TEN))
            admin.card("buy", CardVersion("USD", Rates(native = mapOf(unit to BigDecimal("0.05")))))
            admin.endpoint("B","PURCHASE",EndpointVersion(cardId = "buy"))
            val at = admin.policy("studio",PolicyVersion(listOf(QuoteRule("signed","CONTRACT_NET","net")))).effectiveAt
            val input = PricingPreviewInput(team, at = at, unit = unit, quantity = BigDecimal("2.5"))
            val b = preview.preview(input).models.single().apis.single().endpoints.first()
            amount("1.5000000000000000025", b.saleAmount)
            amount(".125", b.purchaseAmount)
            assertEquals("CNY", b.currency)
            assertEquals("USD", b.purchaseCurrency)
            assertNull(b.grossProfit)
            val mismatch = preview.preview(sample.copy(at = at)).models.single().apis.single().endpoints.first()
            assertNull(mismatch.saleAmount)
            assertTrue(mismatch.reasons.any { it.contains("不匹配") })
            assertThrows(ResponseStatusException::class.java) { preview.preview(input.copy(inputTokens = 1)) }
            assertThrows(ResponseStatusException::class.java) { preview.preview(sample.copy(cacheHitTokens = 300_001)) }
            assertThrows(ResponseStatusException::class.java) { preview.preview(sample.copy(targetMode = "new_personal_user")) }
        }
    }

    @Test fun `wallet and credit admission list missing bounds and reserve prices without hiding an exact sale quote`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg)
            pg.db.update("UPDATE catalog_model SET context_window=-1,max_output_tokens=-1 WHERE id='kimi-k3'")
            val admin = pricingAdmin(pg.db, pg.tx)
            admin.card("partial", CardVersion("CNY", Rates(null, BigDecimal.ONE, BigDecimal.TEN)))
            val at = admin.policy("studio", PolicyVersion(listOf(QuoteRule("default", "FIXED_LIST", "partial")))).effectiveAt
            val input = sample.copy(at = at, cacheHitTokens = 0, publicModel = "studio")
            fun first(target: PricingPreviewInput) = preview.preview(target).models.single().apis.single().endpoints.first()
            val unlimited = first(input)
            assertTrue(unlimited.admissionIssues.isEmpty())
            amount(".80", unlimited.saleAmount)
            pg.db.update("UPDATE account_team SET credit_limit=100,credit_currency='CNY' WHERE id=?", team)
            val personal = input.copy(teamId = null, targetMode = "new_personal_user")
            val limited = first(input)
            assertEquals(limited.admissionIssues, first(personal).admissionIssues)
            assertTrue(limited.admissionIssues.any { it.contains("上下文窗口") })
            assertTrue(limited.admissionIssues.any { it.contains("最大输出") })
            assertTrue(limited.admissionIssues.any { it.contains("cacheHit") })
            amount(".80", limited.saleAmount)
            pg.db.update("UPDATE account_team SET billing_mode='PREPAID',credit_limit=-1 WHERE id=?", team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?, 'CNY')", team)
            assertEquals(limited.admissionIssues, first(input).admissionIssues)
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000 WHERE id='kimi-k3'")
            val full = admin.card("partial", CardVersion("CNY", Rates(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN))).effectiveAt
            assertTrue(first(input.copy(at = full)).admissionIssues.isEmpty())
            assertTrue(first(personal.copy(at = full)).admissionIssues.isEmpty())
            assertEquals(limited.admissionIssues.filter { it.contains("cacheHit") }, first(input).admissionIssues)
        }
    }

    @Test fun `video resolution fallback is per tariff and missing media limits do not erase the quote`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg, "dashscope-video")
            val admin = pricingAdmin(pg.db, pg.tx)
            admin.card("buy", CardVersion("CNY", Rates(native = mapOf("videoSecond" to BigDecimal(".4"), "videoSecond.1080p" to BigDecimal(".9")))))
            admin.card("sell", CardVersion("CNY", Rates(native = mapOf("videoSecond" to BigDecimal.ONE, "videoSecond.720p" to BigDecimal(".6")))))
            admin.endpoint("B", "PURCHASE", EndpointVersion(cardId = "buy"))
            val at = admin.policy("studio", PolicyVersion(listOf(QuoteRule("default", "FIXED_LIST", "sell")))).effectiveAt
            fun quote(unit: String) = preview.preview(PricingPreviewInput(targetMode = "new_personal_user", publicModel = "studio",
                unit = unit, quantity = BigDecimal("2"), at = at)).models.single().apis.single().endpoints.first()
            val pending = quote("videoSecond.720p")
            assertTrue(pending.admissionIssues.any { it.contains("媒体预付限制") })
            amount(".80", pending.purchaseAmount)
            amount("1.20", pending.saleAmount)
            amount(".40", pending.grossProfit)
            val limits = MediaPrepaidLimits(null, 0, 5, null, false, null, "720p")
                .forTarget("kimi-official", "wan3.0-video", "wan3.0-video")
            pg.db.update("UPDATE catalog_endpoint SET upstream_model='wan3.0-video', prepaid_media_limits=?::jsonb WHERE id='B'",
                mediaLimitJson.writeValueAsString(mapOf("dashscope-video" to limits)))
            assertTrue(quote("videoSecond.720p").admissionIssues.isEmpty())
            val hd = quote("videoSecond.1080p")
            amount("1.8", hd.purchaseAmount)
            amount("2", hd.saleAmount)
            assertTrue(hd.admissionIssues.any { it.contains("720p") })
            assertNull(quote("videoSecond").grossProfit)
        }
    }

    @Test fun `inference prices one call on its own side but never bills speech characters as embeddings`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val preview = catalog(pg, "openai-embeddings")
            val admin = pricingAdmin(pg.db, pg.tx)
            admin.card("buy", CardVersion("CNY", Rates(native = mapOf("textInput" to BigDecimal.TEN, "inferenceCall" to BigDecimal(".02")))))
            admin.card("sell", CardVersion("CNY", Rates(native = mapOf("textInput" to BigDecimal.ONE, "speechCharacter" to BigDecimal("3")))))
            admin.endpoint("B", "PURCHASE", EndpointVersion(cardId = "buy"))
            val at = admin.policy("studio", PolicyVersion(listOf(QuoteRule("default", "FIXED_LIST", "sell")))).effectiveAt
            fun quote(unit: String) = preview.preview(PricingPreviewInput(team, at = at, unit = unit,
                quantity = BigDecimal("100000"))).models.single().apis.single().endpoints.first()
            val embedded = quote("textInput")
            amount(".02", embedded.purchaseAmount)
            amount(".10", embedded.saleAmount)
            amount(".08", embedded.grossProfit)
            val wrong = quote("speechCharacter")
            assertNull(wrong.purchaseAmount)
            assertNull(wrong.saleAmount)
            assertTrue(wrong.reasons.any { it.contains("不匹配") })
            val unknown = quote("inferenceCall")
            assertNull(unknown.saleAmount)
            assertNull(unknown.grossProfit)
            assertTrue(unknown.reasons.any { it.contains("无法试算") })
        }
    }
}
