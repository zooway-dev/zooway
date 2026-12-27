package org.zooway.control.billing.settlement

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.media.MediaApi
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.NativeFacts
import org.zooway.control.billing.ledger.NativeItem
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.billing.ledger.WalletHold
import org.zooway.control.billing.ledger.awaitingVideoResult
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.captureWallet
import org.zooway.control.billing.wallet.settleMediaWallet
import org.zooway.control.billing.wallet.walletReview
import org.zooway.control.events.counter
import org.zooway.control.events.id
import org.zooway.control.events.string
import org.zooway.control.events.uuidOrNull
import org.zooway.control.http.missing
import org.zooway.control.pricing.Charge
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

private val asyncMediaApis = MediaApi.entries.filter { it.async }.map { it.id }.toSet()

/** Runs inside the same transaction as a JSONL acknowledgement or media-meter receipt. */
internal class NativeLedgerManager(
    private val ledger: BillingLedgerRepo,
    private val wallets: WalletRepo,
    private val tokens: TokenWindowRepo,
    private val mapper: ObjectMapper,
    private val purchaseNative: (String, Instant, JsonNode) -> Charge,
    private val receivableNative: (UUID, String, Instant, String, Instant, JsonNode, Instant) -> Charge,
    private val undeliveredPolicy: (String, Instant, UUID?) -> String,
) {
    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun record(key: NativeItem, event: JsonNode, request: String, attempt: String, time: Instant) {
        // The task journal already tracks uncertain creations. A response with neither a task nor usage
        // must not open a second billing item when the original task is subsequently found in a list.
        if (key.item.startsWith("attempt:") && event.string("operation") == "create" && !event.path("usageFinal").asBoolean(false)
            && event.get("usage")?.let { !it.isNull && !it.isEmpty } != true && hasJournaledTask(key, event, request, attempt)) return
        val facts = ledger.lockNativeUsage(key, request, attempt, time, reader) ?: return
        val previous = facts.payload
        facts.observe(event)
        settle(key, facts, time, previous)
    }

    private fun hasJournaledTask(key: NativeItem, event: JsonNode, request: String, attempt: String): Boolean {
        val original = uuidOrNull(request) ?: return false
        val originalAttempt = uuidOrNull(attempt) ?: return false
        val team = uuidOrNull(event.string("teamId")) ?: return false
        return ledger.hasMediaSubmission(original, originalAttempt, team, key.endpoint, event.string("publicModel"), event.string("api"))
    }

    fun recheck(id: String): Boolean {
        val row = ledger.lockNativeRecheck(id, reader) ?: return false
        if (!settle(row.first, row.second, row.third)) missing()
        return true
    }

    private fun fundedRound(facts: NativeFacts, key: NativeItem, round: Int): WalletHold? {
        val attempt = facts.origin.id("attemptId")?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        if (round < 1) return null
        val id = RealtimeFunding.holdId(attempt, round)
        ledger.checkKnownBillingRequest(id)
        val hold = ledger.lockWalletHold(id) ?: return null
        if (hold.api!=RealtimeFunding.API || hold.team!=facts.team || hold.keyId?.toString()!=facts.payload.string("keyId") ||
            hold.model!=facts.model || hold.endpoints!=listOf(key.endpoint)) return null
        if (!ledger.matchNativeRound(facts, id)) return null
        ledger.bindNativeHold(facts.billingId, id)
        return hold
    }

    private fun bindTask(key: NativeItem, facts: NativeFacts): Boolean {
        val taskId = key.taskId ?: return false
        return ledger.bindNativeTask(key.endpoint, taskId, facts, reader)
    }

    private fun settle(key: NativeItem, facts: NativeFacts, observed: Instant, previous: ObjectNode? = null): Boolean {
        val bound = bindTask(key, facts)
        facts.origin.id("requestId")?.let(ledger::checkKnownBillingRequest)
        facts.checkDispatch()
        if (facts.payload.string("api") == "ark-video") facts.attachVideoInput()
        val id = facts.billingId
        ledger.saveNativeUsage(facts, observed)
        val week = ledger.openBillingRequest(id,observed)
        if (!ledger.lockBillingRequest(id, week)) return false
        // A task receipt without its provider ID is evidence for review. Only an identified task can settle it.
        if (key.taskId == null && facts.payload.string("api") in asyncMediaApis) {
            val pending = Charge(if (facts.conflict == null) "awaiting_task_binding" else "conflicting_records")
            book(key, facts, pending.status, pending, pending, facts.accepted)
            if (facts.conflict != null) ledger.flagNativeConflict(id, facts.conflict?.string("teamId"))
            return true
        }
        val delivery = delivery(key, facts, bound)
        val source = facts.origin.id("requestId")
        val round = facts.payload.get("fundedRound")?.asInt(0)
        val hold = if (key.kind=="realtime_response_usage" && round!=null)
            fundedRound(facts, key, round)
        else if (key.kind in setOf("media_upstream_result", "inference_upstream_result") && source != null &&
            (key.item.startsWith("attempt:") || bound)) ledger.lockWalletHold(source) else null
        val purchaseObstacle = if (round != null && hold == null) "realtime_reservation_mismatch" else obstacle(key, facts)
        val purchase = purchaseObstacle?.let(::Charge) ?: purchaseNative(key.endpoint, requireNotNull(facts.started), facts.payload)
        // A terminal receipt can carry a full usage report without response.created. The customer price was
        // fixed at authorization. The supplier price still waits for the missing start timestamp.
        val fundedAt = hold?.acceptedAt?.takeIf { round != null }
        val saleObstacle = if (purchaseObstacle == "missing_submission" && fundedAt != null) obstacle(key, facts, fundedAt) else purchaseObstacle
        var sale = sale(key, facts, delivery, saleObstacle, hold, fundedAt)
        if (round != null && hold != null && facts.conflict == null) {
            val usage = facts.payload.path("usage")
            val input = counter(usage,"input_tokens")
            val output = counter(usage,"output_tokens")
            if (input != null && output != null && input <= Long.MAX_VALUE-output)
                tokens.updateNativeTokens(hold.request, input + output)
            val outsideGrant = usage.path("input_tokens").asLong(0) > RealtimeFunding.MAX_INPUT ||
                usage.path("output_tokens").asLong(0) > RealtimeFunding.MAX_OUTPUT ||
                usage.path("plugins").path("search").path("count").asLong(0) > 0
            if (hold.tokensOnly) {
                if (input != null && output != null) ledger.settleTokenHold(hold.request)
            } else {
                sale = if (outsideGrant) walletReview(ledger, wallets, hold, "wallet_outside_realtime_grant", sale)
                    else captureWallet(ledger, wallets, hold, sale, id, billWeek=week)
            }
        }
        if (source != null && facts.rank>=2 && facts.conflict==null && key.kind in setOf("media_upstream_result","inference_upstream_result")) {
            val usage = facts.payload.path("usage")
            val actual = counter(usage,"total_tokens") ?: counter(usage,"completion_tokens").takeIf { facts.payload.string("api")=="ark-video" }
            if (actual!=null) tokens.updateNativeTokens(source, actual)
        }
        book(key, facts, delivery, purchase, sale, fundedAt ?: facts.accepted)
        if (facts.conflict != null) {
            ledger.flagNativeConflict(id, facts.conflict?.string("teamId"))
        } else if (previous != null && listOf("usage", "resultCount", "webSearchRequested", "outboundModel", "providerModel", "api").any { previous.get(it) != facts.payload.get(it) }
            && ledger.nativeBookedAmountChanged(id, purchase, sale)) {
            // A previously absent billable dimension changed a booked amount. Retain both reports
            // and the original quote. An exact replay or an administrative recheck cannot reprice it.
            ledger.restoreNativeUsage(id, previous, facts)
            ledger.flagNativeConflict(id, null)
        }
        if (hold != null && (bound || InferenceApi.recognizes(hold.api) || hold.api in setOf("ark-images","openai-images","dashscope-image-sync"))) {
            settleMediaWallet(ledger, wallets, hold, key, facts, sale, week)
        }
        return true
    }

    private fun obstacle(key: NativeItem, facts: NativeFacts, startedAt: Instant? = facts.started): String? = when {
        facts.conflict != null -> "conflicting_records"
        facts.notDispatched && facts.delivery.string("delivery") == "undelivered" -> "not_billable"
        facts.rank < 2 -> if (facts.rank == 1) "missing_usage" else "awaiting_usage"
        startedAt == null -> "missing_submission"
        facts.provider == null -> "missing_provider"
        ledger.nativeProviderMismatch(key.endpoint, facts.provider) -> "provider_mismatch"
        else -> null
    }

    private fun sale(key: NativeItem, facts: NativeFacts, delivery: String, obstacle: String?, hold: WalletHold?, fundedAt: Instant?): Charge {
        if (facts.conflict != null) return Charge("conflicting_records")
        if (obstacle == "not_billable") return Charge(obstacle)
        if (delivery != "delivered" && delivery != "undelivered") return Charge(delivery)
        val model = facts.model ?: return Charge("missing_request_data")
        val accepted = fundedAt ?: facts.accepted ?: return Charge("missing_submission")
        if (delivery == "undelivered")
            return Charge(if (undeliveredPolicy(model, accepted, facts.team) == "REVIEW") "review_undelivered" else "not_billable")
        if (obstacle != null) return Charge(obstacle)
        val team = facts.team ?: return Charge("missing_team")
        val started = facts.started ?: fundedAt ?: return Charge("missing_submission")
        return receivableNative(team, model, hold?.acceptedAt ?: accepted, key.endpoint, started, facts.payload,
            hold?.acceptedAt ?: started)
    }

    private fun book(key: NativeItem, facts: NativeFacts, delivery: String, purchase: Charge, sale: Charge, acceptedAt: Instant?) {
        val usageStatus = when {
            facts.conflict != null -> "conflicting_records"
            purchase.status == "not_billable" -> "not_billable"
            facts.rank == 0 -> "awaiting_usage"
            facts.rank < 2 || purchase.status == "missing_usage" || sale.status == "missing_usage" -> "missing_usage"
            purchase.status == "priced" || sale.status == "priced" -> "consistent"
            else -> "unverified"
        }
        ledger.bookNative(key, facts, delivery, purchase, sale, acceptedAt, usageStatus, mapper)
    }

    private fun delivery(key: NativeItem, facts: NativeFacts, bound: Boolean): String {
        if (key.kind == "realtime_response_usage")
            return if (facts.payload.string("status") == "completed" || (facts.payload.has("fundedRound") && facts.rank==2 &&
                facts.payload.string("status") in setOf("cancelled","incomplete"))) "delivered" else "unknown_delivery"
        if (key.taskId != null) return when (facts.payload.string("taskStatus")) {
            "SUCCEEDED" -> when {
                !bound -> "awaiting_task_binding"
                facts.payload.awaitingVideoResult() -> "unknown_delivery"
                else -> "delivered"
            }
            "FAILED", "CANCELED" -> "undelivered"
            "UNKNOWN" -> "unknown_delivery"
            else -> "awaiting_outcome"
        }
        return when (facts.delivery.string("delivery")) {
            "delivered" -> "delivered"
            "undelivered" -> "undelivered"
            "unknown" -> "unknown_delivery"
            else -> "awaiting_outcome"
        }
    }
}
