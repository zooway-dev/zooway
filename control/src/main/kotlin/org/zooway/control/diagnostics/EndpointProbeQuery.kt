package org.zooway.control.diagnostics

import org.zooway.common.delegation.ProbeEstimate
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.catalogJson
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.http.missing
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class ProbeEndpoint(val provider: String, val model: String, val revision: Long, val teamId: UUID,
                                  val needsHold: Boolean)

@Component
internal class EndpointProbeQuery(private val db: JdbcTemplate) {
    fun target(id: String, sample: ProbeEstimate) = db.query("""
        SELECT e.provider_id,coalesce(nullif(e.upstream_model,''),m.model_code),r.revision,t.id,
               t.billing_mode='PREPAID' OR t.credit_limit>=0
        FROM $AVAILABLE_ENDPOINTS a
        JOIN catalog_endpoint e ON e.id=a.endpoint_id
        JOIN catalog_model m ON m.id=e.model_id
        JOIN catalog_global_policy r ON r.id=1 AND NOT r.deleted
        JOIN operator_system_state b ON b.singleton AND NOT b.deleted
        JOIN account_team t ON t.id=b.diagnostic_team_id AND NOT t.deleted
        WHERE a.endpoint_id=? AND a.public_model=? AND ?=ANY(a.protocols)""", { row, _ ->
        ProbeEndpoint(row.getString(1),row.getString(2),row.getLong(3),row.getObject(4,UUID::class.java),row.getBoolean(5))
    }, id, sample.publicModel, sample.protocol).singleOrNull() ?: missing()

    fun withReceipt(id: String, report: JsonNode): JsonNode {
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
