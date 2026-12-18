package org.zooway.control.billing.settlement

import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.ConfirmedAffinity
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.ChatSnapshot
import org.zooway.control.billing.ledger.OpenChatRow
import org.zooway.control.billing.ledger.ReceiptHoldChanges
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.pricing.Charge
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.node.ObjectNode

/** Within each wave a request is reconciled once. Write decisions only after all of its predecessor facts are visible. */
internal class ChatLedgerManager(
    private val ledger: BillingLedgerRepo,
    private val wallets: WalletRepo,
    private val accounts: AccountRepo,
    private val open: Map<String, OpenChatRow>,
) {
    private val purchases = mutableListOf<List<Any?>>()
    private val sales = mutableListOf<List<Any?>>()
    private val clear = mutableListOf<List<Any?>>()
    val attemptConflicts = mutableListOf<Pair<String,String>>()
    val saleConflicts = mutableMapOf<String,Boolean>()
    val affinities = mutableListOf<ConfirmedAffinity>()
    val postedUsage = mutableSetOf<String>()
    val holdChanges = ReceiptHoldChanges()
    private var dispatchEvidence = emptySet<String>()

    fun loadDispatchEvidence(snapshot: ChatSnapshot) {
        val claimedUnsent = snapshot.requests.filterValues { row ->
            row.hold != null && row.outcome?.get("dispatched")?.takeIf { it.isBoolean }?.booleanValue() == false
        }
        if (claimedUnsent.isNotEmpty()) dispatchEvidence = ledger.dispatchedHolds(claimedUnsent.mapValues { open.getValue(it.key).week })
    }

    fun dispatched(request: String) = request in dispatchEvidence

    fun purchase(request: String, attempt: String, started: Instant?, provider: String?, endpoint: String?, model: String?,
                 usage: String, hit: Long, miss: Long, write: Long, write1h: Long, output: Long, charge: Charge,
                 startFact: String, finishFact: String, quote: String) {
        purchases.add(listOf(open.getValue(request).week,request,attempt,started ?: Instant.EPOCH,provider.orEmpty(),
            endpoint.orEmpty(),model.orEmpty(),usage,hit,miss,write,write1h,output,charge.status,charge.currency.orEmpty(),
            charge.amount ?: -1,quote,startFact,finishFact))
    }

    fun writeAttempts() = ledger.writeChatAttempts(open, attemptConflicts, purchases)

    fun sale(request: String, team: UUID?, key: UUID?, accepted: Instant?, model: String?, delivered: String?, charge: Charge,
             closeHold: Boolean, clearFacts: Boolean, bookedOutcome: ObjectNode?, quote: String) {
        val week=open.getValue(request).week
        if (clearFacts) clear.add(listOf(week,request,delivered))
        sales.add(listOf(week,request,team,key,accepted ?: Instant.EPOCH,model.orEmpty(),delivered.orEmpty(),charge.status,
            charge.currency.orEmpty(),charge.amount ?: -1,quote,bookedOutcome ?: "{}",closeHold))
    }

    fun writeSales() {
        wallets.postReleased(ledger.writeHoldChanges(holdChanges))
        accounts.confirmAffinities(affinities)
        ledger.writeChatSales(open, saleConflicts, clear, sales, postedUsage)
    }
}
