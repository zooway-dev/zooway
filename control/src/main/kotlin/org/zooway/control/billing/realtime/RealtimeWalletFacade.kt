package org.zooway.control.billing.realtime

import org.zooway.common.billing.RealtimeFunding
import org.zooway.control.billing.wallet.WalletAdmissionService
import java.util.UUID
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
internal class RealtimeWalletFacade(
    private val sessions: RealtimeWalletService,
    private val rates: RealtimeRateService,
    private val wallets: WalletAdmissionService,
    private val query: RealtimeWalletQuery,
) {
    // Bound once. The manager invokes this only inside the original open/arm transaction.
    private val reserve: RealtimeReserve = { request -> wallets.reserve(request, realtime = true) }

    fun open(session: RealtimeFunding) = sessions.open(session, reserve)

    fun arm(session: RealtimeFunding, firstRound: Int, lastRound: Int) {
        // The callback can wait for another Pod. Acquire the wallet transaction only after its acknowledgement.
        sessions.checkRounds(firstRound, lastRound)
        val tokenSession = rates.admitMetered(session, firstRound, lastRound)
        if (tokenSession != null) {
            sessions.armMetered(tokenSession, firstRound, lastRound)
            return
        }
        val s = rates.admit(session, firstRound, lastRound)
        sessions.arm(s, firstRound, lastRound, reserve)
    }

    fun unused(s: RealtimeFunding, round: Int) = sessions.unused(s, round)

    @Scheduled(fixedDelayString="30s")
    fun expireUnsent() {
        val rows = query.expiredUnsent()
        for (row in rows) wallets.releaseUndispatched(row["team_id"] as UUID,row["request_id"] as String)
    }
}
