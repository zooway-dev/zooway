package org.zooway.control.pricing.preview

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
            reasons += if (ctx.input.teamId == null) "未加入新用户默认模型" else "团队未授权此模型"
        if (publication?.active != true) reasons += "模型未上架或已下架"
        else {
            if (!publication.audience) reasons += "客户组与合同标签均不在上架受众中"
            if (routes.isEmpty()) reasons += "没有已发布且校验通过的接入点"
        }
        if (reasons.isNotEmpty() || name !in ctx.subject.granted)
            return Model(name, false, reasons.ifEmpty { listOf("当前注册规则不会授予此模型") })

        val byApi = routes.groupBy { it.api }
        val protocols = ctx.input.protocol()?.let { listOf(it) } ?: byApi.keys.toList()
        val selection = protocols.map { api ->
            select(ctx, name, api, byApi[api].orEmpty(), publication?.order?.get(api))
        }
        val ids = selection.flatMap { it.routes }.map { it.endpoint }.toSet()
        val rates = pricing.previewRates(ctx.terms, name, ids, ctx.at)
        val rule = rates.rule
        if (rule == null) reasons += "没有生效且匹配的对客报价规则"
        else if (rates.discount == null) reasons += "客户组折扣尚未生效"
        val apis = selection.map { selected ->
            val endpoints = selected.routes.map { route -> quote(ctx, name, rates, route, selected.priority(route)) }
            val issues = selected.reasons.toMutableList()
            if (selected.api in prepaidChatApis && endpoints.size > 1 && endpoints.any { it.admissionIssues.isNotEmpty() }) {
                if (endpoints.mapNotNull { it.currency }.distinct().size > 1) issues += "候选渠道的对客币种不同，无法统一预授权"
                else issues += "文本预授权需覆盖全部候选渠道，请处理下方准入缺项"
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
        if (published.isEmpty()) return Selection(api, null, emptyList(), listOf("协议未发布或尚未通过校验"))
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
                add(if (ctx.input.businessId == null) "未传业务 ID 且没有匹配的默认业务池" else "没有匹配此业务 ID 的业务池")
            if (allowed.isEmpty()) add(if (api == "openai-batch") "缺少预付批处理授权" else "团队未开启协议转换")
            else if (routes.isEmpty() && selected?.source() != null) add("业务池与已授权渠道没有交集")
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
            if (sample == null) add("示例用量与此协议不匹配，仅检查价格配置")
            if (missingWallet) add("团队缺少预付钱包")
            if (incompatible) add("对客报价币种与结算币种 $required 不匹配，无法预授权")
            if (source == "DEFAULT_ZERO") add("缺少生效采购价卡，账务按零计，实际成本未知")
            else if (!purchase.ready) add(missingRate("采购", purchase))
            if (rates.discount != null && tariff == null) add(when {
                rates.rule?.mode != "ENDPOINT_LIST" -> "规则指定的对客价卡尚未生效"
                cost["saleMode"] == "COST_PLUS" -> "成本加价币种与采购币种不匹配"
                cost["saleMode"] == "CARD" -> "接入点的对客价卡尚未生效"
                else -> "未绑定生效的接入点对客价格"
            })
            else if (tariff != null && rates.discount != null && !sale.ready) add(missingRate("对客", sale))
            if (purchaseReady && sale.currency != null && sale.currency != purchase.currency) add("币种不同，不折算毛利")
        }
        return Endpoint(id, priority, !route.native, source, cost["cardId"] as String?, purchaseReady,
            purchase.currency, purchase.amount, tariff?.versions?.get("saleBasis") as String?,
            tariff?.versions?.get("cardId") as String?, saleReady, sale.currency, sale.amount, profit, reasons, admission)
    }

    private fun missingRate(side: String, estimate: Estimate): String {
        val issue = estimate.issue ?: return "${side}缺少该协议的生效单价"
        return when {
            issue.startsWith("missing_rate_") -> "${side}缺少费项 " + issue.removePrefix("missing_rate_")
            issue == "missing_video_resolution" -> "${side}视频价格分档，请指定分辨率费项"
            else -> "${side}示例缺少此计量方式所需的用量，无法试算"
        }
    }
}
