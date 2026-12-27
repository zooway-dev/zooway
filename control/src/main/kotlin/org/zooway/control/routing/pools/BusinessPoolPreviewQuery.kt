package org.zooway.control.routing.pools

import org.zooway.common.i18n.uiText
import org.zooway.common.access.BusinessPool
import org.zooway.common.access.BusinessPoolGrants
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.common.routing.ChannelRouting
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.observability.store.requestHistoryDays
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Repository
internal class BusinessPoolPreviewQuery(private val db: JdbcTemplate) {
    fun list() = db.businessPools()

    /** Preview and save must check the same published members and permission to route by purchase prices. */
    fun validate(mayUsePurchasePrice: Boolean, pool: BusinessPoolConfig): Set<String> {
        if (pool.teamId != null && pool.groupId != null) badInput("Select either a team or a customer group")
        if (pool.teamId != null && !exists("SELECT 1 FROM account_team WHERE id=? AND NOT deleted", pool.teamId)) badInput("Unknown team")
        if (pool.groupId != null && !exists("SELECT 1 FROM pricing_group WHERE id=? AND NOT deleted", pool.groupId)) badInput("Unknown customer group")
        if (pool.businessId != null && !BusinessPool.validBusinessId(pool.businessId)) badInput("Invalid business identifier")
        val published = published(pool.publicModel, pool.api)
        if (published.isEmpty()) badInput("Unknown model or unpublished API")
        if (pool.endpoints.distinct().size != pool.endpoints.size || !published.containsAll(pool.endpoints))
            badInput("Pool endpoints must be distinct members of this model and API")
        pool.routing?.let { policy ->
            if (policy.priceBasis() == ChannelRouting.PriceBasis.PURCHASE && !mayUsePurchasePrice) forbidden()
            if (pool.endpoints.size > 512 || policy.members() == null || !pool.endpoints.containsAll(policy.members().keys) ||
                policy.members().values.any { it == null || it.priority() !in 0..1000 || it.weight() !in 0.001..1000.0 } ||
                listOf(policy.ttft(), policy.price(), policy.busy()).any { it !in 0.0..1000.0 })
                badInput("Invalid pool member, priority, selection weight or metric weight")
        }
        return published
    }

    private fun exists(query: String, id: Any) = db.queryForObject("SELECT EXISTS($query)", Boolean::class.java, id) == true

    fun published(model: String, api: String) = db.queryForList("""SELECT endpoint_id FROM $AVAILABLE_ENDPOINTS available
        JOIN catalog_publication_endpoint link USING(public_model,endpoint_id)
        JOIN catalog_publication p USING(public_model)
        WHERE public_model=? AND ?=ANY(protocols) AND NOT link.deleted
        ORDER BY array_position(ARRAY(SELECT jsonb_array_elements_text(p.api_endpoints::jsonb -> ?::text)),endpoint_id::text),
            link.route_order,endpoint_id""", String::class.java, model, api, api).filterNotNull().toSet()

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun preview(mayUsePurchasePrice: Boolean, id: UUID, pool: BusinessPoolConfig): Map<String, Any?> {
        val members = validate(mayUsePurchasePrice, pool)
        val all = db.businessPools()
        val previous = all.find { it.id() == id }
        val rows = all.filter { it.publicModel() == pool.publicModel && it.api() == pool.api ||
            previous != null && it.publicModel() == previous.publicModel() && it.api() == previous.api() }
        val others = rows.filterNot { it.id() == id }
        if (others.any { it.publicModel() == pool.publicModel && it.api() == pool.api &&
                it.teamId() == pool.teamId && it.groupId() == pool.groupId && it.businessId() == pool.businessId })
            badInput(uiText("routing.duplicate"))
        val draft = BusinessPool(id, pool.teamId, pool.groupId, pool.publicModel, pool.api, pool.businessId, pool.endpoints, pool.routing)
        // Member preferences only change weights. Pool grants and ordering do not depend on those weights.
        val before = BusinessPoolGrants(rows, emptyList())
        val after = BusinessPoolGrants(others + draft, emptyList())
        val configured = (rows + draft).mapTo(hashSetOf()) { it.businessId() }
        val otherId = generateSequence(1) { it + 1 }.map { "unconfigured-$it" }.first { it !in configured }
        val audience = audience(pool)
        fun sample(kind: String, business: String?) = mapOf("kind" to kind, "businessId" to business,
            "before" to match(before, pool, audience, business, members), "after" to match(after, pool, audience, business, members))
        val samples = listOf(sample("draft", pool.businessId), sample("other", otherId), sample("legacy", null))
        val now = Instant.now()
        fun newlyDenied(target: Audience) = match(before, pool, target, null, members).allowed &&
            !match(after, pool, target, null, members).allowed
        val counts = impact(recentCalls(pool, now), ::newlyDenied)
        // Moving a default removes coverage at its old address. A stale old publication must not prevent repairing it.
        val prior = previous?.takeIf { it.businessId() == null && (it.publicModel() != pool.publicModel ||
            it.api() != pool.api || it.teamId() != pool.teamId || it.groupId() != pool.groupId) }?.let {
            val old = BusinessPoolConfig(it.publicModel(), it.api(), it.endpoints(), it.teamId(), it.groupId())
            val oldMembers = published(old.publicModel, old.api)
            fun lost(target: Audience) = oldMembers.isNotEmpty() && match(before, old, target, null, oldMembers).allowed &&
                !match(after, old, target, null, oldMembers).allowed
            val hits = impact(recentCalls(old, now), ::lost)
            if (lost(audience(old)) || (hits.newlyDeniedCalls ?: 0L) > 0) mapOf("publicModel" to old.publicModel, "api" to old.api,
                "teamId" to old.teamId, "groupId" to old.groupId, "newlyDeniedCalls" to hits.newlyDeniedCalls,
                "unknownCalls" to hits.unknownCalls) else null
        }
        return mapOf("samples" to samples, "legacyCalls" to counts.legacyCalls, "unknownCalls" to counts.unknownCalls,
            "newlyDeniedCalls" to counts.newlyDeniedCalls, "platformDefaultLost" to newlyDenied(Audience(null, null)),
            "previousDefaultLost" to prior, "teamOverrideLost" to affectedOverride(pool, others, ::newlyDenied))
    }

    private data class Audience(val team: UUID?, val group: String?)
    private fun audience(pool: BusinessPoolConfig) = Audience(pool.teamId, pool.teamId?.let {
        db.queryForList("SELECT group_id FROM $CURRENT_TEAM_TERMS terms WHERE team_id=?", String::class.java, it).singleOrNull()
    } ?: pool.groupId)

    // A group default can intersect a team's own default down to zero, even before its first call.
    private fun affectedOverride(pool: BusinessPoolConfig, rows: List<BusinessPool>, lost: (Audience) -> Boolean): Boolean {
        if (pool.groupId == null || pool.businessId != null) return false
        val teams = rows.filter { it.publicModel() == pool.publicModel && it.api() == pool.api && it.businessId() == null }
            .mapNotNull { it.teamId() }
        if (teams.isEmpty()) return false
        return db.queryForList("SELECT team_id FROM $CURRENT_TEAM_TERMS t WHERE group_id=? AND team_id=ANY(?::uuid[])",
            UUID::class.java, pool.groupId, teams.toTypedArray()).any { lost(Audience(it, pool.groupId)) }
    }
    private data class Match(val allowed: Boolean, val scope: String, val poolId: UUID?, val endpoints: Collection<String>)

    private fun match(grants: BusinessPoolGrants, pool: BusinessPoolConfig, audience: Audience, business: String?, published: Set<String>): Match {
        // A group or platform sample has no more specific team override. A null team would match platform rules as team rules.
        val selection = grants.select(pool.publicModel, pool.api, audience.team ?: UUID(0, 0), audience.group, business)
            ?: return Match(true, "publication", null, published)
        val source = selection.source() ?: return Match(false, "none", null, emptyList())
        val endpoints = selection.endpoints().filter(published::contains)
        val scope = when {
            source.teamId() != null -> "team"
            source.groupId() != null -> "group"
            else -> "platform"
        }
        return Match(endpoints.isNotEmpty(), scope, source.id(), endpoints)
    }

    private data class Calls(val audience: Audience, val omitted: Long, val unknown: Long, val total: Long)
    private data class Impact(val legacyCalls: Long?, val newlyDeniedCalls: Long?, val unknownCalls: Long)
    private fun impact(rows: List<Calls>, lost: (Audience) -> Boolean): Impact {
        val unknown = rows.sumOf { it.unknown }
        if (unknown > 0 && rows.all { it.unknown == it.total }) return Impact(null, null, unknown)
        return Impact(rows.sumOf { it.omitted }, rows.sumOf { if (it.omitted > 0 && lost(it.audience)) it.omitted else 0L }, unknown)
    }

    /** Count finished requests once across retries. Before route selection the incoming header is not persisted. */
    private fun recentCalls(pool: BusinessPoolConfig, to: Instant): List<Calls> {
        val from = to.minusSeconds(86400)
        val apis = mutableSetOf(pool.api)
        val chat = ChatApi.entries.find { it.profile == pool.api }
        if (chat != null) apis.add(chat.path)
        if (chat == ChatApi.GEMINI) GeminiAction.entries.forEach { apis.add("${chat.path}/${it.wire}") }
        if (pool.api == "openai-batch") apis.add("batches")
        val args = mutableMapOf<String, Any>("from" to Timestamp.from(from), "to" to Timestamp.from(to),
            "model" to pool.publicModel, "apis" to apis)
        val days = requestHistoryDays(db, from, to, args)
        val audience = when {
            pool.teamId != null -> { args["team"] = pool.teamId.toString(); "AND r.team_id=:team" }
            pool.groupId != null -> { args["groupId"] = pool.groupId; "AND terms.group_id=:groupId" }
            else -> ""
        }
        // A delivery endpoint alone does not identify the public model. Keep unassigned calls out of the legacy count.
        return NamedParameterJdbcTemplate(db).query("""SELECT t.id,terms.group_id,count(*) AS total,
                count(*) FILTER (WHERE r.public_model=:model AND r.route_stats<>'{}' AND NOT EXISTS (
                    SELECT FROM jsonb_each(r.route_stats) route WHERE coalesce(route.value->>'businessId','')<>'')) AS omitted,
                count(*) FILTER (WHERE r.public_model='' OR r.route_stats='{}') AS unknown
            FROM report_model_request r LEFT JOIN account_team t ON t.id::text=r.team_id AND NOT t.deleted
            LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=t.id
            WHERE $days AND r.finished AND NOT r.deleted AND r.occurred_at>=:from AND r.occurred_at<:to
                AND r.public_model IN (:model,'') AND r.api IN (:apis) $audience
            GROUP BY t.id,terms.group_id""", args) { row, _ ->
            Calls(Audience(row.getObject("id", UUID::class.java), row.getString("group_id")),
                row.getLong("omitted"), row.getLong("unknown"), row.getLong("total"))
        }
    }
}
