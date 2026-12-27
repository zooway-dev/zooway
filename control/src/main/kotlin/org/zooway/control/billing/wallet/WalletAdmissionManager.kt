package org.zooway.control.billing.wallet

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.BillingMode
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.WalletReservation
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.FileQuote
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.config.DeploymentTime
import org.zooway.control.events.uuidOrNull
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.pricing.PrepaidChatQuote
import org.zooway.control.pricing.PrepaidMediaQuote
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.prepaidChatApis
import org.zooway.control.pricing.prepaidMediaApis
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

private fun unavailable(reason: String): Nothing {
    LoggerFactory.getLogger(WalletAdmissionManager::class.java).warn("wallet_reserve_rejected stage=wallet_policy reason={}", reason)
    throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason)
}

internal typealias BudgetNotice = (String, String, String, String) -> Unit

/** Quotes are evaluated only once the team policy and request ownership checks have passed. */
internal interface ReservationPrices {
    fun videoLimit(input: WalletReservation.Request): MediaPrepaidLimits
    fun chat(input: WalletReservation.Request, accepted: Instant, output: Long?, bytes: Long?, search: Boolean): PrepaidChatQuote
    fun media(input: WalletReservation.Request, accepted: Instant): PrepaidMediaQuote
    fun batch(input: WalletReservation.Request, wallet: WalletView): FileQuote
    fun realtime(input: WalletReservation.Request, tokensOnly: Boolean): WalletReservation.Grant
}

@Component
internal class WalletAdmissionManager(
    private val tx: TransactionTemplate,
    private val teams: TeamRepo,
    private val keys: PortalKeyRepo,
    private val wallets: WalletRepo,
    private val ledger: BillingLedgerRepo,
    private val tokens: TokenWindowRepo,
    private val audit: OperatorAuditRepo,
) {
    /** Most admissions only need the wallet's currency and funding policy. Plan the historical
     * credit exposure query only for a capped postpaid team, after serializing its credit decision. */
    private fun admissionWallet(team: UUID): WalletView {
        val terms = wallets.admissionTerms(team)
        if (terms.creditLimit == null) return terms
        teams.lockCreditDecision(team)
        return wallets.view(team)
    }

    fun reserve(input: WalletReservation.Request, preparingNewTask: Boolean, realtime: Boolean,
                accounting: BillingMode, prices: ReservationPrices, notifyBudget: BudgetNotice): WalletReservation.Grant = tx.execute {
        val team = input.teamId() ?: badInput("Missing wallet team")
        val id = requestId(input.requestId())
        if (accounting != BillingMode.FULL && ledger.walletHold(id)==null) {
            if (input.keyId()!=null && input.rateEstimate()!=null) tokens.recordRateTokens(input.keyId(),input)
            return@execute WalletReservation.Grant(false,null,null,null)
        }
        val wallet = admissionWallet(team)
        val key = input.keyId()
        val policy = key?.let { wallets.walletKeyPolicy(it, team) }
        if ((policy?.get("expires_at") as? Timestamp)?.toInstant()?.isAfter(Instant.now()) == false)
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "API key expired")
        val whitelist = (policy?.get("allowed_models") as? java.sql.Array)?.array as? Array<*>
        if (!whitelist.isNullOrEmpty() && input.publicModel() !in whitelist)
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Model unavailable to this key")
        if (key != null && input.api() !in prepaidChatApis) {
            ledger.registerNativeOwner(id, key)
        }
        // A mode change governs new requests. Retransmitting an older prepaid request still checks its own hold.
        val tokenLimited = input.rateEstimate() != null
        if (key != null && tokenLimited) tokens.recordRateTokens(key,input)
        val priced = wallet.prepaid || wallet.creditLimit != null || policy?.get("budget_limit")!=null
        val tokensOnly = !priced && realtime && tokenLimited
        if (!priced && !tokensOnly && ledger.walletHold(id)==null) {
            val video = if (tokenLimited && input.api()=="ark-video") {
                val limits = prices.videoLimit(input)
                checkVideoRateBound(input,limits)
                limits
            } else null
            return@execute WalletReservation.Grant(false, null, null, null, video)
        }
        if (wallet.prepaid && wallet.currency==null) unavailable("Prepaid wallet is unavailable")
        val model = input.publicModel()?.takeIf { it.isNotBlank() && it.length <= 256 } ?: badInput("Missing public model")
        val accepted = input.acceptedAt()?.let(::cutoff) ?: badInput("Missing admission time")
        val api = input.api() ?: badInput("Missing API")
        val webSearch = input.webSearch() == true
        if (webSearch && (api != "openai-responses" || input.bodyBytes() != null))
            badInput("Web search requires a full-window Responses reservation")
        val batch = api == "openai-batch" && preparingNewTask
        if (api !in prepaidChatApis && api !in prepaidMediaApis && !batch && !realtime) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "This API does not support prepaid admission")
        }
        val endpoints = input.endpointIds().orEmpty()
        if (endpoints.isEmpty() || endpoints.toSet().size != endpoints.size || endpoints.any { it.isNullOrBlank() }) {
            badInput("Expected the distinct permitted endpoint IDs")
        }
        val opened = ledger.lockRequest(id, accepted)
        // Both native and chat writers claim this request row before publishing attempt facts.
        // A successful fresh INSERT owns it until commit. Only the ON CONFLICT path can be replay.
        if ((!opened.created && ledger.hasFacts(id, opened) == true) ||
            (api in prepaidMediaApis && ledger.hasWalletDispatchEvidence(id, ignoreNewTask = preparingNewTask))) {
            conflict("Request already has an execution or completion record")
        }
        val previous = if (opened.created) null else ledger.walletHold(id)
        if (previous != null) {
            if (previous.state != "held" || previous.team != team || previous.model != model || previous.api != api ||
                previous.catalogRevision != input.catalogRevision() ||
                previous.acceptedAt != accepted.toInstant() || previous.endpoints != endpoints || (previous.keyId!=null && previous.keyId!=key))
                conflict("Request already has a different or closed reservation")
            if (previous.catalogRevision != null && (input.requestedMaxOutputTokens() ?: Long.MAX_VALUE) > (previous.maxOutput ?: 0L))
                conflict("Chat output exceeds the existing reservation")
            if (api in prepaidChatApis && !coversChatInput(input, previous.maxInput, wallets::modelWindow))
                conflict("Chat input exceeds the existing reservation")
            if (webSearch) {
                // A previous full-window hold could have been priced for an image, without a search.
                val quote = prices.chat(input, accepted.toInstant(), previous.maxOutput, null, true)
                if (quote.currency != previous.currency || quote.amount > previous.amount)
                    conflict("Web search exceeds the existing reservation")
            }
            if (previous.mediaLimits?.inference()?.covers(input.inference()) == false)
                conflict("Inference input exceeds the existing reservation")
            val replay = WalletReservation.Grant(true, previous.currency, previous.amount, previous.maxOutput, previous.mediaLimits)
            if (previous.keyId==null && key!=null) {
                if (policy?.get("budget_limit")!=null) checkBudget(key, replay, accepted, notifyBudget)
                ledger.attachWalletKey(id, key, replay.currency())
            }
            return@execute replay
        }
        val file = if (batch) prices.batch(input, wallet) else null
        val (grant, inputLimit) = if (file != null) file.grant to null else if (realtime) {
            prices.realtime(input, tokensOnly) to org.zooway.common.billing.RealtimeFunding.MAX_INPUT
        } else if (api in prepaidChatApis) {
            val quote = prices.chat(input, accepted.toInstant(), input.requestedMaxOutputTokens(), input.bodyBytes(), webSearch)
            WalletReservation.Grant(true, quote.currency, quote.amount, quote.maxOutputTokens) to quote.maxInputTokens
        } else {
            val quote = prices.media(input, accepted.toInstant())
            WalletReservation.Grant(true, quote.currency, quote.amount, null, quote.limits) to null
        }
        if (tokenLimited && api=="ark-video") checkVideoRateBound(input,grant.mediaLimits())
        if (wallet.creditLimit != null) {
            if (grant.currency()!=wallet.creditCurrency) unavailable("Credit line currency differs from the customer quote")
            if (wallet.creditUsed!! >= wallet.creditLimit || wallet.creditUsed + grant.amount() > wallet.creditLimit)
                throw ResponseStatusException(HttpStatus.PAYMENT_REQUIRED,"Team credit limit reached")
        }
        if (wallet.prepaid && grant.currency()!=wallet.currency) unavailable("Wallet currency differs from the customer quote")
        if (key!=null && policy?.get("budget_limit")!=null) checkBudget(key, grant, accepted, notifyBudget)
        // The request row is already locked. For normal chat, write its hold before locking the
        // shared team wallet. A failed balance predicate rolls that hold back in the same transaction.
        val chat = api in prepaidChatApis
        if (wallet.prepaid && !chat) wallets.freezeBalance(team,grant.amount())
        if (file != null) {
            ledger.createFileHolds(input,file,wallet.prepaid)
            return@execute grant
        }
        val inserted = ledger.insertReservation(team, model, api, endpoints, accepted, grant, inputLimit, input,
            key, wallet.prepaid, tokensOnly, id, opened)
        if (inserted != 1) conflict("Request already has a reservation")
        if (wallet.prepaid && chat) wallets.freezeBalance(team,grant.amount())
        grant
    }

    private fun checkVideoRateBound(input: WalletReservation.Request, limits: org.zooway.common.media.MediaPrepaidLimits?) {
        val ceiling=limits?.maxVideoTokens()
        if (ceiling==null || ceiling<1 || ceiling>input.rateEstimate())
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Retry after the next rate window to use the updated video token bounds")
    }

    private fun checkBudget(key: UUID, grant: WalletReservation.Grant, accepted: Timestamp, notifyBudget: BudgetNotice) {
        // A second request can reach the same final allowance via another Gateway. Serialize those reservations
        // on this key, then read committed holds and sales in a fresh READ COMMITTED statement. No network I/O.
        val config = keys.lockBudget(key) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val limit = config["budget_limit"] as? BigDecimal ?: return
        if (config["budget_currency"]!=grant.currency()) unavailable("Key budget currency differs from the customer quote")
        val used = wallets.usedBudget(key, config["budget_period"] as String, grant.currency(), accepted)
        if (used+grant.amount()>limit) throw ResponseStatusException(HttpStatus.PAYMENT_REQUIRED,"API key budget exhausted")
        val threshold = limit*BigDecimal("0.80")
        if (used<threshold && used+grant.amount()>=threshold) {
            val date = accepted.toInstant().atZone(DeploymentTime.zone).toLocalDate()
            val start = if (config["budget_period"]=="daily") date else date.withDayOfMonth(1)
            notifyBudget("key-budget/$key/${config["budget_period"]}/$start/${grant.currency()}","user:${config["user_id"]}",
                uiText("wallet.keyTitle"),uiText("wallet.keyBudget", config["name"]))
        }
    }

    fun releaseUndispatched(team: UUID, request: String) {
        val id = requestId(request)
        tx.executeWithoutResult {
            if (BillingMode.current != BillingMode.FULL && ledger.walletHold(id)==null)
                return@executeWithoutResult
            val wallet = wallets.view(team)
            if (wallet.currency == null && ledger.walletHold(id) == null && wallets.hasBudget(team) != true) return@executeWithoutResult
            ledger.lockRequest(id, Timestamp.from(Instant.now()))
            val hold = ledger.walletHold(id)
            if (hold == null) {
                // An early release fences off a delayed reserve. Recorded evidence already serves as that fence.
                if (ledger.hasWalletDispatchEvidence(id)) return@executeWithoutResult
                val inserted = ledger.fenceRelease(team, wallet.prepaid, id)
                if (inserted == 0) return@executeWithoutResult
            } else {
                if (hold.team != team) conflict("Reservation owner does not match")
                if (hold.state != "held" || ledger.hasWalletDispatchEvidence(id) || ledger.encumbered(id)) return@executeWithoutResult
                releaseWalletHold(ledger, wallets, hold, "not_dispatched")
            }
            ledger.waiveUndispatched(id)
        }
    }

    fun operatorRelease(team: UUID, id: String, explanation: String) {
        val reason = "operator: " + walletReason(explanation)
        tx.executeWithoutResult {
            val week = ledger.checkKnownBillingRequest(id)
            if (!ledger.lockBillingRequest(id, week)) missing()
            val hold = ledger.walletHold(id)?.takeIf { it.team == team } ?: missing()
            if (hold.state == "released" && hold.reason == reason) return@executeWithoutResult
            if (hold.state !in setOf("held", "review")) conflict("Reservation already closed")
            if (hold.mediaLimits != null && wallets.pendingMedia(uuidOrNull(id)))
                conflict("A pending media task still holds this reservation")
            if (hold.api==org.zooway.common.billing.RealtimeFunding.API && hold.acceptedAt!!.plusSeconds(305)>Instant.now())
                conflict("A live Realtime session can still use this reservation")
            if (hold.api=="openai-batch" && wallets.activeBatch(id)) conflict("The file Batch still holds this row")
            releaseWalletHold(ledger, wallets, hold, reason)
            audit.auditChange("wallet.reservation_released", "reservation", id, team)
        }
    }

    private fun requestId(value: String?) = value?.takeIf { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }
        ?: badInput("Invalid wallet request ID")
}
