package org.zooway.control.billing.ledger

import java.math.BigDecimal

private val derived = setOf("baseRates","unitRatesBeforeDiscount","payableRates","cardId","cardEffectiveAt",
    "lines","baseAmount","amountBeforeDiscount","discountAmount")

/** At booking time retain the exact chosen version and measured quantities, including combined audio buckets. */
internal fun bookedQuote(detail: Map<String,Any?>): Map<String,Any?> {
    if ("baseRates" !in detail) return detail
    val stored = (detail - derived).toMutableMap()
    val purchase = detail["purchaseBasis"] as? Map<*,*>
    if (purchase != null) stored["purchaseBasis"] = purchase.filterKeys { it !in setOf("rates","cardId","cardEffectiveAt") }
    val lines = detail["lines"] as? Map<*,*> ?: return stored
    val quantities = mutableMapOf<String,Any>()
    val combined = mutableMapOf<String,List<*>>()
    for ((name, value) in lines) {
        val unit = name as String
        val line = value as Map<*,*>
        quantities[unit] = requireNotNull(line["tokens"] ?: line["quantity"])
        val keys = line["rateKeys"] as? List<*>
        if (keys != null && keys != listOf(unit)) combined[unit] = keys
    }
    stored["quantities"] = quantities
    if (combined.isNotEmpty()) stored["combinedRates"] = combined
    return stored
}

/** These three priced buckets have a one-to-one counterpart on the delivered attempt. Special tariffs keep their own quantities. */
internal fun bookedChatQuote(detail: Map<String,Any?>): Map<String,Any?> {
    val full = bookedQuote(detail)
    val quantities = full["quantities"] as? Map<*,*> ?: return full
    if (full["unit"] != "PER_MILLION_TOKENS" || quantities.keys != setOf("cacheHit","cacheMiss","output")) return full
    return (full - setOf("unit","endpointId","publicModel","quantities")).toMutableMap().apply {
        put("tokenRow",true)
        for (field in listOf("multiplier","appliedDiscount")) {
            if (get(field) == BigDecimal.ONE) remove(field)
        }
        if (containsKey("policyVersion")) {
            for (field in listOf("groupId","matchedTag","teamTermsVersion")) if (get(field) == null) remove(field)
            if (containsKey("endpointPriceAt") && get("endpointPriceAt") == get("acceptedAt")) put("endpointPriceAt", true)
        }
    }
}
