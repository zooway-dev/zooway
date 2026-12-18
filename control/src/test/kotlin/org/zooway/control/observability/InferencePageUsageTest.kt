package org.zooway.control.observability

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.BillingLedgerTest
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class InferencePageUsageTest {
    @Test fun `full usage requires a final outcome and every attempt and preserves zero and usage-only conflicts`() {
        PostgresFixture.open().use { pg ->
            val accounts = BillingLedgerTest.Accounts(pg)
            val history = pg.requestHistory()
            val at = accounts.accepted
            fun request(api: String = "chat/completions", id: String = GatewayRequestId.create(at)): String {
                history.store(listOf(pg.mapper.createObjectNode().put("service","gateway").put("event","gateway_request_finished")
                    .put("requestId",id).put("attemptId","last").put("timestamp",at.toString()).put("api",api)))
                return id
            }
            fun start(id: String, endpoint: String) = pg.mapper.createObjectNode().put("schemaVersion",2)
                .put("event","attempt_started").put("service","protocol").put("requestId",id).put("attemptId","last")
                .put("timestamp",at.toString()).put("publicModel",accounts.customer).put("providerId","provider")
                .put("endpointId",endpoint).put("api","openai-chat")
            val retry = request(id = "legacy-double-attempt")
            val zero = request()
            val countUnknown = request()
            val startConflict = request()
            val partial = request()
            val noOutcome = request()
            val conflict = request()
            val unused = request()
            val metered = request()
            val usageConflict = request()
            val records = listOf(accounts.finish(retry,"first","A",3,4,2),accounts.finish(retry,"last","B",5,6,1),
                accounts.outcome(retry,"last").put("attemptCount",2),
                start(zero,"A"),accounts.finish(zero,"last","A",0,0,0).put("api","openai-chat")
                    .put("reason","done").put("channelCompleted",true).put("httpStatus",200),
                accounts.outcome(zero,"last").put("attemptCount",1).put("dispatched",true)
                    .put("api","openai-chat").put("httpStatus",200).put("signal","onComplete"),
                accounts.finish(countUnknown,"last","A",1,1,1),accounts.outcome(countUnknown,"last"),
                accounts.finish(startConflict,"last","A",1,1,1).put("api","openai-chat"),
                accounts.outcome(startConflict,"last").put("attemptCount",1),
                accounts.finish(partial,"last","A",2,3,4),accounts.outcome(partial,"last").put("attemptCount",2),
                accounts.finish(noOutcome,"last","A",1,1,1),
                accounts.finish(conflict,"last","A",1,1,1),accounts.outcome(conflict,"last").put("attemptCount",1),
                accounts.outcome(unused,"last","undelivered").put("dispatched",false),
                accounts.finish(metered,"last","A",2,2,2),accounts.outcome(metered,"last"),
                accounts.finish(usageConflict,"last","A",2,2,2),accounts.outcome(usageConflict,"last").put("attemptCount",1))
            assertTrue(accounts.events.acceptBatch(records))
            assertTrue(accounts.events.accept(accounts.finish(conflict,"last","A",1,1,7)))
            assertTrue(accounts.events.accept(start(startConflict,"B")))
            assertTrue(pg.db.queryForObject("SELECT outcome_fact='{}'::jsonb AND sale_amount>=0 FROM billing_request WHERE request_id=?",
                Boolean::class.java,zero)!!)
            pg.db.update("UPDATE report_model_request SET usage_tokens=19,usage_expected=1 WHERE request_id=?",metered)
            pg.db.update("UPDATE report_model_request SET usage_expected=-2 WHERE request_id=?",usageConflict)
            val page = history.page(1,25,at.minusSeconds(1),at.plusSeconds(1),emptyMap())
            assertEquals(mapOf(retry to 21L,zero to 0L,countUnknown to -1L,startConflict to -1L,partial to -1L,noOutcome to -1L,conflict to -1L,
                unused to 0L,metered to 19L,usageConflict to -1L),page.items.associate { it["requestId"] to it["usageTokens"] })
            assertTrue(page.items.none { it.containsKey("lookup_usage") })
            assertEquals(-1L,pg.db.queryForObject("SELECT usage_tokens FROM report_model_request WHERE request_id=?",Long::class.java,retry))
        }
    }

    @Test fun `native final token receipts never substitute calls or partial and conflicting counters`() {
        PostgresFixture.open().use { pg ->
            val history = pg.requestHistory()
            val receiver = pg.billingEvents()
            val at = Instant.now()
            fun row(api: String, usage: String, final: Boolean = true, replayConflict: Boolean = false): String {
                val id = GatewayRequestId.create(at)
                val attempt = UUID.randomUUID().toString()
                val finish = pg.mapper.createObjectNode().put("schemaVersion",2).put("event","inference_upstream_result")
                    .put("service","protocol").put("timestamp",at.toString()).put("requestId",id).put("attemptId",attempt)
                    .put("operation","create").put("endpointId","upstream").put("api",api).put("usageFinal",final)
                finish.set("usage",pg.mapper.readTree(usage))
                assertTrue(receiver.accept(finish))
                if (replayConflict) {
                    val other = finish.deepCopy()
                    other.set("usage",pg.mapper.readTree("""{"reported":{"total_tokens":3}}"""))
                    assertTrue(receiver.accept(other))
                }
                history.store(listOf(finish.deepCopy().put("service","gateway").put("event","gateway_request_finished")))
                return id
            }
            val valid = row("openai-embeddings","""{"calls":1,"reported":{"prompt_tokens":7,"total_tokens":7}}""")
            val conflict = row("openai-embeddings","""{"reported":{"total_tokens":1}}""",replayConflict=true)
            val incomplete = row("openai-embeddings","""{"reported":{"prompt_tokens":9}}""",false)
            val disagreement = row("openai-embeddings","""{"reported":{"prompt_tokens":7,"total_tokens":8}}""")
            val malformed = row("openai-embeddings","""{"reported":{"total_tokens":"7"}}""")
            val badCache = row("openai-embeddings","""{"reported":{"prompt_tokens":2,"prompt_tokens_details":{"cached_tokens":8}}}""")
            val chars = row("openai-audio-speech","""{"input_characters":99}""")
            val page = history.page(1,10,at.minusSeconds(1),at.plusSeconds(1),emptyMap())
            assertEquals(mapOf(valid to 7L,conflict to -1L,incomplete to -1L,disagreement to -1L,malformed to -1L,badCache to -1L,chars to -1L),
                page.items.associate { it["requestId"] to it["usageTokens"] })
        }
    }
}
