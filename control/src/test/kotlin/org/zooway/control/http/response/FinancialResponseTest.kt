package org.zooway.control.http.response

import org.zooway.control.PostgresFixture
import org.zooway.control.reporting.BillDirectoryQuery
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.zooway.control.http.HistoryWindow
import java.time.Instant
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

internal class FinancialResponseTest {
    private val json = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    @Test fun `reviewed customer rates remain exact text across the response boundary`() {
        val preview = financialDecimals(json.readTree("""{"endpoints":[{"priority":1,"saleUnitRates":{
            "cacheMiss":1.440000000000000001,"cacheHit":0,"cacheWrite":-1,
            "native":{"imageInput":0.000000000000000002}}}]}"""))
        assertEquals(json.readTree("""{"endpoints":[{"priority":1,"saleUnitRates":{
            "cacheMiss":"1.440000000000000001","cacheHit":"0","cacheWrite":"-1",
            "native":{"imageInput":"0.000000000000000002"}}}]}"""), preview)
    }

    @Test fun `purchase totals retain their last decimal even when the application mapper reads floats as doubles`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val request = "purchase-precision"
            val expected = mapOf("CNY" to "1.5260000000000000002", "USD" to "1.5260000000000000004")
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES (?,now())", request)
            for ((currency, amount) in expected) {
                pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,usage_status,purchase_status,purchase_currency,purchase_amount)
                    VALUES (?,?,'consistent','priced',?,?)""", request, currency, currency, amount.toBigDecimal())
            }
            val mapper = JsonMapper.builder().disable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
            val bills = BillDirectoryQuery(pg.reporting, mapper).bills(null, HistoryWindow.require(Instant.now().minusSeconds(3600), Instant.now().plusSeconds(3600)), null, 1, 1)
            val purchases = financialDecimals(mapper.valueToTree(bills)).at("/items/0/purchases")
            assertEquals(expected, purchases.associate { purchase ->
                val currency = purchase.path("currency")
                val amount = purchase.path("amount")
                assertTrue(currency.isString)
                assertTrue(amount.isString)
                currency.stringValue() to amount.stringValue()
            })
        }
    }

    @Test fun `prices and unit counts with identical field names keep their distinct wire types`() {
        val body = financialDecimals(json.readTree("""{
            "rates":{"min":{"output":0,"native":{"audioInput":1E-18}}}, "card_id":"price", "cache_hit":-1,
            "attempts":[{"cache_hit":19,"output_tokens":2}],
            "frozenTeams":[{"oldestHoldAmount":0.00054000000000000001,"overdueAmount":0.02102000000000000001,"totalFrozen":1,"requestCount":2}],
            "nativeLines":{"video":{"unit":"PER_SECOND","quantity":2},"image":{"unit":"PER_IMAGE","quantity":2}},
            "nativeComparison":{"videoSeconds":{"observed":-1,"items":2},"inputImages":{"observed":0,"items":3}},
            "purchases":[{"amount":2.01,"attempts":1}],"saleAmount":null,"durationMs":123,"marginPct":2.5}"""))
        assertEquals(json.readTree("""{
            "rates":{"min":{"output":"0","native":{"audioInput":"0.000000000000000001"}}}, "card_id":"price", "cache_hit":"-1",
            "attempts":[{"cache_hit":19,"output_tokens":2}],
            "frozenTeams":[{"oldestHoldAmount":"0.00054000000000000001","overdueAmount":"0.02102000000000000001","totalFrozen":"1","requestCount":2}],
            "nativeLines":{"video":{"unit":"PER_SECOND","quantity":"2"},"image":{"unit":"PER_IMAGE","quantity":2}},
            "nativeComparison":{"videoSeconds":{"observed":"-1","items":2},"inputImages":{"observed":0,"items":3}},
            "purchases":[{"amount":"2.01","attempts":1}],"saleAmount":null,"durationMs":123,"marginPct":2.5}"""), body)
    }
}
