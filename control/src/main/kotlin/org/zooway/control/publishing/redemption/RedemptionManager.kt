package org.zooway.control.publishing.redemption

import org.zooway.common.id.UuidV7
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.requireFinancialWrites
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.publishing.IssueCodes
import java.math.BigDecimal
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

internal typealias ApplyRedemption = (team: UUID, id: UUID, funding: WalletFunding) -> Unit

@Component
internal class RedemptionManager(
    private val tx: TransactionTemplate,
    private val wallets: WalletRepo,
    private val audit: OperatorAuditRepo,
) {
    private val random = SecureRandom()

    fun issue(input: IssueCodes, issued: (Array<UUID>) -> List<Map<String, Any?>>): List<Map<String, Any?>> {
        requireFinancialWrites()
        val prefix = input.prefix.trim().uppercase()
        if (prefix.length !in 1..32 || prefix.any { it !in 'A'..'Z' && it !in '0'..'9' && it != '-' }) badInput("Invalid code prefix")
        val amount = input.amount.stripTrailingZeros()
        if (amount.signum() <= 0 || amount.scale() > 36 || amount.precision().toLong() - amount.scale() > 30) badInput("Invalid code amount")
        if (input.count !in 1..50 || input.expireDays < 0 || input.currency.length != 3 || input.currency.any { it !in 'A'..'Z' }) {
            badInput("Invalid currency, batch size or validity period")
        }
        val label = label(input.label, 200)
        val end = Instant.now().plus(input.expireDays.toLong(), ChronoUnit.DAYS)
        if (end.atZone(ZoneOffset.UTC).year > 9999) badInput("Expiration is outside the supported calendar range")
        val expires = if (input.expireDays == 0) Timestamp(0) else Timestamp.from(end)
        return tx.execute {
            val ids = List(input.count) { UuidV7.create() }
            val args = ids.map { id ->
                val suffix = HexFormat.of().withUpperCase().formatHex(ByteArray(16).also(random::nextBytes))
                arrayOf<Any?>(id, "$prefix-$suffix", label, amount, input.currency, expires)
            }
            wallets.issueRedemptionCodes(args)
            audit.auditChange("redemption.codes_issued", "redemption_batch", ids.first(), summary = mapOf(
                "codeIds" to ids, "currency" to input.currency, "amount" to amount.toPlainString(), "count" to ids.size))
            issued(ids.toTypedArray())
        }
    }

    @Transactional
    fun revoke(code: String, exists: (String) -> Boolean) {
        val key = label(code, 80).uppercase()
        val id = wallets.revokeRedemptionCode(key)
        if (id != null) {
            audit.auditChange("redemption.code_revoked", "redemption", id)
            return
        }
        if (!exists(key)) missing()
        conflict("This code has already been redeemed")
    }

    fun redeem(user: UUID, team: UUID, key: String, requireMember: (UUID, UUID) -> Unit,
               redeemed: (String, UUID) -> Map<String, Any?>?, credit: ApplyRedemption): Map<String, Any?> =
        tx.execute {
            requireMember(user, team)
            requireFinancialWrites()
            // Concurrent Control replicas compete in this conditional UPDATE. The wallet entry and recipient receipts
            // share this transaction, so a rollback leaves the code available and a lost HTTP reply can be replayed.
            val credited = wallets.redeemCode(team, user, key)
            if (credited == null) {
                return@execute redeemed(key, team) ?: conflict("Redemption code is unavailable")
            }
            val amount = credited["amount"] as BigDecimal
            val currency = credited["currency"] as String
            val id = credited["id"] as UUID
            credit(team, id, WalletFunding(currency, amount, credited["label"] as String))
            audit.auditChange("redemption.redeemed", "redemption", id, team, user, mapOf("currency" to currency))
            credited - "id"
        }
}
