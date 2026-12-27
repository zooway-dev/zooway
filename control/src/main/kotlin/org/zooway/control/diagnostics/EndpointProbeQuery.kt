package org.zooway.control.diagnostics

import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.common.delegation.TrialTarget
import org.zooway.common.delegation.TRIAL_OUTPUT_TOKENS
import org.zooway.common.i18n.uiText
import org.zooway.common.routing.ChannelRouting
import org.zooway.control.accounts.store.ACTIVE_KEY
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.catalogJson
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import org.zooway.control.routing.scope.CHANNEL_TARGETS
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal data class ProbeEndpoint(val provider: String, val model: String, val revision: Long, val modelId: String,
                                 val contextWindow: Long, val maxOutput: Long,
                                 val teamId: UUID, val teamName: String, val needsHold: Boolean) {
    val specsReady get() = contextWindow > 0 && maxOutput > 0
}

@Component
internal class EndpointProbeQuery(private val db: JdbcTemplate, tx: TransactionTemplate) {
    private val reads = catalogRead(tx)

    fun <T : Any> snapshot(read: () -> T): T = reads.execute { read() }

    // Keep a linked but excluded publication distinguishable from a new, unpublished endpoint.
    // In particular a denied alias or an API override must never fall back to a private trial.
    fun trial(id: String, expectedRevision: Long, purchaseConfigured: Boolean): TrialTarget {
        val options = db.query("""WITH published AS (
            SELECT link.public_model,a.protocols FROM catalog_publication_endpoint link
            JOIN catalog_publication p ON p.public_model=link.public_model AND p.active AND NOT p.deleted
            LEFT JOIN $AVAILABLE_ENDPOINTS a ON a.public_model=link.public_model AND a.endpoint_id=link.endpoint_id
            WHERE link.endpoint_id=? AND NOT link.deleted)
            SELECT r.revision,e.provider_id,coalesce(p.public_model,e.model_id),p.public_model IS NOT NULL,
                   CASE WHEN b.diagnostic_auto_grant THEN coalesce(p.public_model,e.model_id)=ANY(t.denied_models)
                        ELSE p.public_model IS NULL OR NOT EXISTS (
                            SELECT FROM $EFFECTIVE_TEAM_MODELS g WHERE g.team_id=t.id AND g.model=p.public_model)
                   END,
                   ARRAY(SELECT api FROM unnest(e.protocols) api WHERE api=ANY(e.approved_protocols)
                     AND (p.public_model IS NULL OR api=ANY(p.protocols))),m.max_output_tokens,
                   health.endpoint_scope,health.credential_scope
            FROM catalog_endpoint e JOIN $CHANNEL_TARGETS health ON health.id=e.id
            JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
            JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
            JOIN catalog_global_policy r ON r.id=1 AND NOT r.deleted
            JOIN operator_system_state b ON b.singleton AND NOT b.deleted
            JOIN account_team t ON t.id=b.diagnostic_team_id AND NOT t.deleted AND t.expires_at>now()
            LEFT JOIN published p ON true
            WHERE e.id=? AND NOT e.deleted AND e.enabled ORDER BY p.public_model""", { row, _ ->
            if (row.getLong(1) != expectedRevision) conflict(uiText("trial.refresh"))
            val protocols = (row.getArray(6).array as Array<*>).filterIsInstance<String>()
            val api = ChatApi.entries.firstOrNull { it != ChatApi.SYSTEM_ONE && it.profile in protocols }
            val limit = minOf(TRIAL_OUTPUT_TOKENS.toLong(), row.getLong(7).takeIf { it > 0 } ?: Long.MAX_VALUE)
            if (row.getBoolean(5) || api == null) null
            else TrialTarget(id, row.getString(2), row.getString(3), api.profile, expectedRevision,
                row.getBoolean(4), purchaseConfigured, ChannelRouting.Target(row.getString(8), row.getString(9)), limit)
        }, id, id)
        if (options.isEmpty()) missing()
        return options.firstOrNull { it != null } ?: forbidden(uiText("trial.unavailable"))
    }

    fun target(id: String, sample: ProbeEstimate) = db.query("""
        SELECT e.provider_id,coalesce(nullif(e.upstream_model,''),m.model_code),r.revision,m.id,
               m.context_window,m.max_output_tokens,t.id,t.name,
               t.billing_mode='PREPAID' OR t.credit_limit>=0
        FROM $AVAILABLE_ENDPOINTS a
        JOIN catalog_endpoint e ON e.id=a.endpoint_id
        JOIN catalog_model m ON m.id=e.model_id
        JOIN catalog_global_policy r ON r.id=1 AND NOT r.deleted
        JOIN operator_system_state b ON b.singleton AND NOT b.deleted
        JOIN account_team t ON t.id=b.diagnostic_team_id AND NOT t.deleted
        WHERE a.endpoint_id=? AND a.public_model=? AND ?=ANY(a.protocols)""", { row, _ ->
        ProbeEndpoint(row.getString(1), row.getString(2), row.getLong(3), row.getString(4), row.getLong(5), row.getLong(6),
            row.getObject(7, UUID::class.java), row.getString(8), row.getBoolean(9))
    }, id, sample.publicModel, sample.protocol).singleOrNull() ?: missing()

    // Match the Gateway's key and publication checks. No identifier or digest for the key leaves this query.
    fun access(user: UUID, team: UUID, model: String) = db.queryForMap("""
        SELECT t.expires_at>now() AND EXISTS (SELECT FROM account_api_key k
                   WHERE k.user_id=? AND k.team_id=t.id AND k.diagnostic AND k.expires_at>now()
                   AND (cardinality(k.allowed_models)=0 OR ?=ANY(k.allowed_models)) AND $ACTIVE_KEY) AS "keyAvailable",
               EXISTS (SELECT FROM $EFFECTIVE_TEAM_MODELS g WHERE g.team_id=t.id AND g.model=?) AS authorized
        FROM account_team t WHERE t.id=? AND NOT t.deleted""", user, model, model, team)

    fun visibleReport(id: String, report: JsonNode, canDiagnose: Boolean): JsonNode {
        // Audit can read procurement history, but the diagnostic payer and its quote require catalog access.
        if (!canDiagnose) (report.get("estimate") as? ObjectNode)?.remove(
            listOf("teamId", "teamName", "saleAmount", "saleCurrency", "saleMode", "visionHold", "insufficientFunds"))
        if (report !is ObjectNode || !report.path("media").asBoolean(false)) return report
        val request = report.path("requestId").asString("").takeIf { it.isNotEmpty() } ?: return report
        val task = report.path("taskId").asString("").takeIf { it.isNotEmpty() }
        val receipt = receipt(id, UUID.fromString(request), task)
        if (receipt != null) report.set("receipt", receipt)
        return report
    }

    /** Background media metering owns upstream polling. This read only follows the diagnostic creation. */
    fun receipt(id: String, request: UUID, taskId: String?): ObjectNode? {
        // submission_request_id uniquely identifies the original task even if its creation response was lost.
        val async = """
            SELECT b.id AS task,b.task_status,
                greatest(0,extract(epoch FROM b.status_observed_at)*1000-b.created_at_ms)::bigint AS elapsed,
                u.billing_id,u.payload
            FROM async_task_resource b JOIN account_api_key k ON k.id=b.concurrency_key_id
                AND k.team_id=b.team_id AND k.diagnostic
            LEFT JOIN billing_native_usage u ON u.endpoint_id=b.endpoint_id AND u.event_kind='media_upstream_result'
                AND u.item_id='task:'||b.upstream_id AND u.conflict_payload='{}'::jsonb AND NOT u.deleted
            WHERE b.endpoint_id=? AND b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=?
              AND b.kind='media' AND b.upstream_id<>'' AND NOT b.deleted"""
        val sync = """
            SELECT null::text AS task,null::text AS task_status,null::bigint AS elapsed,u.billing_id,u.payload
            FROM billing_native_usage u JOIN billing_native_owner o ON o.request_id=u.request_id AND NOT o.deleted
            JOIN account_api_key k ON k.id=o.key_id AND k.diagnostic
            WHERE u.endpoint_id=? AND u.request_id=? AND u.event_kind='media_upstream_result'
              AND u.item_id LIKE 'attempt:%' AND u.conflict_payload='{}'::jsonb AND NOT u.deleted"""
        val source = if (taskId == null) "$async UNION ALL $sync" else "$async AND b.id=?"
        val args = if (taskId == null) arrayOf<Any>(id, request, id, request.toString()) else arrayOf<Any>(id, request, taskId)
        return db.query("""SELECT evidence.*,a.purchase_amount,a.purchase_currency,a.purchase_status,
                   a.purchase_quote->>'priceSource' AS source
            FROM ($source) evidence
            LEFT JOIN billing_reference_week w ON w.kind='request' AND w.reference=evidence.billing_id
            LEFT JOIN billing_attempt a ON a.request_id=evidence.billing_id AND a.attempt_id=evidence.billing_id
                AND a.ledger_week=coalesce(billing_uuid_week(evidence.billing_id),w.ledger_week) AND NOT a.deleted""", { row,_ ->
            val result = catalogJson.createObjectNode().put("requestId", request.toString())
            val task = row.getString("task")
            if (task != null) result.put("taskId", task).put("taskStatus",row.getString("task_status"))
                .put("elapsedMs",row.getLong("elapsed"))
            val priceSource = row.getString("source")
            result.put("priceSource", priceSource).put("purchaseStatus", row.getString("purchase_status"))
            val amount = row.getBigDecimal("purchase_amount")
            if (amount != null && amount.signum() >= 0 && priceSource != "DEFAULT_ZERO") {
                result.put("amount",amount.toPlainString()).put("currency",row.getString("purchase_currency"))
            }
            row.getString("payload")?.let { text ->
                val usage = catalogJson.readTree(text).path("usage")
                val selected = result.putObject("usage")
                for (name in listOf("image_count", "output_image_count", "generated_images", "duration", "completion_tokens", "total_tokens")) {
                    usage.get(name)?.takeIf { it.isNumber }?.let { selected.set(name, it) }
                }
            }
            result
        }, *args).singleOrNull()
    }
}
