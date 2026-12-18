package org.zooway.control.billing.realtime

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.releaseWalletHold
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal typealias RealtimeReserve = (WalletReservation.Request) -> WalletReservation.Grant

@Component
internal class RealtimeWalletManager(
    private val tx: TransactionTemplate,
    private val ledger: BillingLedgerRepo,
    private val wallets: WalletRepo,
    private val tokens: TokenWindowRepo,
) {
    fun open(session: RealtimeFunding, limits: RealtimeFunding.Limits, reserveRound: RealtimeReserve): WalletReservation.Grant {
        return tx.execute {
            if (session.key()==null || session.requestId().isNullOrBlank() || session.requestId().length>128) badInput("Missing Realtime identity")
            if (BillingMode.current != BillingMode.FULL && ledger.walletHold(session.holdId(1))==null) {
                if (session.rateBoot()==null) return@execute WalletReservation.Grant(false,null,null,null)
                if (BillingMode.current != BillingMode.USAGE_ONLY)
                    conflict("Actual token limits require usage-only or full billing")
                reserve(session,1,session.startedAt(),reserveRound)
                val attached = tokens.attachRateSession(session)
                if (attached!=1) conflict("Realtime rate session has a different owner")
                return@execute WalletReservation.Grant(true,null,null,null,null,limits)
            }
            val grant = reserve(session,1,session.startedAt(),reserveRound)
            ledger.recordRealtimeOwner(session)
            if (!grant.prepaid()) return@execute grant
            val saved = ledger.saveRealtimeLimits(session, limits)
            WalletReservation.Grant(true,grant.currency(),grant.amount(),grant.maxOutputTokens(),null,saved)
        }
    }

    private fun reserve(s: RealtimeFunding, round: Int, at: Instant, reserveRound: RealtimeReserve) = reserveRound(WalletReservation.Request(
        s.team(),s.holdId(round),s.model(),RealtimeFunding.API,listOf(s.endpoint()),at,s.rateBoot()?.toString() ?: "realtime",s.key())
        .withRateEstimate(s.rateBoot()?.let { RealtimeFunding.MAX_INPUT+RealtimeFunding.MAX_OUTPUT }))

    fun armMetered(tokenSession: RealtimeFunding, firstRound: Int, lastRound: Int) {
        tx.executeWithoutResult { tokens.recordRealtimeRateRounds(tokenSession,firstRound..lastRound) }
    }

    fun arm(s: RealtimeFunding, firstRound: Int, lastRound: Int, reserveRound: RealtimeReserve) {
        tx.executeWithoutResult {
            val first = ledger.lockWalletHold(s.holdId(1)) ?: conflict("Unknown Realtime session")
            val max = ledger.realtimeRoundLimit(s)
                ?: conflict("Missing Realtime session limits")
            if (firstRound !in 1..max || lastRound !in firstRound..max ||
                first.state=="released" || first.team!=s.team() || first.keyId!=s.key() ||
                first.model!=s.model() || first.endpoints!=listOf(s.endpoint()) || first.acceptedAt!!.plusSeconds(305)<=Instant.now())
                conflict("Realtime admission expired or does not match this session")
            val rounds = firstRound..lastRound
            val ids = rounds.map(s::holdId).toTypedArray()
            val held = ledger.heldRealtimeRounds(ids)
            for (round in rounds) {
                // Each new hold consumes the wallet balance against which the next round is authorized.
                if (round>1 && s.holdId(round) !in held && !reserve(s,round,Instant.now(),reserveRound).prepaid()) conflict("Session funding policy changed")
            }
            val armed = ledger.armRealtimeRounds(s, ids)
            if (armed != ids.size) conflict("Closed Realtime round")
        }
    }

    fun unused(s: RealtimeFunding, round: Int) {
        tx.executeWithoutResult {
            val id = s.holdId(round)
            val hold = ledger.lockWalletHold(id)
            if (hold == null) {
                tokens.releaseUnusedRateRound(s, id)
                return@executeWithoutResult
            }
            if (hold.team!=s.team() || hold.keyId!=s.key() || hold.endpoints!=listOf(s.endpoint())) conflict("Wrong Realtime owner")
            if (hold.state=="held" && hold.nativeBillingId==null && hold.api==RealtimeFunding.API)
                releaseWalletHold(ledger, wallets, hold, "unused_vad_slot")
        }
    }
}
