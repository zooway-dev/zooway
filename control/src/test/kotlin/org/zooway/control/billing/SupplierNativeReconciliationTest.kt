package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.billing.reports.BillingReportQuery
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Timestamp
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class SupplierNativeReconciliationTest {
    @Test fun `multimodal statements deduplicate final evidence and retain original discrepancies`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val reports = BillingReportQuery(pg.db,pg.tx,pg.mapper)
            val statements = supplierStatements(reports, pg.db, pg.tx, pg.mapper)
            val at = Instant.parse("2026-11-02T00:00:00Z")
            val week = pg.prepareLedgerAt(at)
            fun receipt(id: String, kind: String, api: String, usage: String) {
                val start = Timestamp.from(at)
                pg.db.update("INSERT INTO billing_request(ledger_week,request_id,first_seen_at) VALUES (?,?,?)",week,id,start)
                pg.db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,started_at,endpoint_id,usage_status,purchase_status)
                    VALUES (?,?,?,?,'mixed','unverified','missing_price')""",week,id,id,start)
                val payload = """{"api":"$api","usageFinal":true,"usage":$usage}"""
                pg.db.update("""INSERT INTO billing_native_usage(endpoint_id,event_kind,item_id,request_id,attempt_id,observed_at,
                    evidence_rank,billing_id,payload) VALUES ('mixed',?,?,?,?,?,2,?,?::jsonb)""",kind,id,id,id,start,id,payload)
            }
            receipt("img","media_upstream_result","ark-images","""{"generated_images":3}""")
            receipt("vid","media_upstream_result","dashscope-video","""{"duration":2.75}""")
            receipt("audio","realtime_response_usage","dashscope-realtime","""{"input_tokens":13,
                "input_token_details":{"text_tokens":3,"audio_tokens":10,"cached_tokens":2,"cached_tokens_details":{"audio_tokens":2}},
                "output_tokens":5,"output_token_details":{"text_tokens":1,"audio_tokens":4}}""")
            receipt("gw-denied","media_upstream_result","ark-images","{}")
            pg.db.update("UPDATE billing_attempt SET started_at='epoch',purchase_status='not_billable' WHERE request_id='gw-denied'")
            pg.db.update("UPDATE billing_native_usage SET evidence_rank=0 WHERE billing_id='gw-denied'")
            val values = mapOf("outputImages" to 2.toBigDecimal(),"videoSeconds" to BigDecimal("2.75"),
                "audioInputTokens" to 10.toBigDecimal(),"cachedAudioInputTokens" to 2.toBigDecimal(),"audioOutputTokens" to 4.toBigDecimal())
            val s = SupplierStatement("mixed",at,at.plusSeconds(1),nativeUsage=values)
            val compared = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(reports.compare(s))
            assertEquals("mismatch",compared.path("status").asString())
            assertEquals(3,compared.path("attempts").intValue())
            assertEquals(1,compared.at("/nativeComparison/outputImages/delta").intValue())
            for (unit in values.keys-"outputImages") assertEquals("matched",compared.at("/nativeComparison/$unit/status").asString())
            assertEquals(1,compared.at("/nativeComparison/audioInputTokens/items").intValue())
            pg.db.update("UPDATE billing_native_usage SET evidence_rank=1 WHERE billing_id='vid'")
            statements.recordSupplier("source-1",s,pg.financeActor)
            pg.db.update("UPDATE billing_native_usage SET evidence_rank=2 WHERE billing_id='vid'")
            statements.recordSupplier("source-1",s,pg.financeActor)
            val document = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(reports.supplier("mixed","source-1"))
            assertEquals("pending",document.at("/firstComparison/status").asString())
            assertTrue(document.at("/firstComparison/nativeComparison/videoSeconds/delta").isNull)
            assertEquals(-1, document.at("/firstComparison/nativeComparison/videoSeconds/observed").intValue())
            assertEquals(1,document.at("/firstComparison/pendingAttempts").intValue())
            assertEquals("mismatch",document.at("/currentComparison/status").asString())
            pg.db.update("UPDATE billing_native_usage SET conflict_payload=payload WHERE billing_id='audio'")
            val conflicting = reports.compare(s.copy(amount=BigDecimal.ZERO,currency="CNY"))
            assertEquals(3.toBigInteger(),conflicting["pendingAttempts"])
            assertEquals(1.toBigInteger(),conflicting["pendingUsageAttempts"])
            pg.db.update("UPDATE billing_attempt SET started_at='epoch' WHERE request_id='vid'")
            val undated = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(reports.compare(s.copy(nativeUsage=mapOf("videoSeconds" to BigDecimal("2.75")))))
            assertEquals("pending",undated.at("/nativeComparison/videoSeconds/status").asString())
            assertTrue(undated.at("/nativeComparison/videoSeconds/delta").isNull)
            assertEquals(409,assertThrows(ResponseStatusException::class.java) {
                statements.recordSupplier("source-1",s.copy(nativeUsage=mapOf("outputImages" to 3.toBigDecimal())),pg.financeActor)
            }.statusCode.value())
            assertEquals("no_records",reports.compare(s.copy(from=at.plusSeconds(1),to=at.plusSeconds(2)))["status"])
            assertEquals(400,assertThrows(ResponseStatusException::class.java) {
                reports.compare(s.copy(nativeUsage=mapOf("inputImages" to BigDecimal("0.5"))))
            }.statusCode.value())
        }
    }

    @Test fun `native amounts compare independently and an unknown token bucket never counts as zero`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
            val statements = supplierStatements(reports, pg.db, pg.tx, pg.mapper)
            val at = Instant.parse("2026-11-01T00:00:00Z")
            val start = Timestamp.from(at)
            val week = pg.prepareLedgerAt(at)
            pg.db.update("INSERT INTO billing_request(ledger_week,request_id,first_seen_at) VALUES (?,'image',?),(?,'chat',?)", week, start, week, start)
            pg.db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,started_at,endpoint_id,usage_status,cache_hit,
                cache_miss,output_tokens,purchase_status,purchase_currency,purchase_amount) VALUES
                (?,'image','image',?,'mixed','consistent',DEFAULT,DEFAULT,DEFAULT,'priced','CNY',1.20),
                (?,'chat','chat',?,'mixed','consistent',0,100,5,'priced','CNY',0.30)""", week,start,week,start)
            val bill = SupplierStatement("mixed", at, at.plusSeconds(1), currency = "CNY", amount = BigDecimal("1.50"))
            val amountsOnly = reports.compare(bill)
            assertEquals("matched", amountsOnly["status"])
            assertEquals(emptyMap<String, Any>(), amountsOnly["tokenDelta"])
            assertEquals("mismatch", reports.compare(bill.copy(amount = BigDecimal("1.55")))["status"])

            val combined = reports.compare(bill.copy(cacheHitTokens = BigInteger.ZERO, outputTokens = BigInteger.valueOf(5),
                amount = BigDecimal("1.55")))
            assertEquals("pending", combined["status"])
            assertEquals(BigInteger.ONE, combined["pendingUsageAttempts"])
            assertEquals(mapOf("cacheHitTokens" to null, "outputTokens" to null), combined["tokenDelta"])
            assertEquals(0, BigDecimal("-.05").compareTo(combined["amountDelta"] as BigDecimal))
            // Supplier statements can be stored and re-read without any token fields.
            statements.recordSupplier("media-invoice", bill, pg.financeActor)
            assertEquals("matched", pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(
                reports.supplier("mixed", "media-invoice")).at("/currentComparison/status").asString())
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                reports.compare(bill.copy(currency = null, amount = null))
            }.statusCode.value())
        }
    }
}
