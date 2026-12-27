package org.zooway.control.billing.lease

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.PrepaidLease
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.prepaidChatApis
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

internal fun recallPending(): Nothing = throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE,
    PrepaidLease.RECALL_PENDING, "wallet", uiText("wallet.recall"))

internal fun leaseHolder(holder: String?): String = holder?.takeIf {
    it.length in 1..128 && it.none(Char::isISOControl)
} ?: badInput("Invalid Gateway lease holder")

@Service
internal class PrepaidLeaseService(private val manager: PrepaidLeaseManager, pricing: PricingQuery) {
    // Bind once per component. Quotes and their deadlines are evaluated under the issue transaction's price lock.
    private val quote: LeaseQuote = { team, input, endpoints, now ->
        pricing.prepaidChatQuote(team, input.publicModel(), input.api(), endpoints, now,
            input.requestedMaxOutputTokens(), input.bodyBytes())
    }
    private val deadline: LeaseDeadline = pricing::leaseDeadline

    fun metrics() = manager.metrics()

    fun requestRecall(team: UUID): Boolean = manager.requestRecall(team)

    fun acquire(command: PrepaidLease.Acquire): PrepaidLease.Grant {
        val input = command.request() ?: badInput("Missing lease request")
        val id = command.leaseId() ?: badInput("Missing lease ID")
        val team = input.teamId() ?: badInput("Missing lease team")
        val holder = leaseHolder(input.gatewayInstance())
        val endpoints = input.endpointIds().orEmpty().sorted()
        if (endpoints.isEmpty() || endpoints.any(String::isBlank) || endpoints.distinct().size != endpoints.size)
            badInput("Expected distinct permitted endpoints")
        if (!PrepaidLease.enabled() || BillingMode.current != BillingMode.FULL || input.api() !in prepaidChatApis ||
            input.webSearch() == true || input.catalogRevision() != null)
            return manager.ineligible()
        // A recall marker must commit even though its HTTP response is a retryable 503.
        val epoch = command.holderEpoch() ?: 0L
        val granted = manager.acquire(id, input, team, holder, endpoints, epoch, command, quote, deadline)
        return granted ?: recallPending()
    }
}
