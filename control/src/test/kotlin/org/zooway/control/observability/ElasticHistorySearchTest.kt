package org.zooway.control.observability

import org.zooway.control.observability.elastic.finishedRoutes
import org.zooway.control.observability.inference.model.frame
import org.zooway.common.observability.GatewayRequestId
import org.zooway.common.observability.evidence.OutboundRequestDelta
import org.zooway.control.PostgresFixture
import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.ControlProblem
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.archiveHeaders
import org.zooway.control.observability.elastic.elasticBodyBytes
import org.zooway.control.observability.elastic.frameAnchors
import org.zooway.control.observability.elastic.frameParts
import org.zooway.control.observability.elastic.matchingRequests
import org.zooway.control.observability.elastic.setElasticBody
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_EVENTS
import org.zooway.control.observability.inference.model.MAX_SEARCH_REQUESTS
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper

internal class ElasticHistorySearchTest {
    private val prefix = "history-search-" + UUID.randomUUID().toString()
    private val mapper = JsonMapper.shared()
    private val env = MockEnvironment().withProperty("control.elasticsearch.url",System.getenv("CONTROL_TEST_ELASTICSEARCH_URL") ?: "http://127.0.0.1:9200")
    private val http = ObservationHttpClient(env,mapper,"elasticsearch","ApiKey")
    private val logs = ElasticLogs(http,mapper,prefix,keywordSearch=true)
    private val from = Instant.parse("2026-11-01T08:00:00Z") // First occurrence of 01:00 in Los Angeles
    private val until = from.plusSeconds(3600)               // Second occurrence of 01:00
    private val indexDay = from.minusSeconds(8 * 86400)
    private val request = GatewayRequestId.create(indexDay)

    private fun frame(i: Long, text: String, at: Instant) = mapper.createObjectNode()
        .put("requestId",request).put("attemptId","a").put("event","sse_chunk").put("eventIndex",i)
        .put("piece",0).put("storedBytes",text.toByteArray().size).put("complete",true)
        .put("timestamp",at.toString()).put("occurredMicros",at.epochMicros()).apply { setElasticBody(text.toByteArray(),true) }

    @Test fun `admin archive team filter applies before Elasticsearch limit and search after`() {
        assumeTrue(!System.getenv("CONTROL_TEST_ELASTICSEARCH_URL").isNullOrBlank(), "requires a dedicated Elasticsearch URL")
        val team = UUID.randomUUID()
        val other = UUID.randomUUID()
        val index = logs.indices.name("archive", from)
        logs.indices.prepare()
        try {
            val ids = listOf(other, team, other, team).mapIndexed { i, owner ->
                val id = UUID.randomUUID()
                val at = from.plusSeconds(i.toLong())
                val record = mapOf("event" to "archive_manifest", "service" to "gateway", "kind" to "media_request",
                    "archiveId" to id.toString(), "teamId" to owner.toString(), "userId" to UUID.randomUUID().toString(),
                    "keyId" to UUID.randomUUID().toString(), "api" to "images", "requestId" to GatewayRequestId.create(at),
                    "attemptId" to "a", "timestamp" to at.toString(), "archivedAt" to at.toString(), "occurredMicros" to at.epochMicros())
                http.json("PUT", "/$index/_doc/$id", record)
                id
            }
            http.json("POST", "/$index/_refresh")
            fun page(after: ObservationCursor?) = logs.archiveHeaders(null, null, null, null, after, 1, from, teamId = team)
            val first = page(null).single().header
            assertEquals(ids[1], first.id)
            val last = page(first.position()).single().header
            assertEquals(ids[3], last.id)
            assertTrue(page(last.position()).isEmpty())
        } finally {
            clean(setOf(index))
        }
    }

    @Test fun `date targets include late writes and phrase hits belong to the matching frame`() {
        assumeTrue(!System.getenv("CONTROL_TEST_ELASTICSEARCH_URL").isNullOrBlank(), "requires a dedicated Elasticsearch URL")
        println("Real Elasticsearch history search fixture: $prefix")
        val ids = mutableSetOf<String>()
        logs.indices.prepare()
        val active = logs.indices.name("inference",indexDay)
        ids += active
        logs.storeBodies(mapOf("0" to frame(0,"earlier phrase only",from.minusNanos(1000)),
            "1" to frame(1,"混合 Gateway 连接超时",from), "2" to frame(2,"outside marker",until)))
        val unused = logs.indices.name("inference",indexDay.minusSeconds(86400))
        ids += unused
        http.json("PUT","/$unused/_doc/unrelated?refresh=true",mapOf("timestamp" to indexDay.toString()))
        assertEquals(setOf(request), logs.matchingRequests("合 gateway 连",from,until).toSet())
        assertEquals(setOf(request), logs.matchingRequests("混",from,from.plusNanos(1)).toSet())
        assertTrue(logs.matchingRequests("混",from.plusNanos(1),until).isEmpty())
        assertTrue(logs.matchingRequests("earlier phrase",from,until).isEmpty())
        assertTrue(logs.matchingRequests("outside marker",from,until).isEmpty())
        http.json("PUT","/$active/_doc/ordinary?refresh=true",mapOf("timestamp" to from.toString()))
        val selected = logs.targets.window("inference",from,until).split(",")
        assertTrue(active in selected)
        assertFalse(unused in selected)
        assertTrue("$prefix-inference" in selected)
        assertEquals("01:00",from.atZone(ZoneId.of("America/Los_Angeles")).toLocalTime().toString())
        assertEquals("01:00",until.atZone(ZoneId.of("America/Los_Angeles")).toLocalTime().toString())

        val oldFixed = "$prefix-audit"
        ids += oldFixed
        http.json("PUT","/$oldFixed",mapOf("mappings" to mapOf("properties" to mapOf("timestamp" to mapOf("type" to "date")))))
        http.json("PUT","/$oldFixed/_doc/fixed?refresh=true",mapOf("timestamp" to from.toString()))
        val late = logs.indices.name("audit",indexDay)
        ids += late
        http.json("PUT","/$late/_doc/late?refresh=true",mapOf("timestamp" to from.plusNanos(1).toString()))
        val audits = logs.targets.window("audit",from,from.plusNanos(1)).also { assertTrue(late in it) }
        fun count(a: Instant, b: Instant): Long {
            val q = logs.targets.dates(audits,"timestamp",a,b)
            return logs.indices.search(audits,mapOf("size" to 0,"query" to q)).path("hits").path("total").path("value").asLong()
        }
        assertEquals(1L,count(from,from.plusNanos(1)))
        assertEquals(1L,count(from.plusNanos(1),from.plusNanos(2)))
        assertEquals(2L,count(from,from.plusNanos(2)))
        val archiveOld = logs.indices.name("inference",indexDay.minusSeconds(2*86400))
        ids += archiveOld
        http.json("PUT","/$archiveOld/_doc/late-original?refresh=true",mapOf("archivedAt" to from.toString(),"timestamp" to indexDay.toString()))
        assertTrue(archiveOld in logs.targets.window("inference",from,until,"archivedAt").split(","))
        assertFalse(unused in logs.targets.window("inference",from,until,"archivedAt").split(","))
        val traffic = logs.indices.name("requests",indexDay)
        ids += traffic
        http.json("PUT","/$traffic/_doc/late-finish?refresh=true",mapOf("timestamp" to from.toString()))
        assertTrue(traffic in logs.targets.window("requests",from,until).split(","))
        val audit = logs.indices.name("audit", indexDay)
        ids += audit
        http.json("PUT", "/$audit/_doc/finished-route?refresh=true", mapOf("timestamp" to from.toString(),
            "requestId" to request, "service" to "gateway", "event" to "gateway_request_finished",
            "httpMethod" to "GET", "requestPath" to "/v1/files/{id}", "endpointId" to "private"))
        val route = logs.finishedRoutes(listOf(request), from).single()
        assertEquals(mapOf("httpMethod" to "GET", "requestPath" to "/v1/files/{id}"), route.httpRoute())
        assertFalse(route.has("endpointId"))
        assertTrue(logs.finishedRoutes(listOf(request), until).isEmpty())
        val rates = logs.targets.window("customer-rates",from,until,"windowStart").split(",")
        assertTrue(rates.size <= 4 && rates.none { '*' in it })
        assertTrue(logs.indices.name("customer-rates",from) in rates)

        val fixed = "$prefix-inference"
        ids += fixed
        val oldFields = mapOf("timestamp" to "date","event" to "keyword","attemptId" to "keyword","requestId" to "keyword",
            "eventIndex" to "long","piece" to "long","logText" to "wildcard")
        http.json("PUT","/$fixed",mapOf("mappings" to mapOf("properties" to oldFields.mapValues { mapOf("type" to it.value) })))
        val legacyRequest = GatewayRequestId.create(indexDay)
        val legacy = mapOf("timestamp" to from.toString(),"event" to "chat_requesting","attemptId" to "a","eventIndex" to 0,
            "piece" to 0, "complete" to true,"requestId" to legacyRequest,"logText" to "原样详情")
        http.json("PUT","/$fixed/_doc/original?refresh=true",legacy)
        assertEquals(setOf(legacyRequest),logs.matchingRequests("原样详情",from,until).toSet())
        val anchor = logs.frameAnchors(legacyRequest,from,null,10,null).single()
        assertEquals(from.epochMicros(),anchor.micros)
        val raw = logs.frameParts(legacyRequest,listOf(anchor.frame()),true,from).single().body
        assertEquals("原样详情",raw.toString(Charsets.UTF_8))
        assertTrue(logs.frameAnchors(legacyRequest,from,anchor,10,null).isEmpty())
        assertTrue(logs.matchingRequests("远期空窗口",Instant.parse("2399-01-01T00:00:00Z"),Instant.parse("2399-01-02T00:00:00Z")).isEmpty())

        val popular = logs.indices.name("inference",from)
        ids += popular
        writePopular(popular,from)
        val rejected = assertThrows(ControlProblem::class.java) { logs.matchingRequests("frequent search",from,until) }
        assertEquals("INFERENCE_SEARCH_TOO_BROAD",rejected.body.properties?.get("code"))
        assertEquals(setOf("popular-25"),logs.matchingRequests("frequent search",from,until,setOf("popular-25")).toSet())
        assertTrue(logs.matchingRequests("frequent search",from,until,emptySet()).isEmpty())
        clean(ids)
    }

    @Test fun `team or key scopes restrict popular terms and old body budgets before matching`() {
        assumeTrue(!System.getenv("CONTROL_TEST_ELASTICSEARCH_URL").isNullOrBlank())
        PostgresFixture.open().retainingOnFailure { pg ->
            println("Real PostgreSQL and Elasticsearch scoped keyword fixture: $prefix")
            val at = Instant.now().minusSeconds(15)
            val to = at.plusSeconds(2)
            val history = InferenceRetention(Duration.ofDays(3), keywordSearch = true)
            pg.partitions(history).requests(LocalDate.ofInstant(at,ZoneOffset.UTC))
            pg.partitions(history).inference(at)
            val archive = ExternalObservability(env.withProperty("control.elasticsearch.index-prefix",prefix),pg.mapper,history)
            val directory = RequestHistoryFixture(pg.db,history,pg.tx,archive)
            val team = UUID.randomUUID().toString()
            val key = UUID.randomUUID().toString()
            pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,team_id,key_id,finished)
                SELECT 'popular-'||n,?,'a',?,'chat',CASE WHEN n=333 THEN ? ELSE 'other-team' END,
                CASE WHEN n=333 THEN ? ELSE 'other-key' END,true FROM generate_series(0,?) n""",
                at.epochSecond/10,Timestamp.from(at),team,key,MAX_SEARCH_REQUESTS)
            // These incomplete PG rows belong to a different team. Its backlog cannot consume this team's recovery allowance.
            pg.db.update("""INSERT INTO report_inference_piece(request_id,attempt_id,event_name,event_index,piece,occurred_at,stored_bytes,complete)
                SELECT 'popular-'||n,'old','sse_chunk',0,0,?,0,false FROM generate_series(0,?) n""",Timestamp.from(at),LEGACY_SEARCH_EVENTS)
            logs.indices.prepare()
            val index = logs.indices.name("inference",at)
            writePopular(index,at)
            val old = buildString {
                for (n in 0..LEGACY_SEARCH_EVENTS) {
                    append("{\"index\":{}}\n")
                    append(mapper.writeValueAsString(mapOf("requestId" to "popular-$n","attemptId" to "old","event" to "sse_chunk",
                        "timestamp" to at.toString(),"eventIndex" to 0,"piece" to 0,"utf8" to "older","storedBytes" to 5))).append('\n')
                    append("{\"index\":{}}\n")
                    val first = at.minusSeconds(2).epochMicros()
                    val last = to.plusSeconds(1).epochMicros()
                    append(mapper.writeValueAsString(mapOf("requestId" to "popular-$n","event" to "sse_chunk","sseBlock" to true,
                        "bodyPhraseReady" to true,"timestamp" to to.plusSeconds(1).toString(),"occurredMicros" to first,
                        "lastMicros" to last,"frames" to listOf(mapOf("t" to first,"logText" to "boundary phrase"),
                            mapOf("t" to last,"logText" to "outside"))))).append('\n')
                }
            }
            assertFalse(http.call("POST","/$index/_bulk?refresh=true",old.toByteArray(),"application/x-ndjson").path("errors").asBoolean())
            fun search(filters: Map<String,String>, word: String = "frequent search") = directory.page(1,10,at.minusSeconds(1),to,filters + ("keyword" to word))
            assertThrows(ControlProblem::class.java) { search(emptyMap()) }
            for (filter in listOf(mapOf("teamId" to team),mapOf("keyId" to key))) {
                val result = search(filter)
                assertEquals(1L,result.total)
                assertEquals("popular-333",result.items.single()["requestId"])
                assertEquals(0L,search(filter,"boundary phrase").total)
            }
            assertEquals(0L,search(mapOf("teamId" to "empty-team")).total)
            clean(setOf(index))
        }
    }

    @Test fun `new outbound deltas use phrase postings while old whole-envelope entries are verified against their source`() {
        assumeTrue(!System.getenv("CONTROL_TEST_ELASTICSEARCH_URL").isNullOrBlank())
        PostgresFixture.open().retainingOnFailure { pg ->
            val at = Instant.now().minusSeconds(10)
            val history = InferenceRetention(Duration.ofDays(3), keywordSearch = true)
            pg.partitions(history).requests(LocalDate.ofInstant(at,ZoneOffset.UTC))
            pg.partitions(history).inference(at)
            val external = ExternalObservability(env.withProperty("control.elasticsearch.index-prefix",prefix),pg.mapper,history)
            val records = inferenceRecords(pg.db,pg.mapper,history,pg.tx,external)
            val directory = RequestHistoryFixture(pg.db,history,pg.tx,external)
            val ids = List(LEGACY_SEARCH_EVENTS + 2) { GatewayRequestId.create(at) }
            val old = GatewayRequestId.create(at)
            pg.db.batchUpdate("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,finished)
                VALUES (?,?,'a',?,'chat',true)""", (ids + old).map { arrayOf<Any>(it,at.epochSecond/10,Timestamp.from(at)) })

            fun event(request: String, attempt: String, kind: String, raw: ByteArray, time: Instant = at) =
                mapper.createObjectNode().put("schemaVersion",2).put("service",if (kind=="chat_requesting") "gateway" else "protocol")
                    .put("requestId",request).put("attemptId",attempt).put("event",kind).put("piece",0).put("eventIndex",0)
                    .put("timestamp",time.toString()).put("complete",true).put("body",Base64.getEncoder().encodeToString(raw))
            val source = mapper.createObjectNode().put("model","public").put("prompt","长文本".repeat(1024)).put("removedonly",7)
            fun delta(model: String): ByteArray {
                val sent = source.deepCopy().put("model",model).put("controlmetadata",BigDecimal("1.20000000000000000011"))
                sent.remove("removedonly")
                return requireNotNull(OutboundRequestDelta.encode(mapper,"privateorigin",model,source,sent,mapper.writeValueAsBytes(sent)))
            }
            val patch = delta("newwire")
            val cross = """{"sourceAttemptId":"privateorigin","outboundModel":"crosswire","refs":[{"to":["novalue"],"from":["pathonly"]}],
                "template":{"novalue":null,"somekey":["系统 指令",false,0.1234500,1.00e-15]},"inboundProtocol":"inboundnative","outboundProtocol":"targetnative"}""".toByteArray()
            val root = """{"outboundModel":"rootwire","inboundProtocol":"rootincoming","outboundProtocol":"rootoutgoing",
                "template":null,"refs":[{"to":[],"from":["rootpathonly"]}]}""".toByteArray()
            val oldPatch = delta("legacyvendor")
            val sourceTime = at.minusSeconds(2) // Search inside the selected window, restore using this earlier source.
            logs.indices.prepare()
            records.store(ids.map { event(it,"a","send_to_provider_delta",patch) } + listOf(
                event(ids.first(),"cross","send_to_provider_delta",cross),
                event(ids.first(),"root","send_to_provider_delta",root),
                event(old,"privateorigin","chat_requesting",mapper.writeValueAsBytes(source),sourceTime)),logs)
            val index = logs.indices.name("inference",at)
            val stale = event(old,"a","send_to_provider_delta",oldPatch)
                .put("logText",oldPatch.toString(Charsets.UTF_8)).put("bodyPhraseReady",true).put("storedBytes",oldPatch.size)
            stale.remove("body")
            http.json("PUT","/$index/_doc/old-delta?refresh=true",stale)
            http.json("POST","/$index/_refresh")

            fun hits(word: String) = directory.page(1,5,at.minusSeconds(1),at.plusSeconds(1),mapOf("keyword" to word)).total
            assertEquals(ids.size.toLong(),hits("newwire"))
            assertEquals(ids.size.toLong()+1,hits("1.20000000000000000011"))
            assertEquals(1L,hits("系统 指令"))
            assertEquals(1L,hits("targetnative"))
            assertEquals(1L,hits("rootoutgoing"))
            assertEquals(1L,hits("legacyvendor"))
            val stored = http.json("POST","/$index/_search",mapOf("query" to mapOf("term" to mapOf("attemptId" to "cross"))))
                .path("hits").path("hits").single().path("_source")
            assertArrayEquals(cross,stored.elasticBodyBytes())
            assertEquals(listOf("crosswire","inboundnative","targetnative","系统 指令","false","0.1234500","1.00e-15"),
                stored.path("logText").toList().map { it.asString() })
            // No result here must not spend the 128-event legacy allowance on new deltas.
            for (word in listOf("sourceAttemptId","privateorigin","sha256","removed","removedonly","refs","pathonly","rootpathonly","novalue","1.20000000000000000012"))
                assertEquals(0L,hits(word),word)
            clean(setOf(index))
        }
    }

    private fun writePopular(popular: String, at: Instant) {
        for (group in (0..MAX_SEARCH_REQUESTS).chunked(256)) {
            val lines = buildString {
                for (n in group) {
                    append("{\"index\":{}}\n")
                    append(mapper.writeValueAsString(mapOf("requestId" to "popular-$n", "event" to "chat_requesting",
                        "timestamp" to at.toString(),"bodyPhraseReady" to true,"logText" to "frequent search"))).append('\n')
                }
            }
            assertFalse(http.call("POST","/$popular/_bulk",lines.toByteArray(),"application/x-ndjson").path("errors").asBoolean())
        }
        http.json("POST","/$popular/_refresh")
    }

    private fun clean(ids: Set<String>) {
        for (index in ids + logs.indices.state) http.call("DELETE","/$index",null,allowMissing=true)
        for (family in logs.indices.families + "state") http.call("DELETE","/_index_template/$prefix-$family",null,allowMissing=true)
        for (resource in listOf("_component_template/$prefix-collector-common","_component_template/$prefix-collector-keyword",
            "_ingest/pipeline/$prefix-observation-clock","_scripts/$prefix-legacy-day","_scripts/$prefix-sse-block"))
            http.call("DELETE","/$resource",null,allowMissing=true)
    }
}
