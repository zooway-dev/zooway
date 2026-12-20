package org.zooway.control.publishing

import org.zooway.control.http.badInput
import org.zooway.control.http.batchExplanations
import org.zooway.control.http.validationMessage
import org.zooway.control.pricing.PricingQuery
import java.sql.Timestamp
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

internal data class BatchPublicationCheck(val teamId: UUID, val publicModel: String, val endpointId: String,
                                         val enabled: Boolean, val reasons: Map<String, String>) {
    val ready get() = reasons.isEmpty()
    val code get() = if (ready) "READY" else "PREPAID_BATCH_CONFIG_INCOMPLETE"
    val missingFields get() = reasons.keys.toList()
    val detail get() = if (ready) validationMessage("batch.ready") else reasons.entries.joinToString { (field, reason) -> "$field: $reason" }
}

internal class IncompleteBatchPublication(val check: BatchPublicationCheck) : ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, check.detail)

@Service
internal class PrepaidBatchPublicationFacade(private val publications: PublicationService, private val query: PublicationQuery,
                                            private val pricing: PricingQuery) {
    fun preview(team: UUID, model: String, endpoint: String) = query.snapshot { inspect(team, model, endpoint) }

    fun open(team: UUID, model: String, endpoint: String) =
        publications.openBatch(team, model, endpoint) {
            val check = inspect(team, model, endpoint)
            if (!check.ready) throw IncompleteBatchPublication(check)
        }

    fun close(team: UUID, model: String, endpoint: String) = publications.closeBatch(team, model, endpoint)

    private fun inspect(team: UUID, model: String, endpoint: String): BatchPublicationCheck {
        val row = query.prepaid(team, model, endpoint)
        if (row["provider_id"] != "kimi-official" || row["same_model"] != true || row["native_batch"] != true)
            badInput("Select a Kimi Batch endpoint for this public model")
        val issues = linkedMapOf<String, String>()
        if (row["active"] != true) issues["publication.active"] = "Activate the public model"
        if (row["linked"] != true) issues["publication.endpoints"] = "Link this Batch endpoint to the public model"
        if (row["routed"] != true) issues["publication.apiEndpoints.openai-batch"] = "Include this endpoint in the Batch route"
        if (row["enabled"] != true) issues["endpoint.enabled"] = "Enable the Batch endpoint"
        if (row["approved"] != true) issues["endpoint.approvedProtocols"] = "Wait for Protocol to validate openai-batch"
        if (row["team_access"] != true) issues["team.modelAccess"] = "Grant this team access to the public model and its audience"
        val prepaid = row["billing_mode"] == "PREPAID"
        val wallet = (row["currency"] as? String).takeIf { prepaid }
        if (prepaid && wallet == null) issues["team.wallet"] = "Configure the prepaid team wallet"
        val prices = pricing.batchTerms(team, model, endpoint, (row["checked_at"] as Timestamp).toInstant(),
            (row["context_window"] as? Number)?.toLong() ?: 0, (row["max_output_tokens"] as? Number)?.toLong() ?: 0,
            walletCurrency = wallet)
        return BatchPublicationCheck(team, model, endpoint, row["granted"] == true, batchExplanations(issues + prices.issues))
    }
}
