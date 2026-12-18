package org.zooway.control.billing.realtime

import org.zooway.common.billing.RealtimeFunding
import org.zooway.control.config.RealtimeSettings
import org.zooway.control.http.conflict
import org.springframework.stereotype.Service

@Service
internal class RealtimeWalletService(private val manager: RealtimeWalletManager, settings: RealtimeSettings) {
    private val limits = RealtimeFunding.Limits(settings.pendingAudioSeconds, settings.sessionAudioSeconds, settings.maxRounds)

    fun open(session: RealtimeFunding, reserve: RealtimeReserve) = manager.open(session, limits, reserve)

    fun checkRounds(firstRound: Int, lastRound: Int) {
        if (firstRound !in 1..limits.maxRounds() || lastRound !in firstRound..limits.maxRounds()) conflict("Invalid realtime rounds")
    }

    fun armMetered(session: RealtimeFunding, firstRound: Int, lastRound: Int) =
        manager.armMetered(session, firstRound, lastRound)

    fun arm(s: RealtimeFunding, firstRound: Int, lastRound: Int, reserve: RealtimeReserve) =
        manager.arm(s, firstRound, lastRound, reserve)

    fun unused(s: RealtimeFunding, round: Int) = manager.unused(s, round)
}
