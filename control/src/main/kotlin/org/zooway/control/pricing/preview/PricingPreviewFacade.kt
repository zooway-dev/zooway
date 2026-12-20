package org.zooway.control.pricing.preview

import org.zooway.common.i18n.uiText
import org.zooway.common.access.BusinessPoolGrants
import org.zooway.common.catalog.ChatApi
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.TeamTerms
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import org.zooway.control.pricing.prepaidChatApis
import org.zooway.control.pricing.preview.PricingPreview.Endpoint
import org.zooway.control.pricing.preview.PricingPreview.Model
import org.zooway.control.pricing.preview.PricingPreview.Protocol
import org.zooway.control.pricing.preview.PricingPreviewQuery.Publication
import org.zooway.control.pricing.preview.PricingPreviewQuery.Route
import org.zooway.control.pricing.preview.PricingPreviewQuery.Subject
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component

@Component
internal class PricingPreviewFacade(
    private val query: PricingPreviewQuery, private val pricing: PricingQuery, private val costs: EndpointCostsQuery,
) {
    fun preview(input: PricingPreviewInput): PricingPreview {
        val sample = input.sample()
        return query.snapshot {
            val at = input.at ?: Instant.now()
            val subject = query.subject(input.teamId)
            val terms = input.teamId?.let { pricing.membership(it, at) } ?: TeamTerms()
            val names = input.publicModel?.let { setOf(it) } ?: subject.configured
            val result = if (names.isEmpty()) emptyList() else {
                val catalog = query.publications(names, terms)
                val routes = query.routes(names)
                val pools = query.pools(input.teamId)
                val sources = costs.costs(null, at).associateBy { it["endpointId"] as String }
                val context = Context(input, at, subject, terms, pools, sample, sources)
                names.sorted().map { name -> model(context, name, catalog[name], routes[name].orEmpty()) }
            }
            PricingPreview(input.teamId, input.targetMode ?: "team", at, terms.groupId, terms.tags, result, subject.currency)
        }
    }

    private data class Context(
        val input: PricingPreviewInput, val at: Instant, val subject: Subject, val terms: TeamTerms,
        val pools: BusinessPoolGrants, val sample: SampleUsage, val costs: Map<String, Map<String, Any?>>,
    )

    private fun model(ctx: Context, name: String, publication: Publication?, routes: List<Route>): Model {
        val reasons = mutableListOf<String>()
        if (name !in ctx.subject.configured)
            reasons += if (ctx.input.teamId == null) uiText("pricing.newUser") else uiText("pricing.unauthorized")
        if (publication?.active != true) reasons += uiText("pricing.unpublished")
        else {
            if (!publication.audience) reasons += uiText("pricing.audience")
            if (routes.isEmpty()) reasons += uiText("pricing.noEndpoints")
        }
        if (reasons.isNotEmpty() || name !in ctx.subject.granted)
            return Model(name, false, reasons.ifEmpty { listOf(uiText("pricing.registration")) })

        val byApi = routes.groupBy { it.api }
        val protocols = ctx.input.protocol()?.let { listOf(it) } ?: byApi.keys.toList()
        val selection = protocols.map { api ->
            select(ctx, name, api, byApi[api].orEmpty(), publication?.order?.get(api))
        }
        val ids = selection.flatMap { it.routes }.map { it.endpoint }.toSet()
        val rates = pricing.previewRates(ctx.terms, name, ids, ctx.at)
        val rule = rates.rule
        if (rule == null) reasons += uiText("pricing.noRule")
        else if (rates.discount == null) reasons += uiText("pricing.discount")
        val apis = selection.map { selected ->
            val endpoints = selected.routes.map { route -> quote(ctx, name, rates, route, selected.priority(route)) }
            val issues = selected.reasons.toMutableList()
            if (selected.api in prepaidChatApis && endpoints.size > 1 && endpoints.any { it.admissionIssues.isNotEmpty() }) {
                if (endpoints.mapNotNull { it.currency }.distinct().size > 1) issues += uiText("pricing.currencies")
                else issues += uiText("pricing.allChannels")
            }
            Protocol(selected.api, selected.pool?.source()?.id(), endpoints, issues)
        }
        return Model(name, true, reasons, apis, rule?.id, rule?.mode, rule?.tag, rule?.groupId, rates.discount)
    }

    private data class Selection(
        val api: String, val pool: BusinessPoolGrants.Selection?, val routes: List<Route>, val reasons: List<String>,
    ) {
        fun priority(route: Route): Int? {
            if (ChatApi.entries.none { it.profile == api }) return null
            return pool?.source()?.routing()?.let { it.members()[route.endpoint]?.priority() ?: 0 }
        }
    }

    private fun select(ctx: Context, name: String, api: String, published: List<Route>, order: List<String>?): Selection {
        if (published.isEmpty()) return Selection(api, null, emptyList(), listOf(uiText("pricing.protocol")))
        val team = ctx.input.teamId
        // The zero ID is forbidden for real teams. A null selector would match the platform as a team override.
        val selected = ctx.pools.select(name, api, team ?: UUID(0, 0), ctx.terms.groupId, ctx.input.businessId)
        val batch = if (api == "openai-batch" && team != null) query.batchAllowed(team, name) else null
        val allowed = published.filter {
            when {
                !it.native && !ctx.subject.conversion -> false
                api != "openai-batch" -> true
                batch == null -> it.provider != "kimi-official"
                else -> it.endpoint in batch
            }
        }.associateBy { it.endpoint }
        val ids = selected?.endpoints() ?: order ?: allowed.keys
        val routes = ids.mapNotNull(allowed::get)
        val reasons = buildList {
            if (selected != null && selected.source() == null)
                add(if (ctx.input.businessId == null) uiText("pricing.noDefaultPool") else uiText("pricing.noPool"))
            if (allowed.isEmpty()) add(if (api == "openai-batch") uiText("pricing.batchGrant") else uiText("pricing.conversion"))
            else if (routes.isEmpty() && selected?.source() != null) add(uiText("pricing.routes"))
        }
        val choice = Selection(api, selected, routes, reasons)
        // Equal-priority members are dynamic at runtime. Preserve their configured order without simulating a draw.
        return if (selected?.source()?.routing() == null) choice else choice.copy(routes = routes.sortedBy(choice::priority))
    }

    private fun quote(ctx: Context, model: String, rates: PricingQuery.PreviewRates, route: Route, priority: Int?): Endpoint {
        val id = route.endpoint
        val cost = ctx.costs.getValue(id)
        val source = cost["priceSource"] as String
        val sample = ctx.sample.takeIf { it.appliesTo(route.api, route.provider) }
        val usage = sample ?: SampleUsage()
        val purchase = usage.estimate(rates.purchases[id], BigDecimal.ONE, route.api)
        val tariff = rates.sales[id]
        val saleMode = if (rates.rule?.mode == "ENDPOINT_LIST") cost["saleMode"] as String? else null
        val sale = usage.estimate(tariff, rates.discount, route.api)
        val admission = pricing.previewAdmission(ctx.subject, model, route, usage, tariff, rates.discount)
        val purchaseReady = source == "CARD" && purchase.ready
        val required = ctx.subject.currency
        val missingWallet = ctx.subject.prepaid && required == null
        val incompatible = required != null && sale.currency != null && sale.currency != required
        val saleReady = sale.ready && !missingWallet && !incompatible
        val profit = if (purchaseReady && saleReady && purchase.amount != null && sale.amount != null && sale.currency == purchase.currency)
            sale.amount - purchase.amount else null
        val reasons = buildList {
            if (sample == null) add(uiText("pricing.sampleMismatch"))
            if (missingWallet) add(uiText("pricing.noWallet"))
            if (incompatible) add(uiText("pricing.currency", required))
            if (source == "DEFAULT_ZERO") add(uiText("pricing.costUnknown"))
            else if (!purchase.ready) add(missingRate(uiText("pricing.purchase"), purchase))
            if (rates.discount != null && tariff == null) add(when {
                rates.rule?.mode != "ENDPOINT_LIST" -> uiText("pricing.ruleCard")
                saleMode == "COST_PLUS" && source == "DEFAULT_ZERO" -> uiText("pricing.noMarkupBasis")
                saleMode == "COST_PLUS" -> uiText("pricing.markup")
                saleMode == "CARD" -> uiText("pricing.endpointCard")
                else -> uiText("pricing.noSale")
            })
            else if (tariff != null && rates.discount != null && !sale.ready) add(missingRate(uiText("pricing.customer"), sale))
            if (purchaseReady && sale.currency != null && sale.currency != purchase.currency) add(uiText("pricing.profit"))
        }
        return Endpoint(id, priority, !route.native, source, cost["cardId"] as String?, purchaseReady,
            purchase.currency, purchase.amount, saleMode,
            tariff?.versions?.get("cardId") as String?, saleReady, sale.currency, sale.amount, profit, reasons, admission)
    }

    private fun missingRate(side: String, estimate: Estimate): String {
        val issue = estimate.issue ?: return uiText("pricing.noRate", side)
        return when {
            issue.startsWith("missing_rate_") -> uiText("pricing.missingRate", side, issue.removePrefix("missing_rate_"))
            issue == "missing_video_resolution" -> uiText("pricing.videoRate", side)
            else -> uiText("pricing.usage", side)
        }
    }
}
