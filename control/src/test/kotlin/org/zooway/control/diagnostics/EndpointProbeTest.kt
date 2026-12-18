package org.zooway.control.diagnostics

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.NativeSettlementTest
import org.zooway.control.dashboard.storefront.StorefrontQuery
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class EndpointProbeTest {
    @Test fun minimumMediaPurchaseUsesEffectiveVersionAndNoHoldOrReportIsCreated() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = "dashscope-video"
            val account = NativeSettlementTest.Account(pg, api, mapOf("videoSecond.720p" to "0.60"))
            pg.db.update("UPDATE catalog_endpoint SET upstream_model='wan2.7-t2v-2026-06-12' WHERE id='ep'")
            val service = EndpointProbeFacade(EndpointProbeQuery(pg.db),EndpointCostsQuery(pg.db),PricingQuery(pg.db))
            val input = ProbeEstimate(api, "public", calls = 1, usage = pg.mapper.readTree("""
                {"event":"media_upstream_result","api":"dashscope-video","usageFinal":true,
                 "usage":{"duration":2,"resolution":"720p"}}"""))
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
