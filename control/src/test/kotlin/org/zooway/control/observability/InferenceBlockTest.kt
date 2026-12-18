package org.zooway.control.observability

import org.zooway.control.PostgresFixture
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.inference.InferenceRecordService
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.inferenceStorageMinute
import org.zooway.control.observability.inference.model.inferenceStorageUntil
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.ingest.ReportReceipt
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class InferenceBlockTest {
    private val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
    private val history = InferenceRetention(Duration.ofDays(3))
    private fun event(pg: PostgresFixture, index: Long, body: String, at: Instant = midnight,
                      attempt: String = "delivered", name: String = "sse_chunk", request: String = "r"): ObjectNode {
        val bytes = Base64.getEncoder().encodeToString(body.toByteArray())
        return pg.mapper.createObjectNode().put("schemaVersion",2).put("service",if (name=="chat_requesting") "gateway" else "protocol")
            .put("requestId",request).put("attemptId",attempt).put("event",name).put("eventIndex",index).put("piece",0)
            .put("complete",true).put("timestamp",at.toString()).put("body",bytes).put("output",bytes)
    }

    private fun receiver(pg: PostgresFixture, data: InferenceRecordService) = reportIngestion(pg.db,pg.tx,pg.mapper,
        traceService(pg.db,pg.mapper), { error("unexpected billing record") }, data, pg.requestHistory(history.retention),
        requestArchives(pg.db,history,pg.tx))

    private fun block(pg: PostgresFixture, events: List<ObjectNode>): ObjectNode {
        val first = events.first()
        val result = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "protocol").put("event", "sse_block")
        for (field in listOf("requestId", "attemptId", "timestamp")) result.set(field,first.get(field))
        val frames = result.putArray("frames")
        for (event in events) {
            val child = frames.addObject()
            for (key in listOf("eventIndex","timestamp","body","output")) child.set(key,event.get(key))
        }
        return result
    }

    private fun send(target: ReportIngestionFacade, source: String, rows: List<ObjectNode>) {
        val bytes = rows.joinToString("\n", postfix="\n").toByteArray()
        assertEquals(ReportReceipt(204,bytes.size.toLong()),target.receive("gateway",source,"inference","a".repeat(64),0,bytes))
    }

    @Test fun `body search uses frame time across minutes and prunes partitions after a timezone change`() {
        val originalZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            PostgresFixture.open().retainingOnFailure { pg ->
                val cut = LocalDate.now(ZoneOffset.UTC).minusDays(1).atTime(16,0).toInstant(ZoneOffset.UTC) // Shanghai midnight
                val before = cut.minusMillis(4)
                val after = cut.plusMillis(4)
                pg.partitions(history).inference(cut)
                val data = inferenceRecords(pg.db,pg.mapper,history,pg.tx)
                data.store(listOf(event(pg,1,"新块时区",before,request="fresh"),event(pg,2,"同分钟",before.plusMillis(1),request="fresh"),
                    event(pg,3,"次日",after,request="fresh")))
                assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM report_inference_piece WHERE request_id='fresh'",Int::class.java))
                data.store(listOf(event(pg,1,"午夜前",before,request="later"),event(pg,2,"午夜后",after,request="later")))
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
                assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_inference_piece WHERE frames<>'[]'",Int::class.java))
                val requests = pg.requestHistory(history.retention, keywordSearch=true)
                for ((request,at) in listOf("fresh" to before,"later" to after)) {
                    pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api)
                        VALUES (?,?,'delivered',?,'chat')""",request,at.epochSecond/10,Timestamp.from(at))
                }
                fun find(word: String, from: Instant, to: Instant) = requests.page(1,10,from,to,mapOf("keyword" to word)).total
                assertEquals(1L,find("新块时区",before,cut))
                assertEquals(1L,find("同分钟",before,cut))
                assertEquals(0L,find("次日",before,cut))
                assertEquals(1L,find("午夜后",cut,after.plusMillis(1)))
                assertEquals(0L,find("午夜前",cut,after.plusMillis(1)))
                val visited = pg.db.queryForList("SELECT DISTINCT tableoid::regclass::text FROM report_inference_piece WHERE occurred_at=?",
                    String::class.java,Timestamp.from(before)).single()!!
                val plan = pg.db.queryForList("""EXPLAIN (COSTS OFF) SELECT id FROM report_inference_frame
                    WHERE storage_at>=? AND storage_at<? AND occurred_at>=? AND occurred_at<?""",String::class.java,
                    Timestamp.from(inferenceStorageMinute(before)),Timestamp.from(inferenceStorageUntil(cut)),Timestamp.from(before),Timestamp.from(cut))
                val leaves = plan.filterNotNull().filter { " on report_inference_d_" in it.lowercase() }
                assertTrue(leaves.isNotEmpty() && leaves.all { visited in it },plan.joinToString("\n"))
            }
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    private fun readPages(load: (String) -> Map<String,Any?>): Pair<List<String>,List<ObjectNode>> {
        val cursors = mutableListOf<String>()
        val events = mutableListOf<ObjectNode>()
        var cursor = "0"
        do {
            val page = load(cursor)
            events += (page["events"] as List<*>).single() as ObjectNode
            cursor = (page["nextCursor"] as String?) ?: break
            assertFalse(cursor in cursors)
            cursors.add(cursor)
        } while (true)
        return cursors to events
    }

    @Test fun `mixed receipts preserve cursors and isolate portal delivery across midnight and replay`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val data = inferenceRecords(pg.db,pg.mapper,history,pg.tx)
            val a = receiver(pg,data)
            val b = receiver(pg,data)
            val past = midnight.minusNanos(1000)
            // An old singleton and cursor remain consumable when a later upload contains blocks.
            val old = pg.db.queryForObject("""INSERT INTO report_inference_piece(request_id,attempt_id,event_name,
                event_index,piece,occurred_at,body,stored_bytes,complete) VALUES ('r','entry','chat_requesting',0,0,?,'{}',2,true)
                RETURNING id""", Long::class.java, java.sql.Timestamp.from(past))!!
            val rows = listOf(
                event(pg,2,"昨二",past), event(pg,1,"重试站",past,"discarded"),
                event(pg,1,"昨一",past),event(pg,0,"供应商密文",past,name="send_to_provider"),
                event(pg,3,"今三"),event(pg,4,"今四"),event(pg,2,"其他请求",request="other"),
                event(pg,2,"重试二",past,"discarded"))
            val wire = listOf(block(pg,listOf(rows[2],rows[0],rows[4],rows[5])),rows[1],rows[3],rows[6],rows[7])
            send(a,"first",wire)
            send(b,"first",wire)
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_batch",Int::class.java))
            assertEquals(wire.size,pg.db.queryForObject("SELECT complete_events FROM report_batch",Int::class.java))
            // A duplicate from another Pod even changes its date. Two overlapping late batches also carry new frames.
            val overlap = listOf(rows[0].deepCopy().put("timestamp",midnight.plusSeconds(2).toString()),event(pg,5,"今五"),event(pg,6,"今六"))
            val gate = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val futures = listOf(a,b).mapIndexed { i,node -> pool.submit(Callable { gate.await(); send(node,"late-$i",overlap) }) }
                futures.forEach { it.get(20,TimeUnit.SECONDS) }
            }
            val sql = pg.db
            assertEquals(11,sql.queryForObject("SELECT count(*) FROM report_inference_frame",Int::class.java))
            assertEquals(4,sql.queryForObject("SELECT count(*) FROM report_inference_piece WHERE frames<>'[]'",Int::class.java))
            assertEquals(2,sql.queryForObject("""SELECT count(DISTINCT tableoid) FROM report_inference_piece
                WHERE request_id='r' AND attempt_id='delivered' AND event_name='sse_chunk'""",Int::class.java))
            val (cursors,admin) = readPages { data.page("r",it,1) }
            assertTrue(cursors.first().startsWith("t1."))
            val legacy = data.page("r",old.toString(),1)["events"] as List<*>
            assertEquals("昨一",(legacy.single() as ObjectNode).path("logText").asString())
            assertEquals(listOf("供应商密文","{}","昨一","重试站","昨二","重试二","今三","今四","今五","今六"),
                admin.map { it.path("logText").asString() })
            assertEquals(past.toString(),admin[1].path("timestamp").asString())
            val team = UUID.randomUUID()
            val user = UUID.randomUUID()
            sql.update("INSERT INTO account_team(id,name) VALUES (?,'owner')",team)
            sql.update("INSERT INTO account_user(id,login,password_hash,show_inference_logs) VALUES (?,'u','test',true)",user)
            sql.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?)",team,user)
            val requests = pg.requestHistory(history.retention, keywordSearch = true)
            requests.store(listOf(pg.mapper.createObjectNode().put("service","gateway").put("event","gateway_request_finished")
                .put("requestId","r").put("attemptId","delivered").put("timestamp",midnight.toString()).put("api","messages")
                .put("keyId",UUID.randomUUID().toString()).put("userId",user.toString()).put("teamId",team.toString())))
            val portal = requests.queries(traceService(sql,pg.mapper),data)
            val (_, own) = readPages { portal.ownRequest(user,team,"r",it,1) }
            assertEquals(listOf("昨一","昨二","今三","今四","今五","今六"),own.drop(1).map { it.path("sseDelta").asString() })
            assertTrue(own.drop(1).all { !it.has("logText") })
            assertEquals(0L,requests.page(1,10,past.minusSeconds(10),midnight.plusSeconds(30),mapOf("keyword" to "昨一昨二")).total)
            assertEquals(1L,requests.page(1,10,past.minusSeconds(10),midnight.plusSeconds(30),mapOf("keyword" to "昨二")).total)
            val otherTeam = UUID.randomUUID()
            val colleague = UUID.randomUUID()
            sql.update("INSERT INTO account_team(id,name) VALUES (?,'other')",otherTeam)
            sql.update("INSERT INTO account_user(id,login,password_hash,show_inference_logs) VALUES (?,'peer','test',true)",colleague)
            sql.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?),(?,?)",otherTeam,user,team,colleague)
            for ((who,which) in listOf(colleague to team,user to otherTeam)) {
                assertEquals(404,assertThrows(ResponseStatusException::class.java) { portal.ownRequest(who,which,"r","0",1) }.statusCode.value())
            }
            sql.update("UPDATE account_user SET show_inference_logs=false WHERE id=?",user)
            assertThrows(ResponseStatusException::class.java) { portal.ownRequest(user,team,"r",old.toString(),1) }
        }
    }

    @Test fun `source block retention counts physical lines and an invalid block advances no cursor`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val records = inferenceRecords(pg.db,pg.mapper,history,pg.tx)
            val reports = receiver(pg,records)
            val past = midnight.minus(history.retention).minusSeconds(60)
            val a = event(pg,1,"expired",past)
            val b = event(pg,2,"visible",midnight)
            send(reports,"mixed",listOf(block(pg,listOf(a,b)),block(pg,listOf(a))))
            assertEquals(2,pg.db.queryForObject("SELECT complete_events FROM report_batch",Int::class.java))
            assertEquals(1,pg.db.queryForObject("SELECT expired_events FROM report_batch",Int::class.java))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_inference_frame",Int::class.java))
            val duplicate = block(pg,listOf(a,a))
            assertEquals(422,assertThrows(ResponseStatusException::class.java) { send(reports,"invalid",listOf(duplicate)) }.statusCode.value())
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_batch",Int::class.java))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_source",Int::class.java))
        }
    }

    @Test fun `answer continuations page across midnight and opaque provider details stay with the operator`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val data = inferenceRecords(pg.db,pg.mapper,history,pg.tx)
            val start = """{"partIndex":0,"parts":[{"type":"text","at":"choices/0/content","value":"前"},{"type":"native","at":"chat","value":{"private_id":"vendor-only"}}],"final":false}"""
            val tail = """{"partIndex":1,"parts":[{"type":"text","at":"choices/0/content","value":"后"}],"usage":{"ratio":0.123456789012345678901},"protocol":"openai-chat","final":true}"""
            val a = event(pg,0,start,midnight.minusMillis(2),name="sse_answer")
            val b = event(pg,1,tail,midnight.plusMillis(2),name="sse_answer")
            val other = event(pg,0,start,midnight,attempt="retry-hidden",name="sse_answer")
            for (entry in listOf(a,b,other)) entry.remove("output")
            data.store(listOf(b,other,a))
            data.store(listOf(a,b))
            val (_,admin) = readPages { data.page("r",it,1) }
            val (_,portal) = readPages { data.page("r",it,1,PortalDelivery("delivered","public")) }
            assertEquals(3,admin.size)
            assertTrue(admin.first().path("logText").asString().contains("vendor-only"))
            assertEquals("0.123456789012345678901", admin.last().at("/payload/usage/ratio").decimalValue().toPlainString())
            assertEquals(listOf("前","后"),portal.map { it.path("sseDelta").asString() })
            assertEquals(listOf(false,true),portal.map { it.at("/payload/final").asBoolean() })
            assertTrue(portal.all { it.path("attemptId").asString() == "delivered" && !it.has("logText") })
            assertTrue(portal.none { it.toString().contains("vendor-only") || it.path("payload").has("usage") })
        }
    }

    @Test fun `large frames stay intact and each receipt seals its own bounded blocks`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val data = inferenceRecords(pg.db,pg.mapper,history,pg.tx)
            val big = "长".repeat(11000)
            val rows = (1L..11).map { event(pg,it,if (it==5L) big else "流".repeat(1100)) }
            data.store(rows.take(3))
            val first = pg.db.queryForObject("SELECT id FROM report_inference_piece",Long::class.java)
            data.store(rows.drop(3))
            assertEquals(3,pg.db.queryForObject("SELECT jsonb_array_length(frames) FROM report_inference_piece WHERE id=?",Int::class.java,first))
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM report_inference_piece WHERE frames<>'[]' AND stored_bytes>32768",Int::class.java))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_inference_piece WHERE frames='[]' AND stored_bytes>32768",Int::class.java))
            val (_,events) = readPages { data.page("r",it,1) }
            assertEquals((1L..11).toList(),events.map { it.path("sseIndex").longValue() })
            assertEquals(big,events[4].path("sseDelta").asString())
            val oversized = event(pg,12,"x".repeat(550000))
            data.store(listOf(oversized,event(pg,13,"after")))
            val cursor = pg.db.queryForObject("SELECT id FROM report_inference_frame WHERE event_index=11",Long::class.java)!!
            val page = data.page("r",cursor.toString(),100)
            assertEquals(1,(page["events"] as List<*>).size)
            assertEquals(13L,(data.page("r",page["nextCursor"] as String,100)["events"] as List<*>)
                .map { (it as ObjectNode).path("sseIndex").longValue() }.single())
        }
    }

    @Test fun `hundreds of small frames page by their event time despite reverse arrival order`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val data = inferenceRecords(pg.db, pg.mapper, history, pg.tx)
            val rows = (1L..400).map { event(pg,it,"x",midnight.plusMillis(it)) }
            data.store(rows.reversed())
            val first = data.page("r","0",256)
            val last = data.page("r",first["nextCursor"] as String,256)
            fun ids(page: Map<String,Any?>) = (page["events"] as List<*>).map { (it as ObjectNode).path("sseIndex").longValue() }
            assertEquals((1L..256).toList(),ids(first))
            assertEquals((257L..400).toList(),ids(last))
            assertNull(last["nextCursor"])
        }
    }
}
