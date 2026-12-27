package org.zooway.control.billing.ledger

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.WalletReservation
import org.zooway.control.pricing.mediaLimitJson
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The caller holds the billing_request row until both the final bill and the wallet mutation commit. */
internal data class WalletHold(val request: String, val team: UUID, val currency: String, val model: String?, val api: String?,
                               val endpoints: List<String>, val acceptedAt: Instant?, val amount: BigDecimal, val maxInput: Long?,
                               val maxOutput: Long?, val state: String, val reason: String?, val mediaLimits: MediaPrepaidLimits?,
                               val nativeBillingId: String?, val walletBacked: Boolean, val keyId: UUID?,val tokensOnly: Boolean,
                               val salePosted: Boolean, val leaseQuoteAt: Instant? = null, val week: java.time.LocalDate,
                               val catalogRevision: Long? = null)

internal fun ResultSet.readHold(request: String): WalletHold {
    val r = this
    return WalletHold(request, r.getObject("hold_team_id", UUID::class.java), r.getString("currency"), r.getString("hold_public_model").ifEmpty { null }, r.getString("hold_api").ifEmpty { null },
        (r.getArray("hold_endpoints").array as Array<*>).map { it as String }, r.getTimestamp("hold_accepted_at").toInstant().takeUnless { it == Instant.EPOCH }, r.getBigDecimal("hold_amount"),
        r.getLong("hold_max_input_tokens").takeIf { it >= 0 }, r.getLong("hold_max_output_tokens").takeIf { it >= 0 },
        r.getString("hold_state"), r.getString("hold_reason").ifEmpty { null }, r.getString("hold_media_limits").takeUnless { it == "{}" }?.let { mediaLimitJson.readValue(it, MediaPrepaidLimits::class.java) },
        r.getString("hold_native_billing_id").ifEmpty { null },r.getBoolean("hold_wallet_backed"),r.getObject("hold_key_id", UUID::class.java).takeUnless { it == UUID(0, 0) },r.getBoolean("hold_tokens_only"),r.getBoolean("sale_posted"),r.getTimestamp("lease_quote_at")?.toInstant(),r.getObject("ledger_week", java.time.LocalDate::class.java),
        r.getLong("hold_catalog_revision").takeIf { it >= 0 })
}

internal data class FileQuote(val file: String, val endpoint: String, val window: Long, val inputPrice: BigDecimal,
                             val outputPrice: BigDecimal, val grant: WalletReservation.Grant)

/** Parameter is the original job identity. custom_hash is the uploaded line's immutable custom_id digest. */
internal const val BATCH_LINE_ID_SQL = "'batch-'||encode(sha256(convert_to(?::text||':'||custom_hash,'UTF8')),'hex')"

internal data class HoldRelease(val request: String, val reason: String, val week: LocalDate? = null)

/** One wave contains at most one decision per original hold. Flush before the next fact for the same request. */
internal class ReceiptHoldChanges {
    val reviews = mutableListOf<List<Any?>>()
    val releases = mutableListOf<HoldRelease>()
}
