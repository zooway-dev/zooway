package org.zooway.control.billing.settlement

import org.zooway.common.billing.ChatRejection
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.ConfirmedAffinity
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.lease.acceptPrepaidLeases
import org.zooway.control.billing.ledger.AttemptFacts
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.ChatBillingEvidence
import org.zooway.control.billing.ledger.ChatBillingFacts
import org.zooway.control.billing.ledger.ChatSnapshot
import org.zooway.control.billing.ledger.NativeItem
import org.zooway.control.billing.ledger.OpenChatRow
import org.zooway.control.billing.ledger.RequestFacts
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.billing.ledger.WalletHold
import org.zooway.control.billing.ledger.attemptReceiptColumns
import org.zooway.control.billing.ledger.bookedChatQuote
import org.zooway.control.billing.ledger.compactReceipt
import org.zooway.control.billing.ledger.outcomeReceiptColumns
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.reconcileWallet
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.counter
import org.zooway.control.events.id
import org.zooway.control.events.string
import org.zooway.control.events.time
import org.zooway.control.events.uuidOrNull
import org.zooway.control.pricing.Charge
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.prepaidChatApis
import org.zooway.control.pricing.tokenUsageStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class BillingLedgerService(
    private val ledger: BillingLedgerRepo,
    private val reviews: BillingLedgerManager,
    private val wallets: WalletRepo,
    private val tokens: TokenWindowRepo,
    private val accounts: AccountRepo,
    private val mapper: ObjectMapper,
    private val pricing: PricingQuery,
    private val journal: BillingEvidenceJournal,
    private val audit: OperatorAuditRepo,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val facts = ChatBillingFacts(mapper)
    private val native = NativeLedgerManager(ledger, wallets, tokens, mapper,
        pricing::purchaseNative, pricing::receivableNative, pricing::deliveryPolicy)
    private val recheckNative = native::recheck
    private val repriceChat = this::recheckChat

    fun recordNativeUsage(item: NativeItem, event: ReportedEvent) =
        native.record(item, event.data, event.requestId, event.attemptId, event.timestamp)

    fun acceptChatBatch(events: List<ReportedEvent>): List<ReportedEvent> {
        if (events.isEmpty()) return emptyList()
        val accepted = mutableListOf<ReportedEvent>()
        val opened = ledger.openChatRows(events)
        val evidence = events.mapNotNull { event -> opened[event.requestId]?.let {
            ChatBillingEvidence(event, journal.fingerprint(event), it)
        }}
        ledger.storeEvidence(journal, evidence)
        val metered = mutableSetOf<String>()
        val pending = evidence.groupBy { it.event.requestId }.values.map { ArrayDeque(it) }.toMutableList()
        val prices = pricing.forReceipts()
        var firstWave = true
        while (pending.isNotEmpty()) {
            val keys = pending.associate { it.first().event.requestId to it.first().row }
            val before = ledger.snapshot(facts, keys)
            val existingAttempts = if (firstWave) before.attempts.keys.mapTo(mutableSetOf()) { it.first } else emptySet()
            val wave = mutableListOf<ChatBillingEvidence>()
            for (group in pending) {
                val id = group.first().event.requestId
                if (firstWave && id !in existingAttempts && completeDelivery(group, before.requests.getValue(id))) {
                    wave.addAll(group)
                    group.clear()
                } else wave.add(group.removeFirst())
            }
            pending.removeAll { it.isEmpty() }
            firstWave = false
            val freshLeases = wave.filter { it.event.kind=="request_outcome" && it.event.data.has("prepaidLeaseId")
                && before.requests.getValue(it.event.requestId).outcome==null }
            acceptPrepaidLeases(wallets, ledger, freshLeases.map { it.event },keys)
            val changes = wave.mapNotNull { evidenceRow ->
                facts.merge(evidenceRow,before) { digest -> ledger.originalEvidence(journal, evidenceRow.event,evidenceRow.row.firstSeen,digest) }
            }
            if (changes.isEmpty()) continue
            ledger.writeFacts(changes)
            val changed = changes.map { it.event }
            val changedRows = changed.associate { it.requestId to keys.getValue(it.requestId) }
            val current = ledger.snapshot(facts, changedRows)
            wallets.possibleOwners(current.requests.values.mapNotNull { it.hold?.team })
            val writes = ChatLedgerManager(ledger, wallets, accounts, changedRows)
            val attempts = changed.filter { it.kind!="request_outcome" }
            for (event in attempts.distinctBy { it.requestId to it.attemptId })
                refreshAttempt(event.requestId,event.attemptId,current,writes,prices)
            writes.writeAttempts()
            accepted.addAll(changed)
            val final = if (attempts.any { current.requests[it.requestId]?.outcome!=null }) ledger.snapshot(facts, changedRows) else current
            writes.loadDispatchEvidence(final)
            val updatedUsage = attempts.filter { it.kind=="attempt_finished" }.mapTo(mutableSetOf()) { it.requestId }
            for (id in changedRows.keys) refreshSale(id,final,writes,prices,id in updatedUsage)
            for (event in changed) if (event.data.string("api") != "openai-batch") metered.add(event.requestId)
            writes.writeSales()
        }
        tokens.reconcileChatTokens(metered,opened)
        return accepted
    }

    /** Already-processed facts, retries and non-dispatch decisions must observe the order in which they arrived. */
    private fun completeDelivery(group: List<ChatBillingEvidence>, prior: RequestFacts): Boolean {
        if (group.size != 3 || prior.outcome != null || prior.hasSale) return false
        if (prior.hold != null && (prior.hold.state != "held" || prior.hold.mediaLimits != null)) return false
        val start = group.singleOrNull { it.event.kind == "attempt_started" }?.event ?: return false
        val finish = group.singleOrNull { it.event.kind == "attempt_finished" }?.event ?: return false
        val outcome = group.singleOrNull { it.event.kind == "request_outcome" }?.event ?: return false
        val data = outcome.data
        return start.attemptId == finish.attemptId && finish.attemptId == outcome.attemptId &&
            data.id("deliveredAttemptId") == outcome.attemptId && data.path("attemptCount").asInt(-1) == 1 &&
            data.path("dispatched").asBoolean(false) && data.string("delivery") == "delivered" &&
            data.path("httpStatus").asInt(-1) in 200..299 && data.string("signal") == "onComplete" &&
            finish.data.path("channelCompleted").asBoolean(false) && finish.data.path("httpStatus").asInt(-1) in 200..299 &&
            data.string("api") != "openai-batch" &&
            data.string("publicModel") == finish.data.string("publicModel") && data.string("api") == finish.data.string("api") &&
            !contradictory(start.data, finish.data) && usageStatus(finish.data, finish.data.get("reconciliation")) == "consistent"
    }

    fun recheck(request: String) = reviews.recheck(request, recheckNative, repriceChat)

    fun adjust(requestId: String, id: UUID, input: Adjustment, actor: UUID) =
        reviews.adjust(requestId, id, input, actor)

    private fun recheckChat(request: String, week: LocalDate) {
        val opened = mapOf(request to OpenChatRow(week,Instant.EPOCH))
        val state = ledger.snapshot(facts, opened)
        val writes = ChatLedgerManager(ledger, wallets, accounts, opened)
        val prices = pricing.forReceipts()
        for ((key,attempt) in state.attempts) if (!attempt.deleted) refreshAttempt(request,key.second,state,writes,prices)
        writes.writeAttempts()
        val confirmed = ledger.snapshot(facts, opened)
        writes.loadDispatchEvidence(confirmed)
        refreshSale(request,confirmed,writes,prices)
        writes.writeSales()
    }

    private fun refreshAttempt(request: String, attempt: String, snapshot: ChatSnapshot, writes: ChatLedgerManager, prices: PricingQuery) {
        val row = snapshot.attempt(request,attempt) ?: return
        val start = row.start
        val finish = row.finish
        if (start?.has("_conflict") == true || finish?.has("_conflict") == true || contradictory(start,finish)) {
            writes.attemptConflicts.add(request to attempt)
            return
        }
        if (finish == null || finish.has("_booked") || row.purchase=="priced") return
        val endpoint = finish.string("endpointId")
        val started = finish.time("startedAt") ?: start?.time("timestamp")
        val counts = finish.get("reconciliation")
        val state = usageStatus(finish, counts)
        val provider = finish.string("providerId")
        val rejection = if (state == "unknown") confirmedRejection(finish, counts) else null
        val purchase = when {
            state != "consistent" && rejection == null -> Charge("missing_usage")
            endpoint == null || started == null -> Charge("missing_endpoint_or_time")
            provider == null -> Charge("missing_provider")
            prices.providerDisagrees(endpoint, provider) -> Charge("provider_mismatch")
            rejection != null -> prices.rejectedPurchase(endpoint, started, rejection)
            else -> prices.purchase(endpoint, started, counts)
        }
        val hit = counter(counts, "cacheHitTokens") ?: -1L
        val miss = counter(counts, "cacheMissTokens") ?: -1L
        val write = counter(counts, "cacheWriteTokens") ?: -1L
        val write1h = counter(counts, "cacheWrite1hTokens") ?: -1L
        val output = counter(counts, "outputTokens") ?: -1L
        val model = finish.string("publicModel")
        fun packed(raw: ObjectNode?, isStart: Boolean): String {
            val fields = if (purchase.amount == null) null else
                mapper.attemptReceiptColumns(isStart,started,provider,endpoint,model,hit,miss,output,write,write1h)
            return mapper.writeValueAsString(compactReceipt(raw,fields) ?: mapper.createObjectNode())
        }
        val usage = if (rejection != null && purchase.status == "priced") "not_billable" else state
        writes.purchase(request,attempt,started,provider,endpoint,model,usage,hit,miss,write,write1h,output,purchase,
            packed(start,true),packed(finish,false),mapper.writeValueAsString(bookedChatQuote(purchase.detail)))
    }

    // The gateway outcome may describe a different attempt after failover. Only trust this attempt's terminal.
    private fun confirmedRejection(finish: JsonNode, counts: JsonNode?): ChatRejection? {
        val kind = counts?.string("rejection") ?: return null
        if (finish.string("reason") != "http_error" || finish.hasNonNull("usageFinal") ||
            finish.path("channelCompleted").asBoolean(false) || counts.string("status") != "unknown") return null
        if (listOf("inputTokens","outputTokens","totalTokens","cacheHitTokens","cacheMissTokens","cacheWriteTokens",
                "cacheWrite1hTokens").any(counts::hasNonNull)) return null
        val status = counter(finish, "httpStatus") ?: return null
        return ChatRejection.entries.firstOrNull { it.name == kind && it.httpStatus.toLong() == status }
    }

    private fun contradictory(start: JsonNode?, finish: JsonNode?): Boolean {
        if (start == null || finish == null) return false
        return start.time("timestamp") != finish.time("startedAt") ||
            listOf("endpointId", "providerId", "publicModel", "model", "api").any { start.get(it) != finish.get(it) }
    }

    private fun refreshSale(request: String, snapshot: ChatSnapshot, writes: ChatLedgerManager, prices: PricingQuery, updatedUsage: Boolean = false) {
        val row = snapshot.requests[request] ?: return
        val outcome = row.outcome ?: return
        if (outcome.has("_conflict")) {
            writes.saleConflicts[request] = outcome.has("_ownerConflict")
            writes.postedUsage.add(request)
            return
        }
        if (outcome.has("_booked")) {
            val delivered = outcome.id("deliveredAttemptId")
            if (delivered!=null && snapshot.attempt(request,delivered)?.usage=="conflicting_records") writes.saleConflicts[request] = false
            if (updatedUsage) writes.postedUsage.add(request)
            return
        }
        val model = outcome.string("publicModel")
        val accepted = outcome.time("startedAt")
        val team = outcome.string("teamId")?.let { try { UUID.fromString(it) } catch (_: IllegalArgumentException) { null } }
        val delivered = outcome.id("deliveredAttemptId")
        if (model != null && team != null && delivered != null && outcome.hasNonNull("affinity") &&
            delivered == outcome.id("attemptId") && outcome.string("delivery") == "delivered")
            rememberStream(snapshot.attempt(request,delivered)?.finish,outcome,model,team,writes)
        val hold = row.hold
        // A media creation HTTP response only acknowledges submission. Its native task or image receipt owns the sale.
        if (hold?.mediaLimits != null && outcome.get("dispatched")?.takeIf { it.isBoolean }?.booleanValue() != false) return
        val trial = outcome.get("siteTrial")
        val key = hold?.keyId ?: uuidOrNull(outcome.string("keyId"))
        val sale = when {
            accepted == null || model == null -> Charge("missing_request_data")
            trial != null && (hold != null || team == null || key == null || outcome.has("prepaidLeaseId") ||
                outcome.path("attemptCount").asInt(-1) != 1 || !audit.approvedTrial(trial, team, key, model)) -> Charge("conflicting_records")
            trial != null && outcome.string("delivery") == "undelivered" && delivered == null -> siteTrialCharge()
            outcome.string("delivery") == "undelivered" && delivered == null ->
                if (prices.deliveryPolicy(model, accepted, team) == "REVIEW") Charge("review_undelivered") else Charge("not_billable")
            outcome.string("delivery") != "delivered" || delivered == null || delivered != outcome.id("attemptId") ->
                Charge("unknown_delivery")
            team == null -> Charge("missing_team")
            else -> chargeDelivery(snapshot.attempt(request,delivered), model, team, accepted, hold, prices, trial)
        }
        val closeWithSale = hold != null && hold.state in setOf("held","review") && !hold.salePosted
        val charge = if (hold == null) sale else {
            val waiverConfirmed = sale.status == "not_billable" && outcome.id("attemptId")?.let { attempt ->
                val finish = snapshot.attempt(request,attempt)?.finish?.takeUnless { it.has("_conflict") }
                finish?.string("reason") in setOf("http_error","batch_result") || usageStatus(finish, finish?.get("reconciliation")) == "consistent"
            } == true
            val acceptedAt = if (hold.mediaLimits != null && accepted?.toEpochMilli() == hold.acceptedAt?.toEpochMilli()) {
                hold.acceptedAt
            } else accepted?.let(::cutoff)?.toInstant()
            reconcileWallet(ledger, wallets, hold, sale, outcome, team, model, acceptedAt, waiverConfirmed, closeWithSale,
                writes.holdChanges,writes.dispatched(request))
        }
        if (row.hasSale) {
            if (charge.status=="conflicting_records") writes.saleConflicts[request] = false
            else if (updatedUsage) writes.postedUsage.add(request)
            return
        }
        val closeHold = closeWithSale && charge.status == "priced"
        val deliveredRow = delivered?.let { snapshot.attempt(request,it) }
        val clearFacts = charge.status=="priced" && deliveredRow?.canCompact==true && deliveredRow.purchase=="priced" &&
            deliveredRow.usage=="consistent" && outcome.path("dispatched").asBoolean(false) &&
            outcome.path("attemptCount").asInt(-1)==1 && !outcome.hasNonNull("affinity")
        val bookedOutcome = if (clearFacts) mapper.createObjectNode() else compactReceipt(outcome,
            if (charge.amount == null) null else mapper.outcomeReceiptColumns(accepted,team,model,delivered))
        writes.sale(request,team,key,accepted,model,delivered,charge,closeHold,clearFacts,bookedOutcome,
            mapper.writeValueAsString(bookedChatQuote(charge.detail)))
    }

    private fun rememberStream(terminal: JsonNode?, outcome: JsonNode, model: String, team: UUID,writes: ChatLedgerManager) {
        val finish = terminal?.takeUnless { it.has("_conflict") } ?: return
        if (!outcome.path("streamBodyWritten").asBoolean(false) || !finish.path("streaming").asBoolean(false) || !finish.path("channelCompleted").asBoolean(false) ||
            finish.string("publicModel") != model || outcome.string("signal") != "onComplete") return
        val affinity = outcome.path("affinity")
        val api = affinity.string("api") ?: return
        val revision = affinity.path("keyRevision").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue() ?: return
        val business = affinity.string("businessId") ?: return
        if (business.isNotEmpty() && !org.zooway.common.access.BusinessPool.validBusinessId(business)) return
        val key = uuidOrNull(outcome.string("keyId")) ?: return
        writes.affinities.add(ConfirmedAffinity(key,model,api,finish.string("endpointId") ?: return,revision,business,
            team,outcome.time("timestamp") ?: return))
    }

    private fun siteTrialCharge() = Charge("not_billable", detail = mapOf("reason" to "site_trial"))

    private fun chargeDelivery(row: AttemptFacts?, model: String, team: UUID, accepted: Instant, hold: WalletHold?,
                               prices: PricingQuery, trial: JsonNode?): Charge {
        if (row==null) return Charge("awaiting_usage")
        val status = row.usage
        val purchase = row.purchase
        if (purchase == "provider_mismatch" || purchase == "missing_provider") return Charge(purchase)
        if (status == "conflicting_records" || status == "awaiting_usage") return Charge(status)
        // A verified site trial has no receivable. Keep incomplete metering on the purchase attempt
        // while still matching the finished model and endpoint against the audited authorization.
        if (trial == null && status != "consistent") return Charge("missing_usage")
        val finish = row.finish ?: return Charge("awaiting_usage")
        if (finish.has("_conflict")) return Charge("conflicting_records")
        if (finish.string("publicModel") != model) return Charge("conflicting_records")
        val endpoint = finish.string("endpointId") ?: return Charge("missing_endpoint_or_time")
        val started = finish.time("startedAt") ?: return Charge("missing_endpoint_or_time")
        if (trial != null) return if (trial.string("endpointId") == endpoint) siteTrialCharge() else Charge("conflicting_records")
        val counts = finish.get("reconciliation")
        // Prepaid freezes all candidate sale tariffs at admission. Procurement still uses each supplier's actual attempt time.
        val saleAt = hold?.leaseQuoteAt ?: hold?.acceptedAt
        val quote = prices.receivable(team, model, saleAt ?: accepted, endpoint, started, counts, saleAt ?: started)
        if (hold == null || hold.acceptedAt == null) return quote
        if (endpoint !in hold.endpoints) return quote.copy(status = "wallet_unquoted_endpoint")
        val input = counts.path("inputTokens").longValue()
        val output = counts.path("outputTokens").longValue()
        if (input > requireNotNull(hold.maxInput) || output > requireNotNull(hold.maxOutput)) {
            // File Batch keeps its per-line bounds. For chat, captureWallet checks the actual price against this hold.
            if (hold.api !in prepaidChatApis) return quote.copy(status = "wallet_quantity_above_limit")
            if (!hold.salePosted) log.warn(
                "wallet_chat_token_overrun requestId={} endpointId={} inputTokens={} maxInput={} outputTokens={} maxOutput={}",
                hold.request, endpoint, input, hold.maxInput, output, hold.maxOutput)
        }
        return quote
    }
}

internal fun usageStatus(finish: JsonNode?, counts: JsonNode?): String {
    if (finish == null) return "awaiting_usage"
    val status = tokenUsageStatus(counts)
    val final = finish.path("usageFinal")
    return if (status == "consistent" && !(final.isBoolean && final.booleanValue())) "incomplete" else status
}
