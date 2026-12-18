package org.zooway.control.billing.lease

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.OpenChatRow
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.db.ReceiptRows
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.string
import org.zooway.control.events.time
import org.zooway.control.events.uuidOrNull
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.pricing.cutoff
import java.math.BigDecimal
import java.sql.Timestamp

/** Only first outcomes reach here, under their request locks. Lease rows are locked in a stable order
 * before those requests. Transferring a share of a previously frozen block does not change wallet.reserved. */
internal fun acceptPrepaidLeases(
    wallets: WalletRepo,
    ledger: BillingLedgerRepo,
    events: List<ReportedEvent>,
    opened: Map<String, OpenChatRow>,
) {
    for ((week, group) in events.groupBy { opened.getValue(it.requestId).week }) {
        val byLease = group.groupBy { uuidOrNull(it.data.string("prepaidLeaseId")) ?: badInput("Invalid prepaid lease ID") }
        val records = wallets.receiptLeases(week, byLease.keys)
        val holds = mutableListOf<List<Any?>>()
        for ((id, transfers) in byLease) {
            val row = records[id] ?: conflict("Report references an unknown prepaid lease in the request week")
            val unit = row["per_request"] as BigDecimal
            for (report in transfers) {
                val data = report.data
                val spent = data.string("prepaidLeaseAmount")?.toBigDecimalOrNull() ?: badInput("Missing prepaid lease amount")
                val used = data.time("prepaidLeaseUsedAt") ?: badInput("Missing local prepaid admission time")
                val accepted = data.time("startedAt") ?: badInput("Missing request acceptance time")
                val key = uuidOrNull(data.string("keyId")) ?: badInput("Missing prepaid Key")
                val api = data.string("api")
                val protocol = ChatApi.entries.firstOrNull { it.profile==api || it.path==api }?.profile
                    ?: if (api=="gemini/${GeminiAction.GENERATE.wire}" || api=="gemini/${GeminiAction.STREAM.wire}") ChatApi.GEMINI.profile else null
                if (row["team_id"] != uuidOrNull(data.string("teamId")) || row["holder"] != data.string("gatewayInstance") ||
                    row["public_model"] != data.string("publicModel") || row["api"] != protocol || unit.compareTo(spent)!=0 ||
                    used < (row["quote_at"] as Timestamp).toInstant() || !used.isBefore((row["valid_until"] as Timestamp).toInstant()))
                    conflict("Local admission differs from the granted lease")
                holds.add(listOf(report.requestId,id,key,cutoff(accepted).toInstant(),cutoff(used).toInstant()))
            }
            wallets.transferLease(week, id, unit * transfers.size.toBigDecimal())
        }
        val requests = ReceiptRows("text,uuid,uuid,timestamptz,timestamptz",holds)
        val changed = ledger.bindLeaseHolds(week, requests)
        if (changed!=holds.size) conflict("Request already has a funding authorization or invalid Key")
    }
}
