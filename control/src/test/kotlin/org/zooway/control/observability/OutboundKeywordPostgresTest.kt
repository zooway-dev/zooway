package org.zooway.control.observability

import org.zooway.common.observability.evidence.OutboundRequestDelta
import org.zooway.control.PostgresFixture
import org.zooway.control.http.ControlProblem
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

internal class OutboundKeywordPostgresTest {
    @Test fun `large prompts reconstructed from verified changes have no legacy ES candidate cap`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val from = Instant.now().minusSeconds(60)
            val at = from.plusSeconds(1)
            pg.partitions().inference(at)
            val history = pg.requestHistory(Duration.ofDays(3),keywordSearch=true)
            val source = pg.mapper.createObjectNode().put("model","public").put("prompt","运营工单".repeat(1024))
            val original = pg.mapper.writeValueAsBytes(source)
            val sent = source.deepCopy().put("model","provider-real-endpoint")
            val delta = requireNotNull(OutboundRequestDelta.encode(pg.mapper,"a","provider-real-endpoint",source,sent,pg.mapper.writeValueAsBytes(sent)))
            val corrupt = pg.mapper.readTree(delta) as ObjectNode
            corrupt.put("sha256","1".repeat(64))
            fun finish(first: Int, last: Int) {
                pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,
                    http_status,duration_ms,finished) SELECT 'local-outbound-'||n,?,'a',?,'chat',200,50,true
                    FROM generate_series(?,?) n""",at.epochSecond/10,Timestamp.from(at),first,last)
            }
            fun save(kind: String, start: Int, end: Int, time: Instant, raw: ByteArray) {
                pg.db.update("""INSERT INTO report_inference_piece(request_id,attempt_id,event_name,event_index,piece,
                    occurred_at,body,stored_bytes,complete) SELECT 'local-outbound-'||n,'a',?,0,0,?,?,?,true
                    FROM generate_series(?,?) n""",kind,Timestamp.from(time),raw,raw.size,start,end)
            }
            // All source prompts were captured just before the selected window. The provider emitted its changes inside it.
            finish(1,150)
            save("chat_requesting",1,150,from.minusMillis(1),original)
            save("send_to_provider_delta",1,149,at,delta)
            save("send_to_provider_delta",150,150,at,pg.mapper.writeValueAsBytes(corrupt))
            val start = System.nanoTime()
            val good = history.page(1,10,from,at.plusSeconds(1),mapOf("keyword" to "provider-real-endpoint"))
            println("150 local outbound changes, 12 KiB prompts: ${(System.nanoTime()-start)/1_000_000} ms")
            assertEquals(149L,good.total)
            assertEquals(10,good.items.size)
            assertEquals(0L,history.page(1,10,from,at.plusSeconds(1),mapOf("keyword" to "sourceAttemptId")).total)
            finish(151,4100)
            save("chat_requesting",151,4100,at,original)
            save("send_to_provider_delta",151,4100,at,delta)
            val broad = assertThrows(ControlProblem::class.java) {
                history.page(1,10,from,at.plusSeconds(1),mapOf("keyword" to "provider-real-endpoint"))
            }
            assertEquals("INFERENCE_SEARCH_TOO_BROAD",broad.body.properties?.get("code"))
            // Native PG matches can remain fully in SQL; a common word keeps its exact count.
            assertEquals(4100L,history.page(1,10,from.minusSeconds(1),at.plusSeconds(1),mapOf("keyword" to "运营工单")).total)
        }
    }
}
