package org.zooway.control.catalog

import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.publication.OPEN_PUBLICATION_AUDIENCE
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

internal fun catalogRead(transactions: TransactionTemplate) = TransactionTemplate(transactions.transactionManager!!).apply {
    isReadOnly = true
    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
}

internal const val TEAM_PUBLICATION_AUDIENCE = """($OPEN_PUBLICATION_AUDIENCE
    OR t.group_id=ANY(p.group_ids) OR p.contract_tags && t.tags)"""

// Resolve the built-in identity by ID only. An explicit customer grant survives a temporary
// opening to everyone. Never copy the expanded list into a team's stored grants.
internal const val CONFIGURED_TEAM_MODELS = """(
    SELECT team.id AS team_id, g.model, sys.singleton IS TRUE AS diagnostic,
        sys.diagnostic_auto_grant IS TRUE AS auto_grant
    FROM account_team team
    LEFT JOIN operator_system_state sys ON sys.singleton AND sys.diagnostic_team_id=team.id
    CROSS JOIN LATERAL (
        SELECT unnest(team.granted_models)
        WHERE sys.singleton IS NULL OR (NOT sys.deleted AND NOT sys.diagnostic_auto_grant)
        UNION
        SELECT listed.public_model FROM catalog_publication listed
        WHERE NOT listed.deleted AND CASE WHEN sys.singleton THEN
            NOT sys.deleted AND sys.diagnostic_auto_grant AND NOT (listed.public_model=ANY(team.denied_models))
            ELSE listed.open_to_all_teams END
    ) g(model) WHERE NOT team.deleted)"""

// Upgraded diagnostic teams retain explicit grants (including static routes) and audience restrictions.
// Pricing previews use projected terms instead of this current audience.
internal const val TEAM_MODELS_IN_AUDIENCE = """(SELECT g.team_id, g.model, g.diagnostic, p.public_model IS NOT NULL AS managed
    FROM $CONFIGURED_TEAM_MODELS g
    LEFT JOIN catalog_publication p ON p.public_model=g.model
    LEFT JOIN $CURRENT_TEAM_TERMS t ON t.team_id=g.team_id
    WHERE p.public_model IS NULL OR (NOT p.deleted AND (g.auto_grant OR $TEAM_PUBLICATION_AUDIENCE)))"""

internal const val EFFECTIVE_TEAM_MODELS = """(SELECT g.team_id, g.model, g.diagnostic
    FROM $TEAM_MODELS_IN_AUDIENCE g
    WHERE NOT g.managed
       OR EXISTS (SELECT FROM $AVAILABLE_ENDPOINTS e WHERE e.public_model=g.model))"""

// Arguments are SQL placeholders or column names supplied by these Control queries.
internal fun publishedEndpointAllowed(model: String, api: String, endpoint: String) = """(SELECT
    NOT EXISTS (SELECT FROM catalog_publication p WHERE p.public_model=target.model)
    OR EXISTS (SELECT FROM $AVAILABLE_ENDPOINTS e WHERE e.public_model=target.model
        AND target.api=ANY(e.protocols) AND e.endpoint_id=target.endpoint)
    FROM (VALUES ($model::text,$api::text,$endpoint::text)) target(model,api,endpoint))"""

internal fun teamBatchEndpoints(team: String, model: String) = """SELECT a.endpoint_id
    FROM (VALUES ($team::uuid,$model::text)) target(team,model)
    JOIN account_team t ON t.id=target.team AND NOT t.deleted
    JOIN $AVAILABLE_ENDPOINTS a ON a.public_model=target.model AND 'openai-batch'=ANY(a.protocols)
    JOIN catalog_endpoint e ON e.id=a.endpoint_id
    WHERE t.billing_mode<>'PREPAID' OR e.provider_id<>'kimi-official' OR EXISTS (
        SELECT FROM catalog_prepaid_batch_grant g WHERE g.team_id=t.id AND g.public_model=a.public_model
        AND g.endpoint_id=a.endpoint_id AND NOT g.deleted)"""

internal fun JdbcTemplate.publicationEndpoints(): Map<String, Map<String, Set<String>>> {
    val models = mutableMapOf<String, MutableMap<String, MutableSet<String>>>()
    // Include a retired name with zero endpoints so a Gateway with an older routing snapshot cannot use a static fallback.
    query("""SELECT p.public_model, e.endpoint_id, api FROM catalog_publication p
        LEFT JOIN $AVAILABLE_ENDPOINTS e USING(public_model)
        LEFT JOIN LATERAL unnest(e.protocols) api ON true""", RowCallbackHandler { row ->
        val allowed = models.getOrPut(row.getString(1)) { mutableMapOf() }
        val api = row.getString(3)
        if (api != null) allowed.getOrPut(api) { mutableSetOf() }.add(row.getString(2))
    })
    return models
}
