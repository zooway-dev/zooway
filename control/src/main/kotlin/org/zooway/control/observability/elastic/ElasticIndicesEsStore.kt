package org.zooway.control.observability.elastic

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.ElasticShardSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.sha256
import org.zooway.control.observability.textValue
import org.zooway.control.observability.unavailable
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/** One template and calendar for Control and the collector that can start while Control is offline. */
internal class ElasticIndices(val http: ObservationHttpClient, private val mapper: ObjectMapper, val prefix: String, retention: Duration,
                             private val keywordSearch: Boolean = true, private val analyzer: String = "standard",
                             private val shards: ElasticShardSettings = ElasticShardSettings()) {
    init { require(prefix.length in 1..80 && prefix.first() in 'a'..'z' &&
        prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) { "Invalid Elasticsearch index prefix" } }
    init {
        require(analyzer.length in 1..64 && analyzer.first() in 'a'..'z' &&
            analyzer.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }) {
            "Invalid CONTROL_ELASTICSEARCH_TEXT_ANALYZER (expected a lowercase analyzer name)"
        }
    }

    val families = shards.families
    val state = "$prefix-state"
    val progress = ElasticShardProgress(http, mapper, state)
    val auditBacklog = ConcurrentHashMap.newKeySet<String>()
    private val log = LoggerFactory.getLogger(javaClass)
    private val legacyDays = maxOf(32, retention.toDays() + 2)
    @Volatile private var initialized = false
    @Volatile private var stateReady = false

    private fun text(name: String) = requireNotNull(javaClass.getResourceAsStream("/org/zooway/control/$name"))
        .bufferedReader().use { it.readText().replace("zooway", prefix).replace("__TEXT_ANALYZER__", analyzer) }
    private fun resource(name: String) = mapper.readTree(text("$name.json"))

    // Retention and rate checkpoints can run while a body index is unavailable for writes or mapping changes.
    fun prepareState() {
        if (stateReady) return
        http.json("PUT", "/$state", mapOf("settings" to shards.forIndex("state"), "mappings" to mapOf("dynamic" to false)))
        stateReady = true
    }

    fun prepare() {
        if (initialized) return
        http.json("PUT", "/_ingest/pipeline/$prefix-observation-clock", resource("collector-pipeline"))
        http.json("PUT", "/_scripts/$prefix-legacy-day", resource("collector-legacy-day"))
        http.json("PUT", "/_scripts/$prefix-sse-block",
            mapOf("script" to mapOf("lang" to "painless", "source" to text("collector-sse-block.painless"))))
        val keyword = if (keywordSearch) resource("collector-keyword") else mapper.createObjectNode()
        http.json("PUT", "/_component_template/$prefix-collector-keyword", mapOf("template" to mapOf("mappings" to keyword)))
        http.json("PUT", "/_component_template/$prefix-collector-common", resource("collector-template"))
        for (family in families + "state") {
            val components = mutableListOf("$prefix-collector-common")
            if (family == "inference") components.add("$prefix-collector-keyword")
            val pattern = if (family == "state") state else "$prefix-$family-*"
            http.json("PUT", "/_index_template/$prefix-$family", mapOf("index_patterns" to listOf(pattern),
                "priority" to 210, "composed_of" to components, "template" to mapOf("settings" to shards.forIndex(family))))
        }
        val daily = "/${pattern("inference")}/_mapping?allow_no_indices=true&ignore_unavailable=true"
        val fields = resource("collector-template").path("template").path("mappings").path("properties")
        http.json("PUT", "/${pattern("audit")}/_mapping?allow_no_indices=true&ignore_unavailable=true",
            mapOf("properties" to mapOf("controlPushed" to fields.path("controlPushed"))))
        val additions = listOf("sseBlock","scanBody","bodyPhraseReady","deltaValuesIndexed","lastMicros","frameCount").associateWith { fields.path(it) }
        http.json("PUT", daily, mapOf("properties" to additions))
        if (keywordSearch) prepareExistingKeywords(keyword)
        prepareState()
        initialized = true
    }

    // A field type and its analyzer are immutable on ES. New writes in an existing wildcard index
    // use an indexed text subfield. Fresh daily indices use only text. Both expose the same search alias.
    private fun prepareExistingKeywords(keyword: JsonNode) {
        val maps = http.call("GET", "/${pattern("inference")}/_mapping/field/logText,bodyPhrase?allow_no_indices=true&ignore_unavailable=true",
            null, allowMissing = true)
        if (maps.isMissingNode) return
        val pending = maps.properties().filter { (_, row) -> !row.path("mappings").has("bodyPhrase") }
        val groups = pending.groupBy { (_, row) -> row.path("mappings").path("logText").path("mapping").path("logText").path("type").asString("") }
        for ((type, rows) in groups) {
            val names = rows.joinToString(",") { it.key }
            val fields = if (type == "wildcard") resource("collector-keyword-legacy") else keyword
            http.json("PUT", "/$names/_mapping?allow_no_indices=true&ignore_unavailable=true", fields)
        }
    }

    fun name(family: String, time: Instant) = "$prefix-$family-${time.atZone(DeploymentTime.zone).toLocalDate()}"

    fun identity(fields: List<Any?>) = HexFormat.of().formatHex(sha256(mapper.writeValueAsBytes(fields)))

    // Parsers validate timestamp, but older IDs route by startedAt, and an archive may supply only capturedAt.
    fun validateAlternateTime(event: JsonNode) {
        if (!event.hasNonNull("startedAt") && !event.hasNonNull("capturedAt")) return
        if (event.textValue("requestId")?.let(GatewayRequestId::createdAt) == null) legacyEventDay(event)
    }

    private fun legacyEventDay(event: JsonNode): LocalDate {
        val time = event.textValue("startedAt") ?: event.textValue("timestamp") ?: invalidReport("Missing ES index time")
        return try { Instant.parse(time).atZone(DeploymentTime.zone).toLocalDate() }
        catch (_: DateTimeException) { invalidReport("Invalid ES index time") }
    }

    fun eventIndex(family: String, event: JsonNode, legacyDates: MutableMap<String,String>): String {
        val request = event.textValue("requestId")
        request?.let(GatewayRequestId::createdAt)?.let { return name(family, it) }
        val day = legacyEventDay(event)
        if (request == null) return "$prefix-$family-$day"
        val date = legacyDates.getOrPut(request) { legacyDate(request, day) }
        return "$prefix-$family-$date"
    }

    private fun legacyDate(request: String, day: LocalDate): String {
        prepare()
        val key = HexFormat.of().formatHex(sha256(request.toByteArray()))
        val today = LocalDate.now(DeploymentTime.zone).toEpochDay()
        val params = mapOf("key" to key,"day" to day.toString(),
            "today" to today,"until" to today + legacyDays)
        val body = mapOf("scripted_upsert" to true, "script" to mapOf("id" to "$prefix-legacy-day","params" to params),
            "upsert" to mapOf("days" to emptyMap<String,Any>(), "swept" to today))
        val path = "/$state/_update/day-${key.take(2)}?retry_on_conflict=16&_source_includes=days.$key"
        val saved = http.json("POST", path, body).path("get").path("_source").path("days").path(key).path("date")
        if (!saved.isString) throw unavailable()
        return LocalDate.parse(saved.asString()).toString()
    }

    fun pattern(family: String, includeLegacy: Boolean = true): String {
        require(family in families)
        val base = "$prefix-$family"
        return if (includeLegacy) "$base-*,$base" else "$base-*"
    }

    // Earlier fixed indices store a PG locator or a pending collector line. Their unindexed/text archiveId
    // cannot be sorted across shards. These originals are served by the locator/migrator, not as a second manifest.
    private fun fixedFields(names: String): JsonNode {
        val caps = http.call("GET", "/$prefix-inference/_field_caps?fields=$names", null, allowMissing = true)
        if (caps.path("failures").size() != 0) throw unavailable()
        return caps.path("fields")
    }

    fun fixedArchiveMapped(): Boolean {
        val fields = fixedFields("archiveId,occurredMicros")
        return fields.path("archiveId").has("keyword") && fields.path("occurredMicros").has("long")
    }

    fun fixedFramesMapped() = fixedFields("attemptId").path("attemptId").has("keyword")

    fun search(index: String, query: Map<String, Any?>, extra: String = ""): JsonNode {
        val result = http.json("POST", "/$index/_search?ignore_unavailable=true&allow_no_indices=true&allow_partial_search_results=false$extra", query)
        if (result.path("timed_out").asBoolean() || result.path("_shards").path("failed").asInt() != 0) throw unavailable()
        return result
    }

    private fun retained(index: String, family: String, cutoff: Instant, migratePendingBodies: Boolean): Boolean {
        val field = when (family) {
            "customer-rates" -> "windowStart"
            "requests" -> "seenAt"
            else -> "timestamp"
        }
        fun since(field: String) = mapOf("range" to mapOf(field to mapOf("gte" to cutoff.toString())))
        fun exists(query: Map<String, Any>) = !search(index, mapOf("size" to 1, "_source" to false,
            "track_total_hits" to false, "query" to query)).path("hits").path("hits").isEmpty
        if (family !in setOf("archive","inference")) return exists(since(field))
        if (index == "$prefix-inference")
            return exists(since("timestamp")) || exists(since("archivedAt")) ||
                (migratePendingBodies && !progress.caughtUp(index, ElasticShardProgress.PENDING_BODIES)) ||
                (fixedArchiveMapped() && hasLaterArchiveCopy(index, cutoff))
        val normal = mapOf("bool" to mapOf("filter" to since("timestamp"), "must_not" to
            mapOf("terms" to mapOf("event" to listOf("archive_manifest", "archive_piece")))))
        val manifest = mapOf("bool" to mapOf("filter" to listOf(mapOf("term" to mapOf("event" to "archive_manifest")), since("archivedAt"))))
        if (exists(mapOf("bool" to mapOf("should" to listOf(normal, manifest), "minimum_should_match" to 1)))) return true
        return hasUnconfirmedArchive(index, cutoff) || (family == "inference" && hasLaterArchiveCopy(index, cutoff))
    }

    // If an original was replayed into the new family, its older manifest still defines expiry. Keep that
    // small piece of history until the new copy itself expires, so retiring a mixed index cannot revive an expired file.
    private fun hasLaterArchiveCopy(index: String, cutoff: Instant): Boolean {
        val headers = mapOf("term" to mapOf("event" to "archive_manifest"))
        val groups = mutableMapOf<String,Any>("size" to 128, "sources" to
            listOf(mapOf("archive" to mapOf("terms" to mapOf("field" to "archiveId")))))
        val query = mapOf("size" to 0, "query" to headers, "aggs" to mapOf("headers" to mapOf("composite" to groups)))
        while (true) {
            val page = search(index, query).path("aggregations").path("headers")
            val ids = page.path("buckets").toList().map { it.path("key").path("archive").asString() }
            if (ids.isEmpty()) return false
            val recent = listOf(headers, mapOf("terms" to mapOf("archiveId" to ids)),
                mapOf("range" to mapOf("archivedAt" to mapOf("gte" to cutoff.toString()))))
            val copies = search(pattern("archive", false), mapOf("size" to 1, "_source" to false,
                "track_total_hits" to false, "query" to mapOf("bool" to mapOf("filter" to recent))))
            if (!copies.path("hits").path("hits").isEmpty) return true
            groups["after"] = page.get("after_key") ?: return false
        }
    }

    /** A bulk can succeed on the shard containing a piece while its manifest is still retrying on another shard. */
    private fun hasUnconfirmedArchive(index: String, cutoff: Instant): Boolean {
        val groups = mutableMapOf<String, Any>("size" to 128, "sources" to
            listOf(mapOf("archive" to mapOf("terms" to mapOf("field" to "archiveId")))))
        val filters = listOf(mapOf("term" to mapOf("event" to "archive_piece")),
            mapOf("range" to mapOf("archivedAt" to mapOf("gte" to cutoff.toString()))))
        val q = mapOf("size" to 0, "track_total_hits" to false, "query" to mapOf("bool" to mapOf("filter" to filters)),
            "aggs" to mapOf("archives" to mapOf("composite" to groups)))
        while (true) {
            val page = search(index, q).path("aggregations").path("archives")
            val ids = page.path("buckets").toList().map { identity(listOf("manifest", it.path("key").path("archive").asString())) }
            if (ids.isEmpty()) return false
            val headers = http.json("POST", "/$index/_mget?_source=archivedAt", mapOf("ids" to ids)).path("docs")
            if (headers.size() != ids.size || headers.any { it.has("error") }) throw unavailable()
            if (headers.any { !it.path("found").asBoolean() || !Instant.parse(it.path("_source").path("archivedAt").asString()).isBefore(cutoff) }) return true
            val next = page.get("after_key") ?: return false
            groups["after"] = next
        }
    }

    private fun blocked(code: String, index: String, detail: String) =
        ControlProblem(HttpStatus.CONFLICT, code, "day", "$index: $detail")

    fun holdsOriginals(index: String): Boolean = !search(index, mapOf("size" to 1, "_source" to false,
        "track_total_hits" to false, "query" to mapOf("terms" to mapOf("event" to listOf("archive_manifest", "archive_piece")))))
        .path("hits").path("hits").isEmpty

    // The original daily collector and Control used the same IDs. An unmarked historical event therefore
    // follows the collector checkpoint, even after switching to push. New Control uploads have their own acknowledgement.
    fun unprojectedAuditFilter() = mapOf("bool" to mapOf("filter" to mapOf("terms" to mapOf("event" to
        listOf("gateway_request_finished", "gateway_route_selected", "upstream_attempt_finished"))),
        "must_not" to mapOf("term" to mapOf("controlPushed" to true))))

    fun hasCollectorAudit(index: String) = !search(index, mapOf("size" to 1, "_source" to false,
        "track_total_hits" to false, "query" to unprojectedAuditFilter())).path("hits").path("hits").isEmpty

    fun expire(family: String, cutoff: Instant, migratePendingBodies: Boolean = true, checkAudit: Boolean = false) {
        val base = "$prefix-$family"
        val resolved = http.call("GET", "/${pattern(family)}/_settings/index.uuid?ignore_unavailable=true&allow_no_indices=true",
            null, allowMissing = true)
        val first = cutoff.atZone(DeploymentTime.zone).toLocalDate()
        val names = resolved.propertyNames().toList()
        // A Control can die after a manual cleanup blocks yesterday. Recover its block on this pass,
        // even while yesterday is still inside the ordinary retention period.
        if (names.isNotEmpty()) {
            val docs = http.json("POST", "/$state/_mget", mapOf("ids" to names.map { "retiring-$it" })).path("docs")
            if (docs.size() != names.size || docs.any { it.has("error") }) throw unavailable()
            for ((i, name) in names.withIndex()) {
                val doc = docs[i]
                if (doc.path("found").asBoolean()) recoverBlock(name, doc.path("_source").path("uuid").asString(""))
            }
        }
        for (index in names) {
            if (index != base) {
                if (!index.startsWith("$base-")) continue
                val suffix = index.removePrefix("$base-")
                val day = runCatching { LocalDate.parse(suffix) }.getOrNull() ?: continue
                if (suffix != day.toString() || day >= first) continue
            }
            if (!retained(index, family, cutoff, migratePendingBodies))
                retire(index, family, cutoff, checkAudit, manual = false, migratePendingBodies = migratePendingBodies)
        }
    }

    /** Caller owns the shared PostgreSQL cleanup lock. A new index of the same name belongs to a later upload. */
    fun retire(index: String, family: String, cutoff: Instant, checkAudit: Boolean, manual: Boolean,
               migratePendingBodies: Boolean = true): Long? {
        val marker = "/$state/_doc/retiring-$index"
        val prior = http.call("GET", marker, null, allowMissing = true)
        if (prior.path("found").asBoolean()) recoverBlock(index, prior.path("_source").path("uuid").asString(""))
        val settings = indexSettings(index)
        val uuid = settings.path("index.uuid").asString("")
        if (uuid.isEmpty()) return null
        if (settings.path("index.blocks.write").asBoolean()) {
            if (manual) throw blocked("STORAGE_INDEX_BLOCKED", index, "another operator owns the write block")
            return null
        }
        http.json("PUT", marker, mapOf("index" to index, "uuid" to uuid))
        var removed = false
        var offsets = emptyList<String>()
        try {
            val block = http.call("PUT", "/$index/_block/write", null, allowMissing = true)
            if (block.isMissingNode) return null
            if (!block.path("acknowledged").asBoolean() || !block.path("shards_acknowledged").asBoolean()) throw unavailable()
            val refresh = http.json("POST", "/$index/_refresh")
            if (refresh.path("_shards").path("failed").asInt() != 0) throw unavailable()
            if (manual && family == "inference" && holdsOriginals(index))
                throw blocked("STORAGE_LEGACY_MIXED_INDEX", index, "legacy index also contains media or file originals")
            if (family == "audit" && (checkAudit || hasCollectorAudit(index)) && !progress.caughtUp(index, ElasticShardProgress.AUDIT)) {
                if (!checkAudit) auditBacklog.add(index)
                if (manual) throw blocked("STORAGE_AUDIT_PENDING", index, "Control has not confirmed all primary shards for this day")
                return null
            }
            if (retained(index, family, cutoff, migratePendingBodies)) {
                if (manual) throw blocked("STORAGE_DAY_ACTIVE", index, "this day still contains newer events or archive receipts")
                return null
            }
            offsets = when {
                family == "audit" -> projectionOffsets(index, ElasticShardProgress.AUDIT)
                index == "$prefix-inference" -> projectionOffsets(index, ElasticShardProgress.PENDING_BODIES)
                else -> emptyList()
            }
            val bytes = if (manual) storeBytes(index) else 0L
            if (!http.json("DELETE", "/$index").path("acknowledged").asBoolean()) throw unavailable()
            removed = true
            return bytes
        } finally {
            if (!removed) recoverBlock(index, uuid)
            else try {
                // Deletion was acknowledged. Report the released index even if a UUID-specific cursor is offline.
                for (id in offsets) http.call("DELETE", "/$state/_doc/$id", null, allowMissing = true)
                http.call("DELETE", marker, null, allowMissing = true)
            } catch (e: org.springframework.web.server.ResponseStatusException) {
                log.warn("Retired index {} ({}) but could not remove its old projection metadata", index, uuid, e)
            }
        }
    }

    private fun indexSettings(index: String) = http.call("GET", "/$index/_settings/index.uuid,index.blocks.write?flat_settings=true",
        null, allowMissing = true).path(index).path("settings")

    private fun storeBytes(index: String): Long {
        val stats = http.json("GET", "/$index/_stats/store")
        return stats.path("indices").path(index).path("total").path("store").path("size_in_bytes").takeIf {
            stats.path("_shards").path("failed").asInt() == 0 && it.isIntegralNumber
        }?.longValue() ?: throw unavailable()
    }

    private fun recoverBlock(index: String, uuid: String) {
        val settings = indexSettings(index)
        if (settings.path("index.blocks.write").asBoolean() && (uuid.isEmpty() || settings.path("index.uuid").asString() == uuid))
            http.json("PUT", "/$index/_settings", mapOf("index.blocks.write" to false), allowMissing = true)
        http.call("DELETE", "/$state/_doc/retiring-$index", null, allowMissing = true)
    }

    private fun projectionOffsets(index: String, job: String): List<String> {
        val settings = http.json("GET", "/$index/_settings/index.uuid,index.number_of_shards?flat_settings=true")
            .path(index).path("settings")
        val uuid = settings.path("index.uuid").asString()
        return (0 until settings.path("index.number_of_shards").asInt()).map { "$job-$uuid-$it" }
    }
}
