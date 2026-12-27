package org.zooway.control.billing.reports

import org.zooway.common.i18n.uiText
import org.zooway.common.access.ModelKeyFormat
import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.accounts.store.DIAGNOSTIC_TEAM_IDS
import org.zooway.control.catalog.CatalogLabels
import org.zooway.control.config.DeploymentTime
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

private typealias CostRow = Map<String,Any?>

// A refusal before execution is evidence of zero spend, even without a price card.
internal const val MISSING_PURCHASE_PRICE = """a.purchase_status='priced' AND a.purchase_quote->>'priceSource'='DEFAULT_ZERO'
    AND a.purchase_quote->>'reason' IS DISTINCT FROM 'rejected_before_execution'"""

private val zero = BigDecimal.ZERO

private fun CostRow.money(field: String) = this[field] as? BigDecimal ?: zero
private fun CostRow.missingPrices() = this["missing_prices"] as? Long ?: 0L
private fun CostRow.purchaseTotal() = money("cost").takeIf { missingPrices() == 0L }

private fun ratio(value: BigDecimal, total: BigDecimal) = if (total.signum()==0) null
    else value.divide(total,6,RoundingMode.HALF_UP).stripTrailingZeros()

private fun percent(value: BigDecimal,total: BigDecimal) = ratio(value.movePointRight(2),total)?.setScale(2,RoundingMode.HALF_UP)

internal data class CostSelection(val teamId: UUID? = null, val publicModel: String? = null,
    val keyTag: String? = null, val window: HistoryWindow? = null)

@Component
internal class CostAnalyticsQuery(private val db: NamedParameterJdbcTemplate) {
    fun overview(range: String,tier: String?,billingMode: String?,currency: String,now: Instant=Instant.now(),
                 orgTeamId: UUID? = null, selection: CostSelection = CostSelection()): Map<String,Any?> {
        val to = selection.window?.to ?: now
        val zone = DeploymentTime.zone
        val end = to.atZone(zone).toLocalDate()
        val from = selection.window?.from ?: when(range) {
            "24h" -> to.minus(Duration.ofDays(1))
            "7d" -> to.minus(Duration.ofDays(7))
            "30d" -> to.minus(Duration.ofDays(30))
            "month" -> end.withDayOfMonth(1).atStartOfDay(zone).toInstant()
            else -> badInput("Invalid cost analytics range")
        }
        if (tier!=null && tier !in setOf("KA","GROWTH","LONGTAIL")) badInput("Invalid customer tier")
        if (billingMode!=null && billingMode !in setOf("PREPAID","POSTPAID")) badInput("Invalid billing mode")
        if (currency.length!=3 || currency.any { it !in 'A'..'Z' }) badInput("Invalid cost currency")
        val duration = Duration.between(from,to)
        val windowDays = duration.seconds.toBigDecimal().divide(BigDecimal("86400"),9,RoundingMode.HALF_UP)
        val previous = if (selection.window == null && range=="month") from.atZone(zone).minusMonths(1).toInstant() else from-duration
        // An explicit window has already passed the 93-day limit. Include its comparison period for the delta.
        val window = HistoryWindow.require(previous,to,188)
        val args = mutableMapOf<String,Any?>("from" to HistoryWindow.sqlBound(from),"to" to window.toSql,"previous" to window.fromSql,
            "currency" to currency,"tier" to tier,"mode" to billingMode,"zone" to DeploymentTime.postgresZone)
        if (orgTeamId != null) {
            // A retired team is still a valid selection for historical reports.
            if (db.queryForObject("SELECT EXISTS(SELECT FROM account_team WHERE id=:id)",
                    mapOf("id" to orgTeamId), Boolean::class.java) != true) missing()
            args["orgTeamId"] = orgTeamId
            args["orgFrom"] = "$orgTeamId/"
            args["orgUntil"] = "${orgTeamId}0"
            args["ancestor"] = "/$orgTeamId/"
        }
        val filters = mutableListOf<String>()
        if (tier != null) filters += "tier=:tier"
        if (billingMode != null) filters += "billing_mode=:mode"
        selection.teamId?.let { args["teamId"] = it; filters += "team_id=:teamId" }
        selection.publicModel?.let { args["model"] = it; filters += "model=:model" }
        selection.keyTag?.let {
            if (!ModelKeyFormat.validTag(it)) badInput(uiText("cost.tag"))
            args["keyPrefix"] = ModelKeyFormat.PREFIX + it + "-"
            // ModelKeyFormat.masked keeps four random characters on each side of the mask. Match the whole tag,
            // including internal hyphens, without interpreting a random hyphen as a tag delimiter.
            filters += "starts_with(key_prefix,:keyPrefix) AND length(key_prefix)=length(:keyPrefix)+12"
        }
        val where = (listOf("(currency=:currency OR currency IS NULL)")+filters).joinToString(" AND ")
        val weeks = db.jdbcTemplate.historyWeeks(window)
        val grouped = db.queryForList(query(where,weeks,orgTeamId != null),args).groupBy { it["dimension"] as String }
        fun rows(name: String) = grouped[name].orEmpty().filter { it["current_period"] == true }
        fun userGroup(row: CostRow) = listOf(row["team_id"],row["version_id"],row["parent_name"],row["user_id"])
        val modelCounts = rows("user_model").groupBy(::userGroup)
        val teams = byTeam(rows("team"), windowDays)
        val users = rows("user").map { row ->
            val top = modelCounts[userGroup(row)]?.maxWithOrNull(compareBy<CostRow>{ it["requests"] as Long }.thenBy { it["model"]?.toString() })
            metrics(row)+organization(row)+mapOf("userId" to row["user_id"],"user" to row["login"],"teamId" to row["team_id"],
                "teamName" to row["team_name"],"tier" to row["team_tier"],"keyCount" to row["keys"],"tokens" to (row["tokens"] ?: -1),
                "topModel" to top?.get("model"),"topTrialModel" to top?.get("trial_model"))
        }.sortedByDescending { it.money("revenue") }
        val keys = rows("key").map { row ->
            val id = row["key_id"]?.takeUnless { it.toString() == UNASSIGNED_UUID }
            val playground = row["playground"] == true
            val name = when {
                playground -> uiText("cost.playground")
                id == null -> uiText("cost.unassigned")
                else -> row["key_name"] ?: uiText("cost.missing")
            }
            metrics(row) + organization(row) + mapOf("teamId" to row["team_id"], "teamName" to row["team_name"], "user" to row["login"],
                "keyId" to id, "keyName" to name, "keyPrefix" to if (playground) null else row["key_prefix"],
                "playground" to playground, "deleted" to row["key_deleted"], "expired" to row["key_expired"],
                "tokens" to (row["tokens"] ?: -1))
        }.sortedByDescending { it.money("revenue") }
        val models = rows("model").map { row ->
            val amounts = metrics(row)
            val profit = amounts["profit"] as? BigDecimal
            amounts + mapOf("publicModel" to row["model"], "trialModel" to row["trial_model"], "pricingMode" to row["price_mode"],
                "inverted" to profit?.let { it.signum() < 0 },
                "alert" to profit?.takeIf { it.signum() < 0 }?.let { uiText("cost.over", it.abs().stripTrailingZeros().toPlainString(), currency) })
        }.sortedByDescending { it.money("revenue") }
        val total = rows("total").singleOrNull().orEmpty()
        val summary = metrics(total)
        val previousRevenue = grouped["total"]?.firstOrNull { it["current_period"]==false }?.money("revenue")
        val revenue = total.money("revenue")
        val costs = total.purchaseTotal()
        val byTier = teams.groupBy { it["tier"] as? String }.map { (name,group) ->
            val amount = group.sumOf { it.money("revenue") }
            mapOf("tier" to name,"label" to name,"teams" to group.distinctBy { it["id"] }.size,"revenue" to amount,"sharePct" to percent(amount,revenue))
        }
        val names = providerNames(rows("provider"))
        val providers = rows("provider").map { row ->
            val cost = row.purchaseTotal()
            val tokens = row["purchase_tokens"] as? BigDecimal
            mapOf("providerId" to row["provider"],"providerName" to names[row["provider"]],"endpoints" to row["endpoint_names"],
                "requests" to row["attempts"],"defaultZeroAttempts" to row.missingPrices(),
                "cost" to cost,"sharePct" to if (cost != null && costs != null) percent(cost,costs) else null,
                "tokens" to (tokens ?: -1),"avgCostPer1k" to if (cost != null && tokens != null) ratio(cost.movePointRight(3),tokens) else null)
        }.sortedByDescending { it.money("cost") }
        val trend = rows("day").associateBy { it["day"].toString() }
        val days = generateSequence(from.atZone(zone).toLocalDate()) { it.plusDays(1) }
            .takeWhile { it.atStartOfDay(zone).toInstant()<to }.map { day -> metrics(trend[day.toString()].orEmpty())+("day" to day) }.toList()
        val top3 = teams.filter { it["tier"]=="KA" }.groupBy { it["id"] }.values
            .map { group -> group.sumOf { it.money("revenue") } }.sortedDescending().take(3).sumOf { it }
        val scope = if (orgTeamId == null) emptyMap() else mapOf("orgTeamId" to orgTeamId)
        return scope + mapOf("orgAttribution" to "historical","currency" to currency,"from" to from,"to" to to,"timeZone" to zone.id,"dailyTrend" to days,"tierSummary" to byTier,
            "byTeam" to teams,"byUser" to users,"byKey" to keys,"byModelCost" to models,"byProviderCost" to providers,
            "summary" to summary+mapOf("purchaseCost" to costs,"grossProfit" to summary["profit"],"grossMarginPct" to summary["marginPct"],
                "revenueDeltaPct" to previousRevenue?.let { percent(revenue-it,it) },"cacheSavings" to total["cache_savings"],
                "kaTop3SharePct" to percent(top3,revenue),"runwayAlertCount" to teams.count { (it["runwayDays"] as? BigDecimal)?.let { d -> d<BigDecimal(3) }==true },
                "invertedModelCount" to models.count { (it["profit"] as? BigDecimal)?.signum()==-1 }))
    }

    // Resolve current display names once per report. Grouping and historical filters still use stable IDs.
    private fun providerNames(rows: List<CostRow>): Map<String,String> {
        if (rows.isEmpty()) return emptyMap()
        val labels = CatalogLabels()
        val ids = rows.map { it.getValue("provider") as String }.toTypedArray()
        return db.jdbcTemplate.query("""${labels.prefix}SELECT id,${labels.providerName} FROM catalog_provider
            WHERE NOT deleted AND id=ANY(?::text[])""", { rs, _ -> rs.getString(1) to rs.getString(2) },
            *labels.args.toTypedArray(), ids).toMap()
    }

    private fun organization(row: CostRow): CostRow = mapOf(
        "diagnosticTeam" to row["diagnostic_team"],
        "orgVersionId" to row["version_id"], "orgAttribution" to if (row["version_id"] == null) "missing" else "historical",
        "orgPath" to row["org_path"], "orgDepth" to row["org_depth"], "costCenter" to row["cost_center"],
        "parentTeamId" to row["parent_id"], "parentTeamName" to row["parent_name"], "active" to row["active"],
        "billingMode" to row["mode"])

    private fun byTeam(rows: List<CostRow>, windowDays: BigDecimal): List<CostRow> {
        // Name and path changes split historical allocations. The current wallet and its low-balance
        // notification still belong to a single team, so display the forecast only on its latest row.
        return rows.groupBy { it["team_id"] }.values.flatMap { versions ->
            val latest = versions.maxBy { it["last_accepted"] as Timestamp }
            val burn = ratio(versions.sumOf { it.money("revenue") }, windowDays)
            versions.map { team ->
                val available = if (team === latest && team["active"] == true && team["mode"] == "PREPAID")
                    team["available"] as? BigDecimal else null
                metrics(team) + organization(team) + mapOf(
                    "id" to team["team_id"], "name" to team["team_name"], "tier" to team["team_tier"],
                    "owner" to team["owners"], "activeKeys" to team["active_keys"], "pricingTag" to team["pricing_tag"],
                    "walletAvailable" to available, "dailyBurn" to burn.takeIf { team === latest },
                    "runwayDays" to if (available != null && burn != null && burn.signum()>0) ratio(available,burn) else null)
            }
        }.sortedByDescending { it.money("revenue") }
    }

    private fun metrics(row: CostRow): CostRow {
        val revenue = row.money("revenue")
        val cost = row.purchaseTotal()
        val pending = row["pending"] as? Long ?: 0L
        val profit = if (pending == 0L && cost != null) revenue - cost else null
        return mapOf("requests" to (row["requests"]?:0L),"revenue" to revenue,"cost" to cost,"profit" to profit,
            "marginPct" to profit?.let { percent(it,revenue) },"pending" to pending,"defaultZeroAttempts" to row.missingPrices())
    }

    /** Sales live on original bills, costs on attempts. The attempt clock still selects its accounting
     * window, but both sides use the acceptance timestamp for organizational attribution. */
    private fun query(where: String, weeks: String, organization: Boolean): String {
        // Bound the candidate scan by every location the selected department has occupied. Membership
        // is then checked on precisely the version in effect at acceptance, not any matching version.
        val subtree = if (organization) """org_teams AS (
            SELECT CAST(:orgTeamId AS uuid) AS id UNION SELECT v.team_id
            FROM (SELECT DISTINCT org_path FROM account_team_version
                WHERE team_id=:orgTeamId AND NOT deleted AND effective_at<:to) root
            JOIN account_team_version v ON v.org_path COLLATE "C" >= (root.org_path || :orgFrom)
                AND v.org_path COLLATE "C" < (root.org_path || :orgUntil) AND NOT v.deleted AND v.effective_at<:to), """ else ""
        val scope = if (organization) " AND r.team_id IN (SELECT id FROM org_teams)" else ""
        val scopedTeams = if (organization) "JOIN org_teams g ON g.id=t.id" else ""
        val member = if (organization) "WHERE facts.team_id=:orgTeamId OR strpos(h.org_path,:ancestor)>0" else ""
        return """WITH ${subtree}facts AS (
        SELECT r.request_id,nullif(r.team_id,'$UNASSIGNED_UUID') AS team_id,r.key_id,r.public_model AS model,r.accepted_at,r.accepted_at AS at,'sale' AS side,r.sale_status AS status,
            r.sale_currency AS currency,nullif(r.sale_amount,-1)+coalesce(x.amount,0) AS amount,r.sale_quote->>'mode' AS price_mode,
            NULL::text AS provider,NULL::text AS endpoint,NULL::numeric AS cache_savings,
            nullif(a.cache_hit,-1)::numeric+nullif(a.cache_miss,-1)+nullif(a.output_tokens,-1) AS tokens,
            false AS missing_price,true AS delivered_usage,NULL::text AS trial_model
        FROM billing_request r LEFT JOIN billing_attempt a ON a.ledger_week IN $weeks AND a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND a.attempt_id=r.delivered_attempt_id AND NOT a.deleted
        LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment WHERE request_id=r.request_id AND attempt_id='' AND NOT deleted) x ON true
        WHERE r.ledger_week IN $weeks AND r.accepted_at>=:previous AND r.accepted_at<:to AND NOT r.deleted AND $CUSTOMER_BILLING_ROW$scope
        UNION ALL
        SELECT a.request_id,nullif(r.team_id,'$UNASSIGNED_UUID'),r.key_id,coalesce(nullif(a.public_model,''),r.public_model),r.accepted_at,a.started_at,'purchase',a.purchase_status,
            a.purchase_currency,nullif(a.purchase_amount,-1)+coalesce(x.amount,0),NULL,a.provider_id,a.endpoint_id,
            nullif(a.cache_hit,-1)*(nullif(card.cache_miss,-1)-nullif(card.cache_hit,-1))*card.multiplier/1000000,
            nullif(a.cache_hit,-1)::numeric+nullif(a.cache_miss,-1)+nullif(a.output_tokens,-1),
            ($MISSING_PURCHASE_PRICE),
            r.sale_status='not_billable' AND r.sale_currency='' AND r.delivered_attempt_id=a.attempt_id,
            CASE WHEN r.sale_quote->>'reason'='site_trial' THEN coalesce(nullif(a.start_fact->>'model',''),nullif(a.finish_fact->>'model','')) END
        FROM billing_attempt a JOIN billing_request r ON r.ledger_week=a.ledger_week AND r.request_id=a.request_id AND NOT r.deleted
        LEFT JOIN pricing_card_version card ON card.version_id=(a.purchase_quote->>'cardVersion')::uuid
        LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment WHERE request_id=r.request_id AND attempt_id=a.attempt_id AND NOT deleted) x ON true
        WHERE a.ledger_week IN $weeks AND r.ledger_week IN $weeks AND a.started_at>=:previous AND a.started_at<:to AND NOT a.deleted$scope), team_info AS (
            SELECT t.id,NOT t.deleted AND t.expires_at>statement_timestamp() AS active,terms.group_id,
                CASE WHEN 'KA'=terms.group_id OR 'KA'=ANY(terms.tags) THEN 'KA'
                    WHEN 'GROWTH'=terms.group_id OR 'GROWTH'=ANY(terms.tags) THEN 'GROWTH' ELSE 'LONGTAIL' END AS tier,
                CASE WHEN t.billing_mode='PREPAID' AND w.currency=:currency THEN w.balance-w.reserved END AS available,
                (SELECT count(*) FROM account_api_key k WHERE k.team_id=t.id AND NOT k.deleted AND k.expires_at>:to) AS active_keys,
                (SELECT string_agg(u.login,', ' ORDER BY u.login) FROM $PORTAL_MEMBERS m JOIN account_user u ON u.id=m.user_id
                    WHERE m.team_id=t.id AND m.team_admin AND NOT m.deleted AND NOT u.deleted) AS owners
            FROM account_team t $scopedTeams LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id
            LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted), enriched AS (
            SELECT facts.*,bool_or(currency<>:currency AND facts.status='priced') OVER (PARTITION BY request_id) AS other_currency,
                h.version_id,h.org_path,h.snapshot->>'name' AS team_name,h.snapshot->>'billingMode' AS billing_mode,
                (h.snapshot->>'orgDepth')::int AS org_depth,h.snapshot->>'costCenter' AS cost_center,
                nullif(h.snapshot->>'parentTeamId','$UNASSIGNED_UUID') AS parent_id,parent.name AS parent_name,
                t.active,coalesce(t.tier,'LONGTAIL') AS tier,t.group_id,t.available,t.owners,t.active_keys,
                k.user_id,u.login,k.name AS key_name,k.key_prefix,k.playground,k.deleted AS key_deleted,
                k.expires_at<=CURRENT_TIMESTAMP AS key_expired,(at AT TIME ZONE :zone)::date AS day,at>=:from AS current_period
            FROM facts LEFT JOIN team_info t ON t.id=facts.team_id
            LEFT JOIN LATERAL (SELECT version_id,org_path,snapshot FROM account_team_version
                WHERE team_id=facts.team_id AND effective_at<=facts.accepted_at AND NOT deleted
                ORDER BY effective_at DESC,version_id DESC LIMIT 1) h ON true
            LEFT JOIN LATERAL (SELECT snapshot->>'name' AS name FROM account_team_version
                WHERE team_id=nullif(h.snapshot->>'parentTeamId','$UNASSIGNED_UUID')::uuid
                    AND effective_at<=facts.accepted_at AND NOT deleted
                ORDER BY effective_at DESC,version_id DESC LIMIT 1) parent ON true
            LEFT JOIN account_api_key k ON k.id=facts.key_id AND facts.key_id<>'$UNASSIGNED_UUID' AND k.team_id=facts.team_id LEFT JOIN account_user u ON u.id=k.user_id
            $member
        ) SELECT CASE WHEN grouping(day)=0 THEN 'day' WHEN grouping(user_id)=0 AND grouping(model)=0 THEN 'user_model'
            WHEN grouping(user_id)=0 THEN 'user' WHEN grouping(key_id)=0 THEN 'key'
            WHEN grouping(team_id)=0 THEN 'team' WHEN grouping(model)=0 THEN 'model'
            WHEN grouping(provider)=0 THEN 'provider' ELSE 'total' END AS dimension,
            current_period,day,team_id,user_id,key_id,model,provider,max(team_name) AS team_name,max(login) AS login,max(tier) AS team_tier,
            team_id IN $DIAGNOSTIC_TEAM_IDS AS diagnostic_team,
            version_id,parent_name,max(org_path) AS org_path,max(org_depth) AS org_depth,max(cost_center) AS cost_center,
            max(parent_id)::uuid AS parent_id,bool_or(active) AS active,max(accepted_at) AS last_accepted,
            max(key_name) AS key_name,max(key_prefix) AS key_prefix,bool_or(playground) AS playground,
            bool_or(key_deleted) AS key_deleted,bool_or(key_expired) AS key_expired,
            max(billing_mode) AS mode,max(available) AS available,max(active_keys) AS active_keys,max(owners) AS owners,max(group_id) AS pricing_tag,
            count(DISTINCT request_id) AS requests,count(*) FILTER(WHERE side='purchase') AS attempts,
            count(DISTINCT key_id) FILTER (WHERE key_id<>'$UNASSIGNED_UUID') AS keys,string_agg(DISTINCT endpoint,', ' ORDER BY endpoint) AS endpoint_names,
            string_agg(DISTINCT price_mode,', ' ORDER BY price_mode) AS price_mode,
            sum(amount) FILTER(WHERE status='priced' AND side='sale') AS revenue,sum(amount) FILTER(WHERE status='priced' AND side='purchase') AS cost,
            count(*) FILTER(WHERE missing_price) AS missing_prices,
            CASE WHEN count(trial_model)=count(*) AND min(trial_model)=max(trial_model) THEN min(trial_model) END AS trial_model,
            sum(tokens) FILTER(WHERE delivered_usage) AS tokens,sum(tokens) FILTER(WHERE side='purchase') AS purchase_tokens,
            sum(cache_savings) FILTER(WHERE status='priced') AS cache_savings,
            count(*) FILTER(WHERE status NOT IN ('priced','not_billable') OR other_currency) AS pending
        FROM enriched WHERE $where GROUP BY current_period,GROUPING SETS((),(day),(team_id,version_id,parent_name),
            (team_id,version_id,parent_name,key_id),(team_id,version_id,parent_name,user_id),
            (team_id,version_id,parent_name,user_id,model),(model),(provider))
        HAVING (grouping(provider)=1 OR provider IS NOT NULL) AND (grouping(model)=1 OR model IS NOT NULL)
            AND (grouping(team_id)=1 OR team_id IS NOT NULL) AND (grouping(user_id)=1 OR user_id IS NOT NULL)"""
    }
}
