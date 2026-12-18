package org.zooway.control.pricing.sync

import org.zooway.control.PostgresFixture
import org.zooway.control.http.outbound.PublicHttpsClient
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.PriceRepo
import org.zooway.control.pricing.pricingAdmin
import org.zooway.control.pricing.Rates
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

internal class PriceSyncTest {
    private fun read(kind: String, raw: String) = SourcePrices.read(kind,raw.toByteArray())
    private fun number(raw: String) = BigDecimal(raw)

    @Test fun `flat USD rates preserve decimals, cache zero, missing data and provider identity`() {
        val open = read("openrouter","""{"data":[{"id":"m","pricing":{"prompt":"0.000000000000123456789012",
            "completion":"0.000004","input_cache_read":"0","input_cache_write_1h":"0.000007"}}]}""").single().rates!!
        assertEquals("0.000000123456789012",plain(open.cacheMiss!!))
        assertEquals("4",plain(open.output!!))
        assertEquals("0",plain(open.cacheHit!!))
        assertEquals("7",plain(open.cacheWrite1h!!))
        assertNull(open.cacheWrite)
        val raw = """{"a":{"models":{"m":{"id":"m","cost":{"input":1.000000000000000001,"output":2}}}},
            "b":{"models":{"m":{"id":"m","cost":{"input":3,"output":4}}}}}"""
        val dev = read("models_dev",raw)
        assertEquals(listOf("a","b"),dev.map { it.provider })
        assertEquals("1.000000000000000001",plain(dev.first().rates!!.cacheMiss!!))
        val one = read("oneapi","""{"data":[{"model_name":"m","quota_type":0,"model_ratio":0.75,
            "completion_ratio":3,"cache_ratio":0,"create_cache_ratio":1.25}]}""").single().rates!!
        assertEquals("1.5",plain(one.cacheMiss!!))
        assertEquals("4.5",plain(one.output!!))
        assertEquals("1.875",plain(one.cacheWrite!!))
        assertEquals("0",plain(one.cacheHit!!))
    }

    @Test fun `tiered per-request and unavailable rates require manual review`() {
        for (extra in listOf(""""tiers":[{"input":4}]""",""""context_over_200k":{"input":4}""",""""reasoning":5""")) {
            val dev = read("models_dev","""{"x":{"models":{"m":{"id":"m","cost":{"input":1,"output":2,$extra}}}}}""")
            assertNull(dev.single().rates)
        }
        for (extra in listOf(""""request":"0.5"""",""""image":"-1"""",""""input_cache_write":"invalid"""")) {
            assertNull(read("openrouter","""{"data":[{"id":"m","pricing":{"prompt":"1","completion":"2",$extra}}]}""").single().rates)
        }
        assertNull(read("oneapi","""{"data":[{"model_name":"m","quota_type":1,"model_ratio":0}]}""").single().rates)
        assertNull(read("oneapi","""{"data":[{"model_name":"m","quota_type":0,"model_ratio":2,"completion_ratio":2,
            "billing_mode":"tiered_expr"}]}""").single().rates)
        assertThrows(ResponseStatusException::class.java) { read("openrouter","""{"data":{}}""") }
    }

    @Test fun `public HTTPS rejects internal targets before network access`() {
        PublicHttpsClient(null,3).use { client ->
            for (url in listOf("http://example.com/", "https://169.254.169.254/latest/", "https://100.100.100.200/",
                    "https://[::1]/", "https://192.168.1.2/", "https://127.0.0.1/", "https://user@example.com/")) {
                assertEquals(400,assertThrows(ResponseStatusException::class.java) { client.validate(url) }.statusCode.value())
            }
        }
    }

    @Test fun `confirmed versions preserve native and missing dimensions, rollback covers earlier items`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val admin = pricingAdmin(pg.db,pg.tx)
            val repo = PriceRepo(pg.db)
            val manager = PriceSyncManager(repo)
            val previous = admin.card("retail",CardVersion("USD",Rates(cacheMiss=number("8"),output=number("12"),
                cacheWrite1h=number("17"),native=mapOf("imageOutput" to number("0.035"))),number("1.25")))
            val edited = PriceUpdate("retail","USD",cacheMiss=number("0.123456789012345678"),expectedVersionId=previous.versionId)
            assertEquals(400,assertThrows(ResponseStatusException::class.java) {
                pg.tx.execute { manager.apply(listOf(edited.copy(multiplier=BigDecimal.ONE)), admin::card) }
            }.statusCode.value())
            assertThrows(ResponseStatusException::class.java) {
                pg.tx.execute { manager.apply(listOf(edited,PriceUpdate("absent","USD",output=BigDecimal.ONE)), admin::card) }
            }
            assertEquals(previous.versionId,repo.cards(listOf("retail")).getValue("retail").versionId)
            pg.tx.execute { manager.apply(listOf(edited), admin::card) }
            val after = repo.cards(listOf("retail")).getValue("retail")
            assertEquals("0.123456789012345678",plain(after.rates.cacheMiss!!))
            assertEquals("12",plain(after.rates.output!!))
            assertEquals("17",plain(after.rates.cacheWrite1h!!))
            assertEquals("0.035",plain(after.rates.native.getValue("imageOutput")))
            assertEquals("1.25",plain(after.multiplier))
            assertEquals(409,assertThrows(ResponseStatusException::class.java) {
                pg.tx.execute { manager.apply(listOf(edited), admin::card) }
            }.statusCode.value())
        }
    }
}
