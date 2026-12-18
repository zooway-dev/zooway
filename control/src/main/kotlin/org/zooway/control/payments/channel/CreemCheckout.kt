package org.zooway.control.payments.channel

import java.math.BigDecimal
import java.util.UUID
import tools.jackson.databind.JsonNode

internal fun creemModeMatches(mode: String?, testMode: Boolean): Boolean =
    if (testMode) mode == "test" || mode == "sandbox" else mode == "prod"

internal fun creemId(value: String, prefix: String): Boolean =
    value.length in (prefix.length+1)..160 && value.startsWith(prefix) &&
        value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

private fun JsonNode.creemText(field: String): String? = path(field).takeIf { it.isString }?.stringValue()

internal fun creemProductId(product: JsonNode): String? = if (product.isString) product.stringValue() else product.creemText("id")

private fun JsonNode.minor(field: String): Long {
    val amount = path(field)
    if (!amount.isIntegralNumber || !amount.canConvertToLong() || amount.longValue() < 0) invalidNotify()
    return amount.longValue()
}

internal fun creemReceipt(checkout: JsonNode, id: UUID, revision: ChannelVersion, allowTest: Boolean): PaymentReceipt {
    val settings = revision.settings
    val order = checkout.path("order")
    val product = checkout.path("product")
    val sessionId = checkout.creemText("id").orEmpty()
    val trade = order.creemText("id").orEmpty()
    val productId = creemProductId(product).orEmpty()
    if (!creemModeMatches(checkout.creemText("mode"),settings.testMode) || settings.testMode && !allowTest) invalidNotify()
    if (listOf(order,product).any { it.has("mode") && !creemModeMatches(it.creemText("mode"),settings.testMode) }) invalidNotify()
    if (!creemId(sessionId,"ch_") || !creemId(trade,"ord_") || !creemId(productId,"prod_")) invalidNotify()
    if (checkout.creemText("status") != "completed" || order.creemText("status") != "paid" || order.creemText("type") != "onetime")
        invalidNotify()
    if (checkout.has("object") && checkout.creemText("object") != "checkout") invalidNotify()
    if (order.has("product") && creemProductId(order.path("product")) != productId) invalidNotify()
    if (product.has("billing_type") && product.creemText("billing_type") != "onetime") invalidNotify()
    val metadata = checkout.path("metadata")
    if (metadata.has("order_id") && metadata.creemText("order_id") != id.toString()) invalidNotify()
    val currency = order.creemText("currency")?.uppercase() ?: invalidNotify()
    val gross = order.minor("amount_paid")
    val tax = if (order.has("tax_amount")) order.minor("tax_amount") else 0L
    // Creem's amount_paid includes sales tax. A wallet receives only the agreed principal.
    val principal = if (tax > 0) order.minor("sub_total") else gross
    if (principal <= 0 || gross - tax != principal) invalidNotify()
    val net = BigDecimal.valueOf(principal,PaymentAmounts.scale(currency))
    return PaymentReceipt(id,revision.version,currency,net,trade,"paid",productId,sessionId,gross,tax)
}
