package org.zooway.control.pricing.preview

import org.zooway.common.i18n.uiText
import org.zooway.common.access.BusinessPoolGrants
import org.zooway.control.routing.pools.businessPools
import org.zooway.control.accounts.teams.poolPreferences
import org.zooway.control.catalog.CONFIGURED_TEAM_MODELS
import org.zooway.control.accounts.store.AUTO_DIAGNOSTIC_TEAM_IDS
import org.zooway.control.accounts.store.CONTRACT_TEAM
import org.zooway.control.catalog.TEAM_PUBLICATION_AUDIENCE
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.catalogRoutes
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.teamBatchEndpoints
import org.zooway.control.config.CONFIGURED_PERSONAL_MODELS
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.config.site.PERSONAL_SIGNUP_MODELS
import org.zooway.control.http.badInput
import org.zooway.control.pricing.TeamTerms
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
internal class PricingPreviewQuery(private val db: JdbcTemplate, tx: TransactionTemplate, settings: ControlDatabaseSettings) {
    private val reads = catalogRead(tx)
    private val personalCurrency = settings.personalWalletCurrency

    fun <T : Any> snapshot(read: () -> T): T = reads.execute { read() }

    fun catalogRevision(): String? = db.query("SELECT revision::text FROM catalog_global_policy WHERE id=1 AND NOT deleted",
        { row, _ -> row.getString(1) }).singleOrNull()

    fun grantBasis(team: UUID): String = db.query("""SELECT t.last_update_time,c.revision
        FROM account_team t CROSS JOIN catalog_global_policy c
        WHERE t.id=? AND NOT t.deleted AND t.expires_at>statement_timestamp()
          AND $CONTRACT_TEAM AND c.id=1 AND NOT c.deleted""",
        { row, _ -> "${row.getTimestamp(1).toInstant()}/${row.getLong(2)}" }, team)
        .singleOrNull() ?: badInput(uiText("pricing.grantTeam"))

    data class Subject(val configured: Set<String>, val granted: Set<String>, val conversion: Boolean,
                       val prepaid: Boolean, val currency: String?, val autoDiagnosticAccess: Boolean = false)

    fun subject(team: UUID?): Subject {
        if (team == null) return db.query("""SELECT coalesce((SELECT default_personal_models FROM $CONFIGURED_PERSONAL_MODELS s),'{}') || scope.models,
            $PERSONAL_SIGNUP_MODELS || scope.models FROM (SELECT ARRAY(SELECT public_model::text FROM catalog_publication
                WHERE open_to_all_teams AND NOT deleted) AS models) scope""") { row, _ ->
            Subject((row.getArray(1).array as Array<*>).filterIsInstance<String>().toSet(),
                (row.getArray(2).array as Array<*>).filterIsInstance<String>().toSet(), false, true, personalCurrency)
        }.singleOrNull() ?: Subject(emptySet(), emptySet(), false, true, personalCurrency)
        return db.query("""SELECT ARRAY(SELECT m.model FROM $CONFIGURED_TEAM_MODELS m WHERE m.team_id=t.id),
            t.allow_protocol_conversion,t.billing_mode='PREPAID',
            CASE WHEN t.billing_mode='PREPAID' THEN w.currency WHEN t.credit_limit>=0 THEN t.credit_currency END,
            t.id IN $AUTO_DIAGNOSTIC_TEAM_IDS
            FROM account_team t LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted
            WHERE t.id=? AND NOT t.deleted""",
            { row, _ ->
                val models = (row.getArray(1).array as Array<*>).filterIsInstance<String>().toSet()
                Subject(models, models, row.getBoolean(2), row.getBoolean(3), row.getString(4), row.getBoolean(5))
            }, team).singleOrNull() ?: badInput(uiText("pricing.team"))
    }

    fun pools(team: UUID?) = BusinessPoolGrants(db.businessPools(), team?.let { db.poolPreferences(it) }.orEmpty())

    data class Publication(val active: Boolean, val audience: Boolean, val order: Map<String, List<String>>)

    /** Audience rules use the projected terms. Publications and endpoint approvals are the current snapshot. */
    fun publications(names: Set<String>, terms: TeamTerms): Map<String, Publication> = db.query("""
        SELECT p.public_model,p.active,$TEAM_PUBLICATION_AUDIENCE IS TRUE,p.api_endpoints FROM catalog_publication p
        CROSS JOIN (VALUES (?::text,?::text[])) t(group_id,tags)
        WHERE p.public_model=ANY(?::text[]) AND NOT p.deleted""", { row, _ ->
        row.getString(1) to Publication(row.getBoolean(2), row.getBoolean(3), catalogRoutes(row.getString(4)))
    }, terms.groupId, terms.tags.toTypedArray(), names.toTypedArray()).toMap()

    data class Route(val endpoint: String, val api: String, val native: Boolean, val provider: String,
                     val contextWindow: Long, val maxOutput: Long, val outboundModel: String, val hasMediaLimits: Boolean)

    fun routes(names: Set<String>): Map<String, List<Route>> = db.query("""
        SELECT a.public_model,a.endpoint_id,p.api,p.api=ANY(e.protocols),e.provider_id,m.context_window,m.max_output_tokens,
            coalesce(nullif(e.provider_endpoint_id,''),nullif(e.upstream_model,''),m.model_code),jsonb_exists(e.prepaid_media_limits,p.api)
        FROM $AVAILABLE_ENDPOINTS a JOIN catalog_endpoint e ON e.id=a.endpoint_id
        JOIN catalog_publication_endpoint l USING(public_model,endpoint_id)
        JOIN catalog_model m ON m.id=e.model_id
        CROSS JOIN LATERAL unnest(a.protocols) p(api)
        WHERE a.public_model=ANY(?::text[]) AND NOT l.deleted
        ORDER BY a.public_model,p.api,l.route_order,a.endpoint_id""", { row, _ ->
        row.getString(1) to Route(row.getString(2), row.getString(3), row.getBoolean(4), row.getString(5),
            row.getLong(6), row.getLong(7), row.getString(8), row.getBoolean(9))
    }, names.toTypedArray()).groupBy({ it.first }, { it.second })

    fun batchAllowed(team: UUID, model: String): Set<String> =
        db.query(teamBatchEndpoints("?", "?"), { row, _ -> row.getString(1) }, team, model).toSet()
}
