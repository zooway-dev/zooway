package org.zooway.control.observability.elastic

import org.zooway.control.observability.sha256
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.config.DeploymentTime
import org.zooway.control.observability.unavailable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat

/** The physical index uses the request's start day. An event or an archive receipt may arrive days later. */
internal class ElasticSearchTargets(private val indices: ElasticIndices) {
    fun window(family: String, from: Instant, to: Instant?, field: String = "timestamp", legacy: Boolean = true,
               indexFilter: Map<String,Any>? = null): String {
        val base = "${indices.prefix}-$family"
        val names = sortedSetOf<String>()
        if (to != null && from < to) {
            val first = if (family == "customer-rates") from.atOffset(ZoneOffset.MIN).toLocalDate()
                else from.atZone(DeploymentTime.zone).toLocalDate()
            val end = to.minusNanos(1)
            val last = if (family == "customer-rates") end.atOffset(ZoneOffset.MAX).toLocalDate()
                else end.atZone(DeploymentTime.zone).toLocalDate()
            first.datesUntil(last.plusDays(1)).forEach { names += "$base-$it" }
        }
        if (family != "customer-rates" || to == null) {
            // ES can reject an old shard from its indexed date bounds. Include every shard it cannot
            // rule out, including a prior request day holding today's late receipt; no bodies are fetched.
            val query = indexFilter ?: coveringDates(field,from,to)
            names += possibleIndices(family, field, query)
        }
        if (legacy) names += base
        return names.ifEmpty { setOf(indices.name(family, from)) }.joinToString(",")
    }

    fun requests(family: String, ids: Collection<String>, legacy: Boolean = true): String {
        val base = "${indices.prefix}-$family"
        val names = sortedSetOf<String>()
        val older = mutableListOf<String>()
        for (id in ids.distinct()) {
            val time = GatewayRequestId.createdAt(id)
            if (time == null) older += id else {
                // A deployment can change its zone after writing. A UUIDv7 instant can cover at most three local dates.
                val first = time.atOffset(ZoneOffset.MIN).toLocalDate()
                val last = time.atOffset(ZoneOffset.MAX).toLocalDate()
                first.datesUntil(last.plusDays(1)).forEach { names += "$base-$it" }
            }
        }
        if (older.isNotEmpty()) {
            // Opaque pre-v7 requests use the write path's persisted first-seen date. The old fixed index
            // or a daily index created before that registry may still contain an exact-ID match.
            val hashes = older.associateBy { HexFormat.of().formatHex(sha256(it.toByteArray())) }
            val stripes = hashes.keys.groupBy { "day-${it.take(2)}" }
            val docs = stripes.map { (id, keys) -> mapOf("_id" to id, "_source" to keys.map { "days.$it.date" }) }
            val lookup = indices.http.json("POST", "/${indices.state}/_mget", mapOf("docs" to docs), allowMissing = true)
            if (!lookup.isMissingNode && (lookup.path("docs").size() != docs.size || lookup.path("docs").any {
                    it.has("error") && it.path("error").path("type").asString() != "index_not_found_exception"
                })) throw unavailable()
            val missing = hashes.toMutableMap()
            for (doc in lookup.path("docs")) {
                val days = doc.path("_source").path("days")
                for (hash in days.propertyNames()) {
                    val date = LocalDate.parse(days.path(hash).path("date").asString())
                    names += "$base-$date"
                    missing.remove(hash)
                }
            }
            if (missing.isNotEmpty()) names += possibleIndices(family,"requestId",mapOf("terms" to mapOf("requestId" to missing.values)))
        }
        if (legacy) names += base
        if (names.isEmpty()) names += indices.name(family,Instant.EPOCH)
        return names.joinToString(",")
    }

    /** A legacy millisecond date field truncates an ISO nanosecond before comparing it.
     * Both half-open bounds must round up when searching that mapping. */
    fun dates(target: String, field: String, from: Instant, to: Instant?): Map<String,Any> {
        val exact = dateBounds(field,from,to)
        if (from.nano % 1_000_000 == 0 && (to == null || to.nano % 1_000_000 == 0)) return exact
        val caps = indices.http.json("GET","/$target/_field_caps?fields=$field&ignore_unavailable=true&allow_no_indices=true")
        if (caps.path("failures").size()!=0) throw unavailable()
        val types = caps.path("fields").path(field)
        if (!types.has("date")) return exact
        val rounded = dateBounds(field,ceilMs(from),to?.let(::ceilMs))
        if (!types.has("date_nanos")) return rounded
        val millis = types.path("date").path("indices").toList().map { it.asString() }
        if (millis.isEmpty()) throw unavailable()
        val old = mapOf("terms" to mapOf("_index" to millis))
        return mapOf("bool" to mapOf("minimum_should_match" to 1,"should" to listOf(
            mapOf("bool" to mapOf("filter" to listOf(old,rounded))),
            mapOf("bool" to mapOf("must_not" to old,"filter" to exact)))))
    }

    fun coveringDates(field: String, from: Instant, to: Instant?) =
        dateBounds(field,from.truncatedTo(ChronoUnit.MILLIS),to?.let(::ceilMs))

    private fun dateBounds(field: String, from: Instant, to: Instant?): Map<String,Any> {
        // Event dates are date_nanos; ES rejects an out-of-domain bound even on a shard with no matching events.
        if (from > LAST_NANOSECOND || to != null && to <= Instant.EPOCH) return mapOf("match_none" to emptyMap<String,Any>())
        val bounds = mutableMapOf("gte" to maxOf(Instant.EPOCH,from).toString())
        if (to != null && to <= LAST_NANOSECOND) bounds["lt"] = to.toString()
        return mapOf("range" to mapOf(field to bounds))
    }

    private fun ceilMs(time: Instant): Instant {
        val remainder = time.nano % 1_000_000
        return if (remainder == 0) time else time.plusNanos((1_000_000 - remainder).toLong())
    }

    private fun possibleIndices(family: String, field: String, query: Map<String,Any>): List<String> {
        val pattern = indices.pattern(family, false)
        val result = indices.http.json("POST", "/$pattern/_field_caps?fields=$field&ignore_unavailable=true&allow_no_indices=true",
            mapOf("index_filter" to query))
        if (!result.path("indices").isArray || result.path("failures").size() != 0) throw unavailable()
        return result.path("indices").toList().map { it.asString() }
    }

    private companion object {
        val LAST_NANOSECOND: Instant = Instant.ofEpochSecond(Long.MAX_VALUE / 1_000_000_000, Long.MAX_VALUE % 1_000_000_000)
    }
}
