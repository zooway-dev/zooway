package org.zooway.control.diagnostics

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import org.zooway.control.billing.NativeSettlementTest
import org.zooway.control.billing.wallet.WalletQuery
import org.zooway.control.dashboard.storefront.StorefrontQuery
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.PolicyVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.QuoteRule
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.TeamVersion
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.web.server.ResponseStatusException

internal class EndpointProbeTest {
    @Test fun auditHistoryKeepsProcurementButHidesTheDiagnosticPayerAndQuote() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val http = AdminHttp(pg)
            val user = http.user("history-reader")
            http.provision(user, "history-reader", "audit")
            val auditor = http.login("history-reader")["sessionToken"].asString()
            pg.db.update("""UPDATE catalog_endpoint SET latest_probe='{"estimate":{"teamId":"payer","teamName":"Diagnostics",
                "saleAmount":"0.02","saleCurrency":"USD","saleMode":"CONTRACT_NET","currency":"CNY","amount":"0.01",
                "visionHold":"2.10","insufficientFunds":false}}'
                WHERE id='ep'""")
            fun history(token: String) = http.call(get("/admin/catalog/endpoints/ep/probe"), token)["estimate"]
            val audit = history(auditor)
            assertEquals("0.01", audit["amount"].asString())
            assertEquals("CNY", audit["currency"].asString())
            val operator = history(http.root)
            for (key in listOf("teamId", "teamName", "saleAmount", "saleCurrency", "saleMode", "visionHold", "insufficientFunds")) {
                assertFalse(audit.has(key), key)
                assertTrue(operator.has(key), key)
            }
        }
    }

    @Test fun readinessUsesOnlyTheCurrentOperatorsKeyAndThePublishedRoute() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val http = AdminHttp(pg)
            val operator = http.user("probe-reader")
            http.provision(operator, "probe-reader", "audit")
            val session = http.login("probe-reader")["sessionToken"].asString()
            fun read(protocol: String = "openai-chat", name: String = "public") =
                get("/admin/diagnostics/endpoints/ep/readiness").param("protocol", protocol).param("publicModel", name)
                    .param("teamId", account.team.toString())
            http.call(read(), session, expected = 403)
            http.grant(operator, "catalog", true, http.root)
            http.call(read("openai-responses"), session, expected = 404)
            http.call(read(name = "other"), session, expected = 404)
            val payer = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val fresh = http.call(read(), session)
            assertEquals("POSTPAID", fresh["billingMode"].asString())
            assertFalse(fresh["needsHold"].booleanValue())
            assertTrue(fresh["fundsAvailable"].booleanValue())
            assertTrue(fresh["authorized"].booleanValue())
            pg.db.update("UPDATE account_team SET billing_mode='PREPAID',denied_models=ARRAY['public'] WHERE id=?", payer)
            val before = http.call(read(), session)
            assertTrue(before["needsHold"].booleanValue())
            assertEquals(payer.toString(), before["teamId"].asString())
            assertEquals("Operator diagnostics", before["teamName"].asString())
            assertEquals("native", before["modelId"].asString())
            assertEquals("native", before["providerModel"].asString())
            assertTrue(before["keyAvailable"].booleanValue())
            for (key in listOf("authorized", "specsReady", "purchaseReady", "saleReady", "fundsAvailable"))
                assertFalse(before[key].booleanValue(), key)
            for (key in listOf("digest", "keyId", "cardId", "balance", "available", "models")) assertFalse(before.has(key))
            pg.db.update("UPDATE account_api_key SET expires_at=now() WHERE diagnostic AND user_id=?", UUID.fromString(operator))
            assertFalse(http.call(read(), session)["keyAvailable"].booleanValue())
            assertTrue(http.call(read(), http.root)["keyAvailable"].booleanValue())
            pg.db.update("UPDATE account_team SET denied_models='{}' WHERE id=?", payer)
            pg.db.update("UPDATE catalog_model SET context_window=4096,max_output_tokens=64 WHERE id='native'")
            pg.db.update("UPDATE catalog_endpoint SET upstream_model='other-upstream' WHERE id='ep'")
            val ready = http.call(read(), http.root)
            assertEquals("other-upstream", ready["providerModel"].asString())
            assertTrue(ready["authorized"].booleanValue())
            assertTrue(ready["specsReady"].booleanValue())
            pg.db.update("UPDATE catalog_publication SET group_ids=ARRAY['A'] WHERE public_model='public'")
            assertTrue(http.call(read(), http.root)["authorized"].booleanValue())
            pg.db.update("UPDATE account_team SET denied_models=ARRAY['public'] WHERE id=?", payer)
            assertFalse(http.call(read(), http.root)["authorized"].booleanValue())
            http.grant(operator, "catalog", false, http.root)
            http.call(read(), session, expected = 403)
        }
    }

    @Test fun positiveBalanceBelowVisionHoldIsRejectedBeforePaidChecks() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val prices = PricingQuery(pg.db)
            val service = EndpointProbeFacade(EndpointProbeQuery(pg.db, pg.tx), WalletQuery(pg.db), prices)
            val user = pg.db.queryForObject("SELECT user_id FROM operator_system_state", UUID::class.java)!!
            val payer = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy", Long::class.java)!!
            val sample = ProbeEstimate("openai-chat", "public", revision, calls = 10)
            pg.db.update("UPDATE catalog_model SET context_window=1048576, max_output_tokens=256 WHERE id='native'")
            account.prices.card("buy", CardVersion("CNY", Rates("0.5".toBigDecimal(), BigDecimal.ONE, "2".toBigDecimal())))
            fun facts() = service.readiness(user, "ep", sample.protocol, sample.publicModel)
            fun quote() = service.estimate("ep", sample)
            assertNull(quote()["visionHold"])
            pg.db.update("UPDATE account_team SET billing_mode='PREPAID' WHERE id=?", payer)
            pg.db.update("UPDATE billing_wallet SET balance=0.1 WHERE team_id=?", payer)
            val minimum = prices.prepaidChatQuote(payer, sample.publicModel, sample.protocol, listOf("ep"), Instant.now(), 64).amount
            assertEquals(0, minimum.compareTo(BigDecimal("2.097408")))
            assertEquals(0, minimum.compareTo(BigDecimal(facts()["visionHold"] as String)))
            assertEquals(facts()["visionHold"], quote()["visionHold"])
            assertEquals(false, facts()["fundsAvailable"])
            assertEquals(true, quote()["insufficientFunds"])
            pg.db.update("UPDATE billing_wallet SET balance=? WHERE team_id=?", minimum, payer)
            assertEquals(true, facts()["fundsAvailable"])
            assertEquals(false, quote()["insufficientFunds"])
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID',credit_limit=1,credit_currency='CNY' WHERE id=?", payer)
            assertEquals(false, facts()["fundsAvailable"])
            assertEquals(true, quote()["insufficientFunds"])
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE team_id=?", Int::class.java, payer))
        }
    }

    @Test fun excludedDiagnosticTeamSeesItsOwnEffectiveQuoteAndNoDefaultZero() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val service = EndpointProbeFacade(EndpointProbeQuery(pg.db, pg.tx), WalletQuery(pg.db), PricingQuery(pg.db))
            val user = pg.db.queryForObject("SELECT user_id FROM operator_system_state", UUID::class.java)!!
            val payer = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy", Long::class.java)!!
            val sample = ProbeEstimate("openai-chat", "public", revision, calls = 2, usage = pg.mapper.readTree("""
                {"status":"consistent","inputTokens":1000,"cacheHitTokens":0,"cacheMissTokens":1000,
                 "outputTokens":500,"totalTokens":1500,"cacheWriteTokens":0,"cacheWrite1hTokens":0}"""))
            fun read() = service.readiness(user, "ep", sample.protocol, sample.publicModel)
            fun estimate() = service.estimate("ep", sample)
            assertNull(estimate()["amount"])
            assertNull(estimate()["saleAmount"])
            val prices = account.prices
            prices.card("buy", CardVersion("CNY", Rates(BigDecimal.ONE, "2".toBigDecimal(), "4".toBigDecimal())))
            assertEquals(true, read()["fundsAvailable"])
            pg.db.update("UPDATE account_team SET billing_mode='PREPAID',denied_models=ARRAY['public'] WHERE id=?", payer)
            val priced = read()
            assertEquals(false, priced["authorized"])
            assertEquals(false, priced["fundsAvailable"])
            assertEquals(true, priced["purchaseReady"])
            assertEquals(true, priced["saleReady"])
            val quote = estimate()
            assertEquals(payer.toString(), quote["teamId"])
            assertEquals(0, BigDecimal("0.004").compareTo(BigDecimal(quote["amount"] as String)))
            assertEquals(0, BigDecimal("0.008").compareTo(BigDecimal(quote["saleAmount"] as String)))
            prices.team(payer, TeamVersion("A"))
            assertEquals(0, BigDecimal("0.0032").compareTo(BigDecimal(estimate()["saleAmount"] as String)))
            for (rate in listOf("0.200000000000000001", "0.200000000000000002")) {
                prices.card("buy", CardVersion("CNY", Rates(BigDecimal.ZERO, BigDecimal(rate), BigDecimal.ZERO)))
                assertEquals(0, BigDecimal(rate).movePointLeft(3).compareTo(BigDecimal(estimate()["amount"] as String)))
            }
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID',credit_limit=0,credit_currency='CNY' WHERE id=?", payer)
            assertEquals(false, read()["fundsAvailable"])
            pg.db.update("UPDATE account_team SET credit_limit=1 WHERE id=?", payer)
            assertEquals(true, read()["fundsAvailable"])
            pg.db.update("UPDATE account_team SET credit_limit=-1,credit_currency='',billing_mode='PREPAID' WHERE id=?", payer)
            prices.card("net", CardVersion("CNY", Rates(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)))
            prices.policy("public", PolicyVersion(listOf(QuoteRule("private", "CONTRACT_NET", "net", "A"))))
            assertEquals("CONTRACT_NET", estimate()["saleMode"])
            assertEquals(0, BigDecimal(estimate()["saleAmount"] as String).signum())
            assertEquals(true, read()["fundsAvailable"])
            pg.db.update("UPDATE pricing_endpoint_version SET deleted=true WHERE endpoint_id='ep' AND purpose='PURCHASE'")
            val missing = read()
            assertEquals("DEFAULT_ZERO", missing["priceSource"])
            assertEquals(false, missing["purchaseReady"])
            assertEquals(true, missing["saleReady"])
            assertNull(estimate()["amount"])
            prices.policy("public", PolicyVersion(emptyList(), guestMode = "FIXED_LIST", guestCardId = "net"))
            assertEquals(false, read()["saleReady"])
            assertNull(estimate()["saleAmount"])
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_request", Int::class.java))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry", Int::class.java))
        }
    }

    @Test fun minimumMediaPurchaseUsesEffectiveVersionAndNoHoldOrReportIsCreated() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = "dashscope-video"
            val account = NativeSettlementTest.Account(pg, api, mapOf("videoSecond.720p" to "0.60"))
            pg.db.update("UPDATE catalog_endpoint SET upstream_model='wan2.7-t2v-2026-06-12' WHERE id='ep'")
            val service = EndpointProbeFacade(EndpointProbeQuery(pg.db, pg.tx), WalletQuery(pg.db), PricingQuery(pg.db))
            val input = ProbeEstimate(api, "public", calls = 1, usage = pg.mapper.readTree("""
                {"event":"media_upstream_result","api":"dashscope-video","usageFinal":true,
                 "usage":{"duration":2,"resolution":"720p"}}"""))
            val postpaid = service.limits("ep", input)
            assertNull(postpaid.blocked)
            assertNull(postpaid.mediaLimits)
            pg.db.update("""UPDATE account_team SET billing_mode='PREPAID'
                WHERE id=(SELECT diagnostic_team_id FROM operator_system_state WHERE singleton)""")
            assertNotNull(service.limits("ep", input).blocked)
            account.prices.setMediaLimits("ep",api,MediaPrepaidLimits(null, 0, 5, null, null, null, "720p"))
            val limits = service.limits("ep", input)
            assertNull(limits.blocked)
            assertEquals("720p", limits.mediaLimits?.videoResolution())
            val revision = pg.db.queryForObject("SELECT revision FROM catalog_global_policy",Long::class.java)!!
            val sample = input.copy(catalogRevision = revision)
            val estimate = service.estimate("ep", sample)
            assertEquals("CNY", estimate["currency"])
            assertEquals(0, BigDecimal("1.20").compareTo(BigDecimal(estimate["amount"] as String)))
            assertEquals("CNY", estimate["saleCurrency"])
            assertEquals(0, BigDecimal("2.40").compareTo(BigDecimal(estimate["saleAmount"] as String)))
            assertThrows(ResponseStatusException::class.java) { service.estimate("ep",sample.copy(catalogRevision = revision - 1)) }
            account.prices.card("buy",CardVersion("CNY",Rates(native = mapOf("videoSecond.720p" to BigDecimal.ZERO))))
            assertEquals(0, BigDecimal(service.estimate("ep",sample)["amount"] as String).signum())
            pg.db.update("DELETE FROM pricing_endpoint_version WHERE endpoint_id='ep' AND purpose='PURCHASE'")
            val unknown = service.estimate("ep",sample)
            assertEquals("DEFAULT_ZERO",unknown["priceSource"])
            assertNull(unknown["amount"])
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM billing_request",Int::class.java))
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM async_task_resource",Int::class.java))
            assertEquals("{}",pg.db.queryForObject("SELECT latest_probe::text FROM catalog_endpoint WHERE id='ep'",String::class.java))
        }
    }

    @Test fun storefrontRequiresPublishedFreshReportAndDistinguishesLocalBlocks() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            NativeSettlementTest.Account(pg, "openai-images", mapOf("imageOutput.1024x1024" to "1.00"))
            val query = StorefrontQuery(pg.db)
            val since = Instant.now().minusSeconds(3600)
            val before = query.channels(since)
            assertEquals(0, before["verified"])
            fun report(status: String, api: String, at: Instant) {
                val data = """{"cases":[{"status":"$status"}],"protocol":"$api","probedAt":"$at"}"""
                pg.db.update("UPDATE catalog_endpoint SET latest_probe=?::jsonb WHERE id='ep'",data)
            }
            report("blocked","openai-images", Instant.now())
            assertEquals(0,query.channels(since)["verified"])
            report("pass","openai-chat", Instant.now())
            assertEquals(0,query.channels(since)["verified"])
            report("pass","openai-images", since.minusSeconds(1))
            assertEquals(0,query.channels(since)["verified"])
            report("pass","openai-images", Instant.now())
            assertEquals(1,query.channels(since)["verified"])
            pg.db.update("UPDATE catalog_publication SET active=false WHERE public_model='public'")
            assertEquals(0,query.channels(since)["verified"])
        }
    }
}
