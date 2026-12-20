package org.zooway.control.billing.reports

import org.zooway.control.http.validationMessage
import org.zooway.control.billing.SupplierStatement
import org.zooway.control.http.badInput
import org.zooway.control.pricing.*
import java.math.BigDecimal
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader

private val imageUnits = setOf("inputImages","outputImages")
private val audioUnits = setOf("audioInputTokens","cachedAudioInputTokens","audioOutputTokens")
private val supportedUnits = imageUnits + audioUnits + "videoSeconds"

internal fun validateSupplierUnits(units: Map<String,BigDecimal>) {
    for ((name, value) in units) {
        if (name !in supportedUnits || value.signum()<0 || value.precision().toLong()-value.scale()>38 ||
            (name != "videoSeconds" && value.stripTrailingZeros().scale() > 0))
            badInput(validationMessage("field.supplierUnit", name))
    }
    val audio = units["audioInputTokens"]
    if (audio != null && (units["cachedAudioInputTokens"] ?: BigDecimal.ZERO)>audio) badInput("Cached audio exceeds input audio")
}

internal data class SupplierUnit(val supplier: BigDecimal, val observed: BigDecimal, val delta: BigDecimal?,
                                 val items: Long, val pendingItems: Long, val status: String)
internal data class NativeComparison(val units: Map<String,SupplierUnit>, val additionalUsage: Long, val additionalPending: Long)

private class Total {
    var items = 0L
    var pending = 0L
    var sum: BigDecimal = BigDecimal.ZERO

    fun add(value: BigDecimal?) {
        items++
        if (value == null) pending++ else sum += value
    }

    fun compare(supplier: BigDecimal): SupplierUnit {
        val observed = sum.takeIf { items>0 && pending==0L }
        val delta = observed?.minus(supplier)
        val status = when {
            items==0L -> "no_records"
            delta==null -> "pending"
            delta.signum()!=0 -> "mismatch"
            else -> "matched"
        }
        return SupplierUnit(supplier,observed ?: BigDecimal.ONE.negate(),delta,items,pending,status)
    }
}

private fun applies(unit: String, kind: String, api: String?): Boolean = when {
    kind=="realtime_response_usage" -> unit in audioUnits
    kind=="inference_upstream_result" -> when (api) {
        "openai-audio-transcriptions","openai-audio-translations" -> unit in setOf("audioInputTokens","cachedAudioInputTokens")
        "openai-audio-speech" -> unit=="audioOutputTokens"
        else -> false
    }
    kind!="media_upstream_result" -> false
    api==null -> unit in imageUnits || unit=="videoSeconds"
    api in prepaidImageApis -> unit in imageUnits
    api in setOf("dashscope-video","ark-video") -> unit=="videoSeconds"
    else -> false
}

private fun observations(units: Set<String>, api: String?, event: JsonNode): Map<String,BigDecimal?> {
    val usage = event.get("usage")?.takeIf { it.isObject } ?: return emptyMap()
    if (!event.path("usageFinal").asBoolean(false) || usage.path("_invalidMetering").asBoolean(false)) return emptyMap()
    if (units.any { it in audioUnits }) return try {
        val counts = if (api?.startsWith("openai-audio-")==true) usage.section("reported") else usage
        counts?.let(::audioObservations).orEmpty()
    } catch (_: NativeUsageIssue) { emptyMap() }
    return units.associateWith { unit -> mediaCount(unit,api,event,usage) }
}

private fun mediaCount(unit: String, api: String?, event: JsonNode, usage: JsonNode): BigDecimal? = try {
    when (unit) {
        "inputImages" -> usage.count(if (api=="ark-images") "input_images" else "input_image_count")
        "outputImages" -> {
            val count = if (api=="ark-images") usage.count("generated_images") else agree(usage.count("output_image_count"),usage.count("image_count"),"images")
            agree(count,event.count("resultCount"),"returned_image_count")
            count
        }
        "videoSeconds" -> billableVideoSeconds(usage)
        else -> null
    }
} catch (_: NativeUsageIssue) { null }

internal fun compareSupplierUnits(db: JdbcTemplate, checked: String, args: Array<out Any?>, statement: SupplierStatement, reader: ObjectReader): NativeComparison {
    val totals = statement.nativeUsage.mapValues { Total() }
    var additionalUsage = 0L
    var additionalPending = 0L
    if (totals.isNotEmpty()) {
        val sql = """$checked SELECT n.event_kind,coalesce(n.payload->>'api',n.origin->>'api',n.delivery->>'api') api,
            jsonb_build_object('usage',n.payload->'usage','usageFinal',n.payload->'usageFinal','resultCount',n.payload->'resultCount') payload,
            NOT time_unknown AND n.evidence_rank>=2 AND n.conflict_payload='{}'::jsonb AS final,missing_usage,missing_price
            FROM checked c JOIN billing_native_usage n ON n.billing_id=c.request_id AND n.billing_id=c.attempt_id AND NOT n.deleted
            WHERE c.purchase_status<>'not_billable' OR n.conflict_payload<>'{}'::jsonb"""
        db.query({ conn -> conn.prepareStatement(sql).apply {
            fetchSize = 256
            args.forEachIndexed { index, value -> setObject(index+1,value) }
        } }, RowCallbackHandler { row ->
            val api = row.getString("api")
            val kind = row.getString("event_kind")
            val applicable = totals.filterKeys { applies(it,kind,api) }
            if (applicable.isEmpty()) return@RowCallbackHandler
            val values = if (row.getBoolean("final")) observations(applicable.keys,api,reader.readTree(row.getString("payload"))) else emptyMap()
            var missing = false
            for ((unit,total) in applicable) {
                val count = values[unit]
                total.add(count)
                if (count==null) missing = true
            }
            if (missing && !row.getBoolean("missing_usage")) {
                additionalUsage++
                if (statement.amount==null || !row.getBoolean("missing_price")) additionalPending++
            }
        })
    }
    return NativeComparison(totals.mapValues { (key,total) -> total.compare(statement.nativeUsage.getValue(key)) },additionalUsage,additionalPending)
}
