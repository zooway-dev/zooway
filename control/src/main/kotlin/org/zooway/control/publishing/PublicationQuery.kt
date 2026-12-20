package org.zooway.control.publishing

import org.zooway.common.i18n.uiText
import org.zooway.control.http.validationMessage
import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.TEAM_PUBLICATION_AUDIENCE
import org.zooway.control.catalog.catalogProfiles
import org.zooway.control.catalog.catalogProtocols
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.inboundProtocols
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

@Component
internal class PublicationQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val reads = catalogRead(transactions)

    fun <T : Any> snapshot(read: () -> T): T = reads.execute { read() }

    fun audienceCount(groups: Array<String>) = db.queryForObject(
        "SELECT count(*) FROM pricing_group WHERE id=ANY(?::text[]) AND NOT deleted", Int::class.java, groups)

    fun validateRoutes(model: String, routes: Map<String, List<String>>, endpoints: List<PublishedEndpoint>) {
        val ids = endpoints.map { it.endpointId }
        val supported = if (ids.isEmpty()) emptyMap() else db.query(
            "SELECT id,model_id,protocols,protocol_conversions FROM catalog_endpoint WHERE NOT deleted AND id IN (${ids.joinToString { "?" }})",
            { r, _ ->
                val id = r.getString("id")
                if (r.getString("model_id") != model) throw ControlProblem(HttpStatus.CONFLICT, "PUBLICATION_ENDPOINT_MODEL_MISMATCH",
                    "endpoints[${ids.indexOf(id)}].endpointId", uiText("catalog.endpointMismatch", id, model))
                id to inboundProtocols(catalogProtocols(r.getArray("protocols")), catalogProfiles(r.getString("protocol_conversions")))
            }, *ids.toTypedArray()).toMap()
        if (supported.size != ids.size) badInput("Unknown or retired publication endpoint")
        for ((api, candidates) in routes) {
            if (api == BEDROCK_CONVERSE || api != label(api, 128).lowercase()) badInput("Use a public protocol ID")
            if (candidates.distinct().size != candidates.size || candidates.any { api !in supported[it].orEmpty() })
                badInput(validationMessage("field.candidates", api))
        }
    }

    fun prepaid(team: UUID, model: String, endpoint: String): Map<String, Any?> {
        // Read the draft as well as its effective route so operators can price it before making it available.
        return db.queryForList("""SELECT e.provider_id,e.model_id=p.model_id AS same_model,
            'openai-batch'=ANY(e.protocols) AS native_batch,m.context_window,m.max_output_tokens,
            p.active,e.enabled,'openai-batch'=ANY(e.approved_protocols) AS approved,
            EXISTS(SELECT FROM catalog_publication_endpoint l WHERE l.public_model=p.public_model AND l.endpoint_id=e.id AND NOT l.deleted) AS linked,
            (p.api_endpoints::jsonb='{}'::jsonb OR jsonb_exists(p.api_endpoints::jsonb->'openai-batch',e.id)) IS TRUE AS routed,
            (p.public_model=ANY(team.granted_models) AND $TEAM_PUBLICATION_AUDIENCE) AS team_access,
            g.team_id IS NOT NULL AS granted,team.billing_mode,w.currency,statement_timestamp() AS checked_at
            FROM account_team team CROSS JOIN catalog_publication p CROSS JOIN catalog_endpoint e
            JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
            JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
            JOIN catalog_provider s ON s.id=e.provider_id AND NOT s.deleted
            LEFT JOIN $CURRENT_TEAM_TERMS t ON t.team_id=team.id
            LEFT JOIN billing_wallet w ON w.team_id=team.id AND NOT w.deleted
            LEFT JOIN catalog_prepaid_batch_grant g ON g.team_id=team.id AND g.public_model=p.public_model AND g.endpoint_id=e.id AND NOT g.deleted
            WHERE team.id=? AND p.public_model=? AND e.id=? AND NOT team.deleted AND NOT p.deleted AND NOT e.deleted""",
            team, model, endpoint).singleOrNull() ?: missing()
    }
}
