package org.zooway.control.observability.ingest

import org.zooway.control.billing.ledger.chatEvidenceKinds
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.events.uuidOrNull
import org.zooway.control.routing.ChannelHealthRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
internal class BillingReceiptManager(
    private val tx: TransactionTemplate,
    private val wallet: WalletRepo,
    private val channels: ChannelHealthRepo,
) {
    fun accept(
        events: List<ReportedEvent>,
        ordered: List<ReportedEvent>,
        acceptChat: (List<ReportedEvent>) -> List<ReportedEvent>,
        acceptTaskOrProbe: (ReportedEvent) -> Boolean,
    ): Boolean {
        return tx.execute { transaction ->
            wallet.collectInReceipt(events.mapNotNull { uuidOrNull(it.data.string("prepaidLeaseId")) }.toSet())
            wallet.possibleOwners(events.mapNotNull { uuidOrNull(it.data.string("teamId")) })
            val chat = mutableListOf<ReportedEvent>()
            val probes = mutableListOf<ReportedEvent>()
            fun flushChat() {
                probes.addAll(acceptChat(chat))
                chat.clear()
            }
            for (event in ordered) {
                if (event.kind in chatEvidenceKinds) {
                    if ((event.data.string("accountingMode") ?: "full")=="full") chat.add(event) else probes.add(event)
                    continue
                }
                flushChat()
                if (!acceptTaskOrProbe(event)) { transaction.setRollbackOnly(); return@execute false }
            }
            flushChat()
            channels.confirmReportedProbes(probes)
            wallet.flushReceipt()
            true
        } == true
    }
}
