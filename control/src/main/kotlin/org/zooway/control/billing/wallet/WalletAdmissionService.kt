package org.zooway.control.billing.wallet

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.WalletReservation
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.FileQuote
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.unavailablePrepaidPrice
import org.zooway.control.publishing.InboxManager
import org.zooway.control.publishing.InboxQuery
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class WalletAdmissionService(
    private val manager: WalletAdmissionManager,
    private val pricing: PricingQuery,
    private val query: WalletQuery,
    private val ledger: BillingLedgerRepo,
    private val wallets: WalletRepo,
    inbox: InboxManager,
    destinations: InboxQuery,
) : ReservationPrices {
    private val notifyBudget: BudgetNotice = inbox.systemSender(destinations::destination)
    private val deliveryPolicy = pricing::undeliveredPolicy

    fun reserve(input: WalletReservation.Request, preparingNewTask: Boolean = false, realtime: Boolean = false,
                accounting: BillingMode = BillingMode.current) =
        manager.reserve(input, preparingNewTask, realtime, accounting, this, notifyBudget)

    fun releaseUndispatched(team: UUID, request: String) = manager.releaseUndispatched(team, request)
    fun operatorRelease(team: UUID, id: String, explanation: String) = manager.operatorRelease(team, id, explanation)

    fun rejectMediaWallet(request: UUID, ambiguous: Boolean) =
        rejectMediaWallet(ledger, wallets, request, ambiguous, deliveryPolicy)

    override fun videoLimit(input: WalletReservation.Request) =
        pricing.mediaBounds(input.publicModel(), input.api(), input.endpointIds().single()).first

    override fun chat(input: WalletReservation.Request, accepted: Instant, output: Long?, bytes: Long?, search: Boolean) =
        pricing.prepaidChatQuote(input.teamId(), input.publicModel(), input.api(), input.endpointIds(), accepted, output, bytes, search,
            input.catalogRevision())

    override fun media(input: WalletReservation.Request, accepted: Instant) =
        pricing.prepaidMediaQuote(input.teamId(), input.publicModel(), input.api(), input.endpointIds(), accepted, input.inference())

    override fun realtime(input: WalletReservation.Request, tokensOnly: Boolean) =
        pricing.quoteRealtime(input, tokensOnly)

    override fun batch(input: WalletReservation.Request, wallet: WalletView): FileQuote {
        val endpoint = input.endpointIds().single()
        val file = query.quotedBatchFile(UUID.fromString(input.requestId()), input.teamId(), endpoint, input.publicModel())
            ?: unavailablePrepaidPrice("Batch file or published endpoint binding is unavailable")
        if (file["allowed"] != true) throw ResponseStatusException(HttpStatus.FORBIDDEN, "This Batch endpoint is not open to this team")
        val native = file["upstream_id"] as String
        val window = (file["context_window"] as? Number)?.toLong() ?: 0
        val limit = (file["max_output_tokens"] as? Number)?.toLong() ?: 0
        val terms = pricing.batchTerms(input.teamId(), input.publicModel(), endpoint, input.acceptedAt(), window, limit,
            walletCurrency = wallet.currency.takeIf { wallet.prepaid })
        val prices = terms.prices ?: unavailablePrepaidPrice("Batch configuration incomplete: " + terms.issues.keys.joinToString())
        val totals = query.batchFileTotals(endpoint, native, limit, window, prices.input, prices.output)
        if (totals["unsafe"] != null) throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
            "Batch row has no executable prepaid bound (custom_id SHA-256 ${totals["unsafe"]})")
        val sum = totals["total"] as? BigDecimal ?: unavailablePrepaidPrice("Empty Batch manifest")
        return FileQuote(native,endpoint,window,prices.input,prices.output,WalletReservation.Grant(true,prices.currency,sum,null))
    }
}
