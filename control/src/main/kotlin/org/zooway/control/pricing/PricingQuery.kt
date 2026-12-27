package org.zooway.control.pricing

import org.zooway.common.billing.ChatRejection
import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.billing.estimateChatInputTokens
import org.zooway.common.billing.mixedChatOutputLimit
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.math.MathContext
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

// A provider may report usage after a price, model or team was retired. Value it at the original business instant.
private const val AS_OF = "(SELECT ?::timestamptz AS at) moment"
internal fun validAt(alias: String) = "(NOT $alias.deleted OR $alias.last_update_time > moment.at)"

/** Current catalog audiences use the latest active terms, including tags when the assigned customer group has retired. */
internal const val CURRENT_TEAM_TERMS = """(
    SELECT DISTINCT ON (v.team_id) v.team_id,g.id AS group_id,v.tags
    FROM pricing_team_terms v
    JOIN account_team t ON t.id=v.team_id AND NOT t.deleted
    LEFT JOIN pricing_group g ON g.id=v.group_id AND NOT g.deleted
    WHERE NOT v.deleted AND v.effective_at<=CURRENT_TIMESTAMP
    ORDER BY v.team_id,v.effective_at DESC)"""

@Component
internal class PricingQuery(private val db: JdbcTemplate) {
    private data class Policy(val version: UUID, val guestMode: String, val guestCard: String?, val undelivered: String, val rules: List<QuoteRule>)
    private data class Binding(val version: UUID, val mode: String, val cardId: String?, val currency: String?, val multiplier: BigDecimal)
    private data class Agreement(val rule: QuoteRule, val discount: BigDecimal?, val evidence: Map<String, Any?>)

    private var receiptPrices: ReceiptPrices? = null

    /** Kept local to a received batch. The same pricing methods also serve live quotes and admissions. */
    fun forReceipts(): PricingQuery = PricingQuery(db).also { it.receiptPrices = ReceiptPrices(db) }

    private fun <T> priceAt(kind: ReceiptPriceKind,id: Any?,at: Instant,purpose: String = "",lookup: () -> T): T {
        val cache = receiptPrices ?: return lookup()
        return cache.value(kind,id,at,purpose,lookup)
    }

    fun providerDisagrees(endpoint: String,provider: String): Boolean {
        fun read() = db.queryForList("SELECT provider_id FROM catalog_endpoint WHERE id=?",String::class.java,endpoint).singleOrNull()
        val known = receiptPrices?.providers
        val expected = if (known==null) read() else {
            if (!known.containsKey(endpoint)) known[endpoint] = read()
            known[endpoint]
        }
        return expected != null && expected != provider
    }

    // Team purpose is immutable. A later site preset change must never reprice a late receipt.
    private fun knownTeam(teamId: UUID, at: Instant): TeamTerms? = priceAt(ReceiptPriceKind.TEAM,teamId,at) { db.query("""
        SELECT v.version_id,g.id AS group_id,v.tags,t.internal_use,s.diagnostic_team_id FROM account_team t
        CROSS JOIN $AS_OF LEFT JOIN LATERAL (SELECT version_id,group_id,tags FROM pricing_team_terms terms
            WHERE terms.team_id=t.id AND effective_at<=moment.at AND ${validAt("terms")} ORDER BY effective_at DESC LIMIT 1) v ON true
        LEFT JOIN operator_system_state s ON s.singleton AND s.diagnostic_team_id=t.id AND ${validAt("s")}
        LEFT JOIN pricing_group g ON g.id=v.group_id AND ${validAt("g")} WHERE t.id=? AND ${validAt("t")}""", { row, _ ->
        TeamTerms(row.getString("group_id"), (row.getArray("tags")?.array as? Array<*>)?.map { it as String }?.toSet() ?: emptySet(),
            row.getObject("version_id", UUID::class.java), row.getBoolean("internal_use"),
            row.getObject("diagnostic_team_id", UUID::class.java))
    }, cutoff(at), teamId).singleOrNull() }

    fun membership(teamId: UUID, at: Instant): TeamTerms = knownTeam(teamId, at) ?: TeamTerms()

    private fun policy(model: String, at: Instant): Policy? = priceAt(ReceiptPriceKind.POLICY,model,at) { db.query("""SELECT version_id,guest_mode,guest_card_id,undelivered_policy,rules
        FROM pricing_policy_version v JOIN catalog_publication p USING(public_model) CROSS JOIN $AS_OF
        WHERE public_model=? AND effective_at<=moment.at AND ${validAt("v")} AND ${validAt("p")} ORDER BY effective_at DESC LIMIT 1""", { r, _ ->
        Policy(r.getObject(1, UUID::class.java), r.getString(2), r.getString(3), r.getString(4), r.quoteRules())
    }, cutoff(at), model).singleOrNull() }

    fun undeliveredPolicy(publicModel: String, acceptedAt: Instant): String = policy(publicModel, acceptedAt)?.undelivered ?: "WAIVE"

    fun deliveryPolicy(publicModel: String, acceptedAt: Instant, team: UUID?): String {
        val mode = undeliveredPolicy(publicModel, acceptedAt)
        return if (mode == "REVIEW" && team != null && knownTeam(team, acceptedAt)?.internalUse == true) "WAIVE" else mode
    }

    // Only the designated payer can reach this lookup. Keep it out of the shared commercial
    // policy cache, whose keys intentionally do not include a team or the diagnostic timeline.
    private fun diagnosticPrice(team: UUID, model: String, at: Instant) = db.query("""
        SELECT v.version_id,v.card_id FROM pricing_diagnostic_version v
        JOIN catalog_publication p USING(public_model) CROSS JOIN $AS_OF
        WHERE v.team_id=? AND v.public_model=? AND v.effective_at<=moment.at
        AND ${validAt("v")} AND ${validAt("p")} ORDER BY v.effective_at DESC LIMIT 1""",
        { r, _ -> r.getObject(1, UUID::class.java) to r.getString(2) }, cutoff(at), team, model).singleOrNull()

    private fun agreement(terms: TeamTerms, model: String, at: Instant): Agreement? {
        if (terms.internalUse) return null
        val policy = policy(model, at)
        val matched = policy?.rules?.firstOrNull { it.matches(terms) }
        // A matched but incomplete price remains an error. Never mask it with a diagnostic rate.
        val (rule, source) = if (matched != null) matched to ("policyVersion" to policy.version) else {
            val (version, card) = diagnosticPrice(terms.diagnosticTeamId ?: return null, model, at) ?: return null
            QuoteRule("diagnostic", "FIXED_LIST", card) to ("diagnosticPriceVersion" to version)
        }
        val evidence = mapOf(source, "ruleId" to rule.id, "mode" to rule.mode,
            "teamTermsVersion" to terms.versionId, "groupId" to terms.groupId, "matchedTag" to rule.tag)
        if (rule.mode == "CONTRACT_NET" || terms.groupId == null) return Agreement(rule, BigDecimal.ONE, evidence)
        val group = priceAt(ReceiptPriceKind.GROUP,terms.groupId,at) { db.query("""SELECT version_id,discount FROM pricing_group_version v CROSS JOIN $AS_OF
            WHERE group_id=? AND effective_at<=moment.at AND ${validAt("v")}
            ORDER BY effective_at DESC LIMIT 1""", { r, _ -> r.getObject(1, UUID::class.java) to r.getBigDecimal(2) },
            cutoff(at), terms.groupId).singleOrNull() }
        return Agreement(rule, group?.second, evidence + ("discountVersion" to group?.first))
    }

    // Called inside the existing catalog revision and price publication transaction.
    fun diagnosticCard(model: String, binding: DiagnosticVersion, at: Instant): Tariff? {
        val terms = knownTeam(binding.teamId, at) ?: return null
        if (terms.diagnosticTeamId != binding.teamId || terms.internalUse || terms.versionId != binding.expectedTermsVersionId ||
            agreement(terms, model, at) != null) return null
        return card(binding.cardId, at)?.takeIf {
            it.rates.cacheHit != null && it.rates.cacheMiss != null && it.rates.output != null
        }
    }

    private fun card(id: String?, at: Instant): Tariff? = priceAt(ReceiptPriceKind.CARD,id,at) { db.query("""SELECT v.* FROM pricing_card_version v
        JOIN pricing_card c ON c.id=v.card_id CROSS JOIN $AS_OF WHERE card_id=?
        AND effective_at<=moment.at AND ${validAt("v")} AND ${validAt("c")} ORDER BY effective_at DESC LIMIT 1""", { r, _ ->
        Tariff(r.getString("currency"), r.cardRates(), r.getBigDecimal("multiplier"), mapOf("cardId" to id,
            "cardVersion" to r.getObject("version_id", UUID::class.java), "cardEffectiveAt" to r.getTimestamp("effective_at").toInstant()))
    }, cutoff(at), id).singleOrNull() }

    private fun binding(endpoint: String, purpose: String, at: Instant): Binding? = priceAt(ReceiptPriceKind.BINDING,endpoint,at,purpose) { db.query("""SELECT version_id,mode,card_id,currency,multiplier
        FROM pricing_endpoint_version v JOIN catalog_endpoint e ON e.id=v.endpoint_id CROSS JOIN $AS_OF
        WHERE endpoint_id=? AND purpose=? AND effective_at<=moment.at AND ${validAt("v")} AND ${validAt("e")} ORDER BY effective_at DESC LIMIT 1""",
        { r, _ -> Binding(r.getObject(1, UUID::class.java), r.getString(2), r.getString(3), r.getString(4), r.getBigDecimal(5)) },
        cutoff(at), endpoint, purpose).singleOrNull() }

    fun textPurchaseConfigured(endpoint: String, at: Instant): Boolean {
        val rates = purchaseCard(endpoint, at)?.rates ?: return false
        return rates.cacheMiss != null && rates.output != null
    }

    private fun purchaseCard(endpoint: String, at: Instant): Tariff? {
        val purchase = binding(endpoint, "PURCHASE", at) ?: return null
        val tariff = card(purchase.cardId, at) ?: return null
        return tariff.copy(defaultUnitPrice = BigDecimal.ZERO,
            versions = tariff.versions + ("purchaseBindingVersion" to purchase.version))
    }

    // Only the purchase ledger can book a missing card as zero. A markup needs an actual cost basis.
    private fun purchaseRate(endpoint: String, at: Instant): Tariff? {
        purchaseCard(endpoint, at)?.let { return it }
        // A receipt for an unrecognised endpoint still needs investigation.
        val known = priceAt(ReceiptPriceKind.ENDPOINT,endpoint,at) { db.queryForObject("""SELECT EXISTS(SELECT FROM catalog_endpoint e CROSS JOIN $AS_OF
            WHERE e.id=? AND ${validAt("e")})""", Boolean::class.java, cutoff(at), endpoint) }
        if (known != true) return null
        return Tariff("CNY", Rates(), BigDecimal.ONE, mapOf("priceSource" to "DEFAULT_ZERO"), BigDecimal.ZERO)
    }

    private fun saleRate(endpoint: String, at: Instant): Tariff? {
        val sale = binding(endpoint, "SALE", at) ?: return null
        val saleVersion = mapOf("saleBindingVersion" to sale.version, "saleBasis" to sale.mode)
        if (sale.mode == "CARD") {
            val tariff = card(sale.cardId, at) ?: return null
            return tariff.copy(versions = tariff.versions + saleVersion)
        }
        val purchase = purchaseCard(endpoint, at)?.takeIf { it.currency == sale.currency } ?: return null
        val basis = purchase.versions + mapOf("currency" to purchase.currency, "rates" to purchase.rates, "multiplier" to purchase.multiplier)
        return Tariff(purchase.currency, purchase.effectiveRates(), sale.multiplier, saleVersion + ("purchaseBasis" to basis), purchase.defaultUnitPrice)
    }

    private fun fixed(rule: QuoteRule, at: Instant): Tariff? {
        val tariff = card(rule.cardId, at) ?: return null
        // Contract cards specify final net unit rates. The list multiplier and customer discount apply only to list prices.
        return if (rule.mode == "CONTRACT_NET") tariff.copy(multiplier = BigDecimal.ONE) else tariff
    }

    private fun teamTariff(rule: QuoteRule, endpoint: String, acceptedAt: Instant, endpointAt: Instant = acceptedAt) =
        if (rule.mode == "ENDPOINT_LIST") saleRate(endpoint, endpointAt) else fixed(rule, acceptedAt)

    internal data class PreviewRates(
        val rule: QuoteRule?, val discount: BigDecimal?,
        val purchases: Map<String, Tariff?>, val sales: Map<String, Tariff?>,
        val evidence: Map<String, Any?>,
    )

    /** A new personal account has ordinary empty terms, not a guest quote or a synthetic team in the ledger. */
    fun previewRates(terms: TeamTerms, model: String, endpoints: Set<String>, at: Instant): PreviewRates {
        val offer = agreement(terms, model, at)
        val purchases = endpoints.associateWith { purchaseRate(it, at) }
        val sales = endpoints.associateWith { id -> offer?.let { teamTariff(it.rule, id, at) } }
        return PreviewRates(offer?.rule, offer?.discount, purchases, sales, offer?.evidence.orEmpty())
    }

    fun checkPriceWindow(start: Instant, change: PriceChange, id: String) =
        db.requireSchedulablePrice(start, change, id) { leaseUses(it, change, id) }

    /** The caller already filters the team's, model's or endpoint's ID. Check the actual
     * quoted contract so an unrelated group, card or procurement change can still publish. */
    private fun leaseUses(lease: LeasedPrice, change: PriceChange, id: String): Boolean {
        if (change == PriceChange.MODEL || change == PriceChange.TEAM) return true
        val at = lease.quotedAt
        val terms = knownTeam(lease.team,at) ?: return false
        if (change == PriceChange.GROUP && terms.groupId != id) return false
        val rule = agreement(terms,lease.model,at)?.rule ?: return false
        if (change == PriceChange.GROUP) return rule.mode != "CONTRACT_NET"
        if (rule.mode != "ENDPOINT_LIST") return change == PriceChange.CARD && rule.cardId == id
        if (change == PriceChange.SALE_ENDPOINT) return true
        if (change == PriceChange.PURCHASE_ENDPOINT) return binding(id,"SALE",at)?.mode == "COST_PLUS"
        return lease.endpoints.any { endpoint ->
            val sale = binding(endpoint,"SALE",at)
            if (sale?.mode == "COST_PLUS") binding(endpoint,"PURCHASE",at)?.cardId == id else sale?.cardId == id
        }
    }

    fun batchTerms(team: UUID, model: String, endpoint: String, at: Instant, window: Long, outputLimit: Long,
                   walletCurrency: String?): BatchPriceCheck {
        val issues = linkedMapOf<String, String>()
        if (window <= 0) issues["model.contextWindow"] = "Set the model context window"
        if (outputLimit <= 0) issues["model.maxOutputTokens"] = "Set the model maximum output tokens"
        val offer = knownTeam(team, at)?.let { agreement(it, model, at) }
        if (offer == null) {
            issues["sale.rule"] = "Publish a sale rule that matches this team and public model"
            return BatchPriceCheck(issues, null)
        }
        val tariff = teamTariff(offer.rule, endpoint, at)
        checkBatchRates("sale", tariff, issues)
        if (offer.discount == null) issues["sale.discount"] = "Publish the discount for this team's customer group"
        if (walletCurrency != null && tariff != null && walletCurrency != tariff.currency)
            issues["sale.currency"] = "The team sale price and prepaid wallet must use the same currency"
        if (issues.isNotEmpty()) return BatchPriceCheck(issues, null)
        return BatchPriceCheck(issues, batchUnitPrices(checkNotNull(tariff), checkNotNull(offer.discount)))
    }

    fun prepaidChatQuote(teamId: UUID, publicModel: String, api: String, endpointIds: List<String>, acceptedAt: Instant,
                         requestedMaxOutputTokens: Long?, bodyBytes: Long? = null, webSearch: Boolean = false,
                         catalogRevision: Long? = null): PrepaidChatQuote {
        if (api !in prepaidChatApis) unavailablePrepaidPrice("Prepaid pricing is unavailable on this API")
        // Bind approval, actual models and the Gateway revision in one statement. A legacy quote can only use the primary model.
        val permitted = if (catalogRevision == null) "e.model_id=p.model_id"
            else """p.allow_mixed_models AND EXISTS (SELECT FROM catalog_global_policy g WHERE g.id=1 AND NOT g.deleted AND g.revision=?)"""
        val endpoints = db.query("""SELECT a.endpoint_id,e.provider_id,m.context_window,m.max_output_tokens
            FROM $AVAILABLE_ENDPOINTS a JOIN catalog_endpoint e ON e.id=a.endpoint_id
            JOIN catalog_publication p ON p.public_model=a.public_model JOIN catalog_model m ON m.id=e.model_id
            WHERE a.public_model=? AND ?=ANY(a.protocols) AND a.endpoint_id=ANY(?::text[]) AND $permitted""", { r, _ ->
            PrepaidEndpoint(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4))
        }, *listOfNotNull(publicModel, api, endpointIds.toTypedArray(), catalogRevision).toTypedArray())
        if (endpoints.isEmpty() || endpoints.size != endpointIds.size) {
            unavailablePrepaidPrice("Prepaid candidates have changed. Refresh the model route")
        }
        val context = endpoints.minOf { it.contextWindow }
        val output = endpoints.minOf { it.maxOutputTokens }
        if (context <= 0 || output <= 0) {
            unavailablePrepaidPrice("Set contextWindow and maxOutputTokens for the prepaid model")
        }
        val ceiling = if (catalogRevision == null) output else mixedChatOutputLimit(bodyBytes, context, output)
        if (catalogRevision != null && (webSearch || ceiling <= 0 || (requestedMaxOutputTokens ?: 0L) > ceiling))
            unavailablePrepaidPrice("Mixed chat candidates cannot cover this input and output")
        val outputLimit = minOf(requestedMaxOutputTokens ?: ceiling, ceiling)
        if (outputLimit <= 0) badInput("Expected a positive output token limit")
        val terms = knownTeam(teamId, acceptedAt) ?: unavailablePrepaidPrice("Unknown prepaid team")
        val offer = agreement(terms, publicModel, acceptedAt) ?: unavailablePrepaidPrice("Missing team sale price")
        val discount = offer.discount ?: unavailablePrepaidPrice("Missing customer group discount")
        val byEndpoint = offer.rule.mode == "ENDPOINT_LIST"
        val fixedTariff = if (byEndpoint) null else fixed(offer.rule, acceptedAt)
        val quotes = endpoints.map { endpoint ->
            val rate = (if (byEndpoint) saleRate(endpoint.id, acceptedAt) else fixedTariff)
                ?: unavailablePrepaidPrice("Missing candidate sale price")
            val inputTokens = estimateChatInputTokens(bodyBytes, endpoint.contextWindow)
            val amount = prepaidTextAmount(rate, discount, endpoint, outputLimit, inputTokens, webSearch)
            PrepaidChatQuote(rate.currency, amount, outputLimit, inputTokens)
        }
        if (quotes.any { it.currency != quotes.first().currency }) unavailablePrepaidPrice("Prepaid candidates have different currencies")
        return quotes.maxBy { it.amount }.copy(maxInputTokens = quotes.maxOf { it.maxInputTokens })
    }

    /** Only the next minute matters. A new unrelated group/card revision may shorten a lease safely. */
    fun leaseDeadline(now: Instant, end: Instant, team: UUID, model: String, endpoints: List<String>): Instant {
        val begin = Timestamp.from(now)
        val limit = Timestamp.from(end)
        return db.queryForObject("""SELECT least(?,min(change_at)) FROM (
            SELECT effective_at AS change_at FROM pricing_team_terms WHERE team_id=? AND NOT deleted AND effective_at>? AND effective_at<?
            UNION ALL SELECT effective_at FROM pricing_policy_version WHERE public_model=? AND NOT deleted AND effective_at>? AND effective_at<?
            UNION ALL SELECT effective_at FROM pricing_endpoint_version WHERE endpoint_id=ANY(?::text[]) AND NOT deleted AND effective_at>? AND effective_at<?
            UNION ALL SELECT effective_at FROM pricing_card_version WHERE NOT deleted AND effective_at>? AND effective_at<?
            UNION ALL SELECT effective_at FROM pricing_group_version WHERE NOT deleted AND effective_at>? AND effective_at<?
            ) changes""", Timestamp::class.java,limit,team,begin,limit,model,begin,limit,endpoints.toTypedArray(),
            begin,limit,begin,limit,begin,limit)!!.toInstant()
    }

    /** Same team contract and discount as settlement. The reference basket is one million
     * uncached input plus one million output tokens. Unpriced tiers have no comparable quote. */
    fun routingPrice(teamId: UUID, model: String, endpoint: String, at: Instant,
                     basis: org.zooway.common.routing.ChannelRouting.PriceBasis): Charge {
        fun compare(tariff: Tariff, discount: BigDecimal): Charge {
            val input = tariff.rates.cacheMiss ?: tariff.defaultUnitPrice
            val output = tariff.rates.output ?: tariff.defaultUnitPrice
            return if (input == null || output == null) missingPrice("missing_reference_rate")
            else Charge("priced", tariff.currency, (input + output) * tariff.multiplier * discount)
        }
        if (basis == org.zooway.common.routing.ChannelRouting.PriceBasis.PURCHASE)
            return withPurchaseRate(endpoint, at) { tariff, _ -> compare(tariff, BigDecimal.ONE) }
        return withReceivableRate(teamId, model, at, endpoint, at) { tariff, discount, _ -> compare(tariff, discount) }
    }

    fun prepaidEndpointTariff(team: UUID, model: String, endpoint: String, at: Instant): Pair<Tariff, BigDecimal> {
        val terms = knownTeam(team, at) ?: unavailablePrepaidPrice("Unknown prepaid team")
        val offer = agreement(terms, model, at) ?: unavailablePrepaidPrice("Missing team sale price")
        val tariff = teamTariff(offer.rule, endpoint, at)
            ?: unavailablePrepaidPrice("Missing endpoint sale price")
        return tariff to (offer.discount ?: unavailablePrepaidPrice("Missing group discount"))
    }

    fun purchase(endpointId: String, startedAt: Instant, tokens: JsonNode?) =
        withPurchaseRate(endpointId, startedAt) { tariff, context -> priceUsage(tariff, BigDecimal.ONE, tokens, context) }

    fun rejectedPurchase(endpointId: String, startedAt: Instant, rejection: ChatRejection) =
        withPurchaseRate(endpointId, startedAt) { tariff, context ->
            Charge("priced", tariff.currency, BigDecimal.ZERO, context + tariff.versions + mapOf(
                "reason" to "rejected_before_execution", "rejection" to rejection.name, "httpStatus" to rejection.httpStatus))
        }

    fun prepaidMediaQuote(teamId: UUID, publicModel: String, api: String, endpointIds: List<String>, acceptedAt: Instant,
                          inference: InferenceMeasure? = null): PrepaidMediaQuote {
        val endpoint = endpointIds.singleOrNull() ?: unavailablePrepaidPrice("Prepaid media requires one submission endpoint")
        val (limits, window, output) = mediaBounds(publicModel,api,endpoint)
        val (tariff, discount) = prepaidEndpointTariff(teamId, publicModel, endpoint, acceptedAt)
        val authorized = authorizeInference(api, limits, inference, window, output, tariff.rates.native)
        return PrepaidMediaQuote(tariff.currency, prepaidMediaAmount(api, limits.target().providerModel(), authorized, tariff, discount), authorized)
    }

    /** Physical request bounds also apply when a token cap covers an unpriced postpaid video. */
    fun mediaBounds(publicModel: String, api: String, endpoint: String): Triple<MediaPrepaidLimits,Long,Long> =
        db.query("""SELECT coalesce(nullif(e.upstream_model,''),m.model_code) AS provider_model,e.provider_id,nullif(e.provider_endpoint_id,'') AS provider_endpoint_id,
            e.prepaid_media_limits->requested.api AS limits,m.context_window,m.max_output_tokens
            FROM $AVAILABLE_ENDPOINTS a
            JOIN catalog_endpoint e ON e.id=a.endpoint_id JOIN catalog_model m ON m.id=e.model_id
            CROSS JOIN (VALUES (?::text)) requested(api)
            WHERE a.public_model=? AND a.endpoint_id=? AND requested.api=ANY(a.protocols) AND jsonb_exists(e.prepaid_media_limits,requested.api)""", { r, _ ->
            val providerModel = r.getString("provider_model")
            val bound = mediaLimitJson.readValue(r.getString("limits"), MediaPrepaidLimits::class.java)
            if (bound.target() != MediaPrepaidLimits.Target(r.getString("provider_id"), providerModel, r.getString("provider_endpoint_id") ?: providerModel))
                unavailablePrepaidPrice("Reconfirm the prepaid media limits after changing the endpoint target")
            Triple(bound, r.getLong("context_window"), r.getLong("max_output_tokens"))
        }, api, publicModel, endpoint).singleOrNull() ?: unavailablePrepaidPrice("Configure the prepaid media limits for this endpoint and API")

    fun purchaseNative(endpointId: String, startedAt: Instant, event: JsonNode) =
        withPurchaseRate(endpointId, startedAt) { tariff, context -> priceNativeUsage(tariff, BigDecimal.ONE, event, context) }

    private fun withPurchaseRate(endpointId: String, startedAt: Instant, price: (Tariff, Map<String, Any?>) -> Charge): Charge {
        val context = mapOf("endpointId" to endpointId, "attemptStartedAt" to startedAt, "mode" to "PURCHASE")
        val tariff = purchaseRate(endpointId, startedAt) ?: return missingPrice("missing_endpoint_purchase", context)
        return price(tariff, context)
    }

    fun receivable(teamId: UUID, publicModel: String, acceptedAt: Instant, endpointId: String, attemptStartedAt: Instant,
                   tokens: JsonNode?, endpointPriceAt: Instant = attemptStartedAt) =
        withReceivableRate(teamId, publicModel, acceptedAt, endpointId, attemptStartedAt, endpointPriceAt) { tariff, discount, context ->
            priceUsage(tariff, discount, tokens, context)
        }

    fun receivableNative(teamId: UUID, publicModel: String, acceptedAt: Instant, endpointId: String, attemptStartedAt: Instant,
                         event: JsonNode, endpointPriceAt: Instant = attemptStartedAt) =
        withReceivableRate(teamId, publicModel, acceptedAt, endpointId, attemptStartedAt, endpointPriceAt) { tariff, discount, context ->
            priceNativeUsage(tariff, discount, event, context)
        }

    private fun withReceivableRate(teamId: UUID, publicModel: String, acceptedAt: Instant, endpointId: String, attemptStartedAt: Instant,
                                   endpointPriceAt: Instant = attemptStartedAt,
                                   price: (Tariff, BigDecimal, Map<String, Any?>) -> Charge): Charge {
        val context = mapOf("teamId" to teamId, "publicModel" to publicModel, "acceptedAt" to acceptedAt,
            "endpointId" to endpointId, "attemptStartedAt" to attemptStartedAt) +
            if (endpointPriceAt == attemptStartedAt) emptyMap() else mapOf("endpointPriceAt" to endpointPriceAt)
        val terms = knownTeam(teamId, acceptedAt) ?: return Charge("missing_team", detail = context)
        if (terms.internalUse) return Charge("not_billable", detail = context + ("reason" to "internal_use"))
        val offer = agreement(terms, publicModel, acceptedAt) ?: return missingPrice("missing_team_rule", context)
        val evidence = context + offer.evidence
        val discount = offer.discount ?: return missingPrice("missing_group_discount", evidence)
        val tariff = teamTariff(offer.rule, endpointId, acceptedAt, endpointPriceAt)
        return if (tariff == null) missingPrice("missing_sale_rate", evidence) else price(tariff, discount, evidence)
    }

    fun guestQuote(publicModel: String, endpointIds: List<String>, aggregation: String, at: Instant): Map<String, Any?>? {
        if (aggregation !in setOf("MIN", "AVG", "MAX")) return null
        val policy = policy(publicModel, at) ?: return null
        val tariffs = when (policy.guestMode) {
            "FIXED_LIST" -> listOfNotNull(card(policy.guestCard, at))
            "ENDPOINT_LIST" -> endpointIds.distinct().mapNotNull { saleRate(it, at) }
            else -> return null
        }
        val prices = tariffs.groupBy { it.currency }.toSortedMap().map { (currency, group) ->
            mapOf("currency" to currency, "rates" to aggregate(quoteRates(group), aggregation).forDisplay())
        }
        return mapOf("aggregation" to if (policy.guestMode == "FIXED_LIST") "FIXED" else aggregation,
            "prices" to prices) + quoteUnits(tariffs)
    }

    fun teamQuote(teamId: UUID, publicModel: String, endpointIds: List<String>, at: Instant): Map<String, Any?>? {
        val terms = knownTeam(teamId, at) ?: return null
        if (terms.internalUse) return mapOf("mode" to "INTERNAL", "prices" to emptyList<Any>())
        val offer = agreement(terms, publicModel, at) ?: return null
        val discount = offer.discount ?: return null
        val endpointBased = offer.rule.mode == "ENDPOINT_LIST"
        val tariffs = if (endpointBased) endpointIds.distinct().mapNotNull { saleRate(it, at) } else listOfNotNull(fixed(offer.rule, at))
        val prices = tariffs.groupBy { it.currency }.toSortedMap().map { (currency, group) ->
            val effective = quoteRates(group)
            fun displayed(rates: List<Rates>): Any = if (endpointBased) mapOf(
                "min" to aggregate(rates, "MIN").forDisplay(), "max" to aggregate(rates, "MAX").forDisplay()
            ) else rates.single().forDisplay()
            val price = mapOf("currency" to currency, "payableRates" to displayed(effective.map { it.scaled(discount) }))
            if (offer.rule.mode == "CONTRACT_NET") price else price + ("listRates" to displayed(effective))
        }
        val quote = mapOf("mode" to offer.rule.mode, "prices" to prices) + quoteUnits(tariffs)
        return if (offer.rule.mode == "CONTRACT_NET") quote else quote + ("discount" to discount)
    }

    fun quoteRealtime(input: WalletReservation.Request, tokensOnly: Boolean = false): WalletReservation.Grant {
        val endpoint = input.endpointIds().single()
        val model = db.queryForList("""SELECT coalesce(nullif(e.provider_endpoint_id,''),nullif(e.upstream_model,''),m.model_code) FROM $AVAILABLE_ENDPOINTS a
            JOIN catalog_endpoint e ON e.id=a.endpoint_id JOIN catalog_model m ON m.id=e.model_id WHERE a.public_model=?
            AND e.id=? AND ?=ANY(a.protocols)""",String::class.java,input.publicModel(),endpoint,RealtimeFunding.API).singleOrNull()
        if (!RealtimeFunding.supportsModel(model))
            throw ResponseStatusException(HttpStatus.FORBIDDEN,"Unknown Realtime spending bounds for this endpoint")
        if (tokensOnly) return WalletReservation.Grant(true,null,java.math.BigDecimal.ZERO,RealtimeFunding.MAX_OUTPUT)
        val (tariff,discount) = prepaidEndpointTariff(input.teamId(),input.publicModel(),endpoint,input.acceptedAt())
        fun maxRate(vararg keys: String) = keys.maxOf { tariff.rates.native[it] ?: tariff.defaultUnitPrice ?: unavailablePrepaidPrice("Missing Realtime price for $it") }
        val inputRate = maxRate("textInput","audioInput","cachedTextInput","cachedAudioInput")
        val outputRate = maxRate("textOutput","audioOutput")
        val amount = (inputRate*RealtimeFunding.MAX_INPUT.toBigDecimal()+outputRate*RealtimeFunding.MAX_OUTPUT.toBigDecimal()) *
            tariff.multiplier * discount
        return WalletReservation.Grant(true,tariff.currency,amount.movePointLeft(6),RealtimeFunding.MAX_OUTPUT)
    }
}

/** A missing purchase unit contributes zero to a cost-plus quote, including MIN, MAX and AVG across endpoints. */
private fun quoteRates(tariffs: List<Tariff>): List<Rates> {
    val nativeKeys = tariffs.flatMap { it.rates.native.keys }.toSet()
    return tariffs.map { tariff ->
        val rates = tariff.effectiveRates()
        val fallback = tariff.defaultUnitPrice ?: return@map rates
        val miss = rates.cacheMiss ?: fallback
        rates.copy(cacheHit = rates.cacheHit ?: fallback, cacheMiss = miss, output = rates.output ?: fallback,
            cacheWrite = rates.cacheWrite ?: miss, cacheWrite1h = rates.cacheWrite1h ?: rates.cacheWrite ?: miss,
            native = nativeKeys.associateWith { key -> rates.native[key] ?: fallback })
    }
}

private fun quoteUnits(tariffs: List<Tariff>): Map<String, Any> {
    val keys = tariffs.flatMap { it.rates.native.keys }.toSortedSet()
    if (keys.isEmpty()) return mapOf("unit" to "PER_MILLION_TOKENS")
    val nativeUnits = keys.associateWith { key -> checkNotNull(nativeRateUnit(key)) }
    val units = nativeUnits.values.toMutableSet()
    if (tariffs.any { it.rates.textRates().isNotEmpty() }) units.add("PER_MILLION_TOKENS")
    return mapOf("unit" to (units.singleOrNull() ?: "MIXED"), "nativeUnits" to nativeUnits)
}

/** Display averages may recur in base ten. Settlement never uses these display aggregates. */
internal fun aggregate(rates: List<Rates>, mode: String): Rates {
    fun combine(numbers: List<BigDecimal>) = when (mode) {
        "MIN" -> numbers.min()
        "MAX" -> numbers.max()
        "AVG" -> numbers.reduce(BigDecimal::add).divide(BigDecimal.valueOf(numbers.size.toLong()), MathContext.DECIMAL128)
        else -> error("Unexpected price aggregation")
    }
    fun column(field: (Rates) -> BigDecimal?) = rates.mapNotNull(field).takeIf { it.isNotEmpty() }?.let(::combine)
    val native = rates.flatMap { it.native.entries }.groupBy({ it.key }, { it.value }).mapValues { (_, values) -> combine(values) }
    return Rates(column(Rates::cacheHit), column(Rates::cacheMiss), column(Rates::output), column(Rates::cacheWrite),
        column(Rates::cacheWrite1h), native)
}

/** One report can cover both sides of a scheduled rate change. Each timeline belongs to this
 * transaction and that entity only. Retiring a parent or a version is also a price boundary. */
private enum class ReceiptPriceKind(
    val version: String, val key: String, val parent: String, val parentKey: String = "id"
) {
    TEAM("pricing_team_terms","team_id","account_team"),
    POLICY("pricing_policy_version","public_model","catalog_publication","public_model"),
    GROUP("pricing_group_version","group_id","pricing_group"),
    CARD("pricing_card_version","card_id","pricing_card"),
    BINDING("pricing_endpoint_version","endpoint_id","catalog_endpoint"),
    ENDPOINT("","","catalog_endpoint")
}

private class ReceiptPrices(private val db: JdbcTemplate) {
    private data class Key(val kind: ReceiptPriceKind, val id: Any, val purpose: String)
    private class Dates(val boundaries: List<Instant>) {
        val values = HashMap<Int,Any?>()
    }
    private val timelines = HashMap<Key,Dates>()
    // PricingAdminManager forbids backdating. A reporter's clock may be ahead of the database:
    // allow the ordinary as-of lookup for these future events, where a concurrent publication can still take effect.
    private val startedAt by lazy(LazyThreadSafetyMode.NONE) {
        db.queryForObject("SELECT transaction_timestamp()",java.sql.Timestamp::class.java)!!.toInstant()
    }
    val providers = HashMap<String,String?>()

    fun <T> value(kind: ReceiptPriceKind, id: Any?, at: Instant, purpose: String, query: () -> T): T {
        if (id == null || at > startedAt) return query()
        val dates = timelines.getOrPut(Key(kind,id,purpose)) { Dates(boundaries(kind,id,purpose)) }
        // A boundary at exactly 'at' belongs to the new version, just like effective_at<=moment.at.
        val slot = dates.boundaries.binarySearch(cutoff(at).toInstant()).let { if (it>=0) it else -it-2 }
        if (!dates.values.containsKey(slot)) dates.values[slot] = query()
        // Each (kind, id, purpose) is read by exactly one typed PricingQuery lookup.
        @Suppress("UNCHECKED_CAST")
        return dates.values[slot] as T
    }

    private fun boundaries(kind: ReceiptPriceKind, id: Any, purpose: String): List<Instant> {
        val parts = mutableListOf("SELECT last_update_time AS at FROM ${kind.parent} WHERE ${kind.parentKey}=? AND deleted")
        val args = mutableListOf(id)
        if (kind.version.isNotEmpty()) {
            val where = if (kind==ReceiptPriceKind.BINDING) " AND v.purpose=?" else ""
            parts += """SELECT b.at FROM ${kind.version} v CROSS JOIN LATERAL
                (VALUES (v.effective_at),(CASE WHEN v.deleted THEN v.last_update_time END)) b(at)
                WHERE v.${kind.key}=?$where AND b.at IS NOT NULL"""
            args.add(id)
            if (where.isNotEmpty()) args.add(purpose)
        }
        if (kind==ReceiptPriceKind.TEAM) {
            parts += """SELECT g.last_update_time FROM pricing_team_terms v JOIN pricing_group g ON v.group_id=g.id
                WHERE v.team_id=? AND g.deleted"""
            args.add(id)
        }
        return db.query(parts.joinToString(" UNION ") + " ORDER BY 1", { rs,_ -> rs.getTimestamp(1).toInstant() },*args.toTypedArray())
    }
}
