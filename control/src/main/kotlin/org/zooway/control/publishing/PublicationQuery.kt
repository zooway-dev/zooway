package org.zooway.control.publishing

import org.zooway.common.i18n.uiText
import org.zooway.control.http.validationMessage
import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.TEAM_MODELS_IN_AUDIENCE
import org.zooway.control.catalog.catalogProfiles
import org.zooway.control.catalog.catalogProtocols
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.convertibleChatProtocols
import org.zooway.control.catalog.inboundProtocols
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

internal data class PublicationSpecs(
    val contextWindow: Long, val maxOutputTokens: Long, val inputModalities: Set<String>,
    val outputModalities: Set<String>, val capabilities: Set<String>,
) {
    fun common(other: PublicationSpecs) = PublicationSpecs(
        minOf(contextWindow, other.contextWindow), minOf(maxOutputTokens, other.maxOutputTokens),
        inputModalities intersect other.inputModalities, outputModalities intersect other.outputModalities,
        capabilities intersect other.capabilities)

    fun supportsText() = contextWindow > 0 && maxOutputTokens > 0 && "text" in inputModalities && "text" in outputModalities
}

internal data class PublicationRoutes(
    val links: List<PublishedEndpoint>, val providers: Map<String, String> = emptyMap(),
    val mixedRoutes: Map<String, PublicationSpecs> = emptyMap(),
)

private data class Candidate(
    val model: String, val provider: String, val native: Set<String>, val inbound: Set<String>, val approved: Set<String>,
    val enabled: Boolean, val deleted: Boolean, val specs: PublicationSpecs,
)

@Component
internal class PublicationQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val reads = catalogRead(transactions)

    fun <T : Any> snapshot(read: () -> T): T = reads.execute { read() }

    fun audienceCount(groups: Array<String>) = db.queryForObject(
        "SELECT count(*) FROM pricing_group WHERE id=ANY(?::text[]) AND NOT deleted", Int::class.java, groups)

    fun revision() = db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1 AND NOT deleted", Long::class.java)!!

    // Include old links even if disabled. A transient outage must not lower the contract used for comparison.
    private fun candidates(ids: Set<String>): Map<String, Candidate> = if (ids.isEmpty()) emptyMap() else db.query("""
        SELECT e.id,e.model_id,e.provider_id,e.protocols,e.protocol_conversions,e.approved_protocols,e.deleted,
            e.enabled AND e.validation_status='passed' AND NOT s.deleted AND NOT m.deleted AND NOT v.deleted AS available,
            m.context_window,m.max_output_tokens,m.input_modalities,m.output_modalities,m.capabilities
        FROM catalog_endpoint e JOIN catalog_model m ON m.id=e.model_id
        JOIN catalog_provider s ON s.id=e.provider_id JOIN catalog_vendor v ON v.id=m.vendor_id
        WHERE e.id=ANY(?::text[])""", { row, _ ->
        val native = catalogProtocols(row.getArray("protocols"))
        val inbound = inboundProtocols(native, catalogProfiles(row.getString("protocol_conversions")))
        val specs = PublicationSpecs(row.getLong("context_window"), row.getLong("max_output_tokens"),
            catalogProtocols(row.getArray("input_modalities")), catalogProtocols(row.getArray("output_modalities")),
            catalogProtocols(row.getArray("capabilities")))
        row.getString("id") to Candidate(row.getString("model_id"), row.getString("provider_id"), native, inbound,
            catalogProtocols(row.getArray("approved_protocols")), row.getBoolean("available"), row.getBoolean("deleted"), specs)
    }, ids.toTypedArray()).toMap()

    fun validateRoutes(model: String, routes: Map<String, List<String>>, endpoints: List<PublishedEndpoint>,
                       allowMixed: Boolean, active: SavedPublication?, previous: List<PublishedEndpoint>): PublicationRoutes {
        val ids = endpoints.map { it.endpointId }.toSet()
        val candidatesById = candidates(ids + previous.map { it.endpointId })
        val links = endpoints.mapIndexed { index, link ->
            val row = candidatesById[link.endpointId]?.takeUnless { it.deleted } ?: badInput("Unknown or retired publication endpoint")
            val expected = if (!allowMixed && row.model != model) model else link.modelId
            if (expected != null && row.model != expected)
                throw ControlProblem(HttpStatus.CONFLICT, "PUBLICATION_ENDPOINT_MODEL_MISMATCH",
                    "endpoints[$index].endpointId", uiText("catalog.endpointMismatch", link.endpointId, expected))
            link.copy(modelId = row.model)
        }
        for ((api, candidates) in routes) {
            if (api == BEDROCK_CONVERSE || api != label(api, 128).lowercase()) badInput("Use a public protocol ID")
            if (candidates.distinct().size != candidates.size || candidates.any { it !in ids || api !in candidatesById.getValue(it).inbound })
                badInput(validationMessage("field.candidates", api))
        }
        val providers = ids.associateWith { candidatesById.getValue(it).provider }
        val foreign = ids.filter { candidatesById.getValue(it).model != model }.toSet()
        if (active != null && active.model != model && previous.any { it.modelId != active.model })
            mixedConflict(uiText("catalog.mixedDowngrade", active.model))
        if (foreign.isEmpty()) return PublicationRoutes(links, providers)
        if (!routes.values.flatten().containsAll(foreign)) mixedConflict(uiText("catalog.mixedExplicit"))
        val mixed = routes.filterValues { order -> order.any(foreign::contains) }.mapValues { (api, order) ->
            if (api !in convertibleChatProtocols || order.all(foreign::contains)) mixedConflict(uiText("catalog.mixedAnchor", api))
            val specs = order.map { id ->
                val row = candidatesById.getValue(id)
                if (!row.enabled || api !in row.native || api !in row.approved || !row.specs.supportsText())
                    mixedConflict(uiText("catalog.mixedIneligible", id, api))
                row.specs
            }.reduce(PublicationSpecs::common)
            if (active != null) {
                val old = active.routes[api]?.takeIf { it.isNotEmpty() } ?: previous.map { it.endpointId }
                val promised = old.map { candidatesById.getValue(it).specs }.reduceOrNull(PublicationSpecs::common)
                if (active.model != model || promised != null && promised.common(specs) != promised)
                    mixedConflict(uiText("catalog.mixedDowngrade", api))
            }
            specs
        }
        return PublicationRoutes(links, providers, mixed)
    }

    private fun mixedConflict(message: String): Nothing =
        throw ControlProblem(HttpStatus.CONFLICT, "PUBLICATION_MIXED_MODEL_CONFLICT", "apiEndpoints", message)

    fun prepaid(team: UUID, model: String, endpoint: String): Map<String, Any?> {
        // Read the draft as well as its effective route so operators can price it before making it available.
        return db.queryForList("""SELECT e.provider_id,e.model_id=p.model_id AS same_model,
            'openai-batch'=ANY(e.protocols) AS native_batch,m.context_window,m.max_output_tokens,
            p.active,e.enabled,'openai-batch'=ANY(e.approved_protocols) AS approved,
            EXISTS(SELECT FROM catalog_publication_endpoint l WHERE l.public_model=p.public_model AND l.endpoint_id=e.id AND NOT l.deleted) AS linked,
            (p.api_endpoints::jsonb='{}'::jsonb OR jsonb_exists(p.api_endpoints::jsonb->'openai-batch',e.id)) IS TRUE AS routed,
            EXISTS(SELECT FROM $TEAM_MODELS_IN_AUDIENCE m WHERE m.team_id=team.id AND m.model=p.public_model) AS team_access,
            g.team_id IS NOT NULL AS granted,team.billing_mode,w.currency,statement_timestamp() AS checked_at
            FROM account_team team CROSS JOIN catalog_publication p CROSS JOIN catalog_endpoint e
            JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
            JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
            JOIN catalog_provider s ON s.id=e.provider_id AND NOT s.deleted
            LEFT JOIN billing_wallet w ON w.team_id=team.id AND NOT w.deleted
            LEFT JOIN catalog_prepaid_batch_grant g ON g.team_id=team.id AND g.public_model=p.public_model AND g.endpoint_id=e.id AND NOT g.deleted
            WHERE team.id=? AND p.public_model=? AND e.id=? AND NOT team.deleted AND NOT p.deleted AND NOT e.deleted""",
            team, model, endpoint).singleOrNull() ?: missing()
    }
}
