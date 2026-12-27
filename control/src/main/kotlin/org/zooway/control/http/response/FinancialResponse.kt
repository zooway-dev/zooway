package org.zooway.control.http.response

import org.springframework.core.MethodParameter
import org.springframework.core.annotation.Order
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** Portal / Admin read models that expose wallet, tariff or settlement data. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
internal annotation class FinancialResponse

@ControllerAdvice
@Order(1)
internal class FinancialResponseAdvice(mapper: JsonMapper) : ResponseBodyAdvice<Any> {
    // Preserve the accounting scale (in particular invoice.rounded) when projecting typed DTOs and JDBC rows.
    private val json = mapper.rebuild().disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build()

    override fun supports(method: MethodParameter, converter: Class<out HttpMessageConverter<*>>) =
        method.hasMethodAnnotation(FinancialResponse::class.java) || method.containingClass.isAnnotationPresent(FinancialResponse::class.java)

    override fun beforeBodyWrite(body: Any?, method: MethodParameter, type: MediaType, converter: Class<out HttpMessageConverter<*>>,
                                 request: ServerHttpRequest, response: ServerHttpResponse): Any? =
        body?.let { financialDecimals(json.valueToTree(it)) }
}

// Columns with two spellings are exposed by both the JDBC list and the camelCase page API.
private val moneyFields = setOf(
    "amount", "balance", "reserved", "available", "creditLimit", "creditUsed", "budgetLimit", "budgetUsed",
    "sale_amount", "saleAmount", "purchase_amount", "purchaseAmount", "review_amount", "reviewAmount",
    "adjustment", "saleAdjustment", "adjustments", "charges", "exact", "rounded", "baseAmount", "discountAmount",
    "amountBeforeDiscount", "baseRate", "multiplier", "appliedDiscount", "discount", "amountDelta", "knownCost",
    "revenue", "cost", "profit", "grossProfit", "purchaseCost", "cacheSavings", "walletAvailable", "dailyBurn",
    "avgCostPer1k", "overdueAmount", "totalFrozen", "oldestHoldAmount",
)
private val rateObjects = setOf("rates", "baseRates", "payableRates", "listRates", "unitRatesBeforeDiscount", "saleUnitRates")
private val cardColumns = setOf("cache_hit", "cacheHit", "cache_miss", "cacheMiss", "cache_write", "cacheWrite",
    "cache_write_1h", "cacheWrite1h", "output")
private val usageSeconds = setOf("duration", "seconds", "input_seconds", "output_seconds", "total_seconds",
    "input_video_duration", "output_video_duration")
private val comparisonValues = setOf("supplier", "observed", "delta")

private fun ObjectNode.isFinancialField(name: String, parent: String, cardRow: Boolean) = when {
    has("bonusAmount") && name in setOf("bonusAmount","bonusThreshold","maxAmount") -> true
    has("perOrderCap") && has("lifetimeCap") && name in setOf("rate","perOrderCap","lifetimeCap") -> true
    has("archivedNet") && name in setOf("receivable","received","outstanding","archivedNet") -> true
    name in moneyFields -> true
    cardRow && name in cardColumns -> true
    name == "quantity" -> path("unit").asString("") == "PER_SECOND"
    parent == "nativeUsage" -> name == "videoSeconds"
    parent == "videoSeconds" -> name in comparisonValues
    parent == "usage" || parent == "reported" -> name in usageSeconds
    else -> false
}

/** A whole-number price and an integer second have the same wire type as their fractional equivalents. */
internal fun financialDecimals(node: JsonNode, parent: String = "", inRates: Boolean = false): JsonNode {
    if (node.isArray) {
        node.values().forEach { financialDecimals(it, parent, inRates) }
        return node
    }
    if (node !is ObjectNode) return node
    val cardRow = node.has("rates") && (node.has("card_id") || node.has("cardId"))
    for ((name, value) in node.properties()) {
        if (value.isContainer) {
            financialDecimals(value, name, inRates || name in rateObjects)
        } else if (value.isNumber && (inRates || node.isFinancialField(name, parent, cardRow))) {
            node.put(name, value.decimalValue().toPlainString())
        }
    }
    return node
}
