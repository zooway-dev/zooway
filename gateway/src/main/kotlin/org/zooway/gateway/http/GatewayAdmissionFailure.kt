package org.zooway.gateway.http

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

// Rate limits keep their HTTP 429 semantics even on paths where an admission outage maps to 503.
internal class CustomerRateDenied private constructor(val failureCode: String, message: String) :
    ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, message) {
    companion object {
        fun requests() = CustomerRateDenied("rpm_exhausted", "Customer request rate limit reached")
        fun tokens() = CustomerRateDenied("tpm_exhausted", "Customer token limit reached")
    }
}

/** Stable trace fields for a rejection before dispatch. The client's error message stays protocol-specific. */
internal open class GatewayAdmissionFailure(
    val stage: String, val failureCode: String, message: String, cause: Throwable? = null,
    status: HttpStatus = HttpStatus.SERVICE_UNAVAILABLE,
) : ResponseStatusException(status, message, cause) {
    companion object {
        fun wallet(cause: WebClientResponseException,stage: String): GatewayAdmissionFailure {
            val code = runCatching { cause.getResponseBodyAs(JsonNode::class.java)?.path("code")?.asString("") }.getOrNull()
            return when (code) {
                WalletReservation.BUSY -> GatewayAdmissionFailure(stage,code,"Wallet admission is busy. Retry later.",cause)
                PrepaidLease.RECALL_PENDING -> GatewayAdmissionFailure(stage,code,"Unused prepaid funds are being returned. Retry shortly.",cause)
                else -> control(stage,"Spending authorization unavailable",cause)
            }
        }

        fun control(stage: String, message: String, cause: Throwable): GatewayAdmissionFailure {
            val code = when (cause) {
                is TimeoutException -> "control_timeout"
                is WebClientResponseException -> "control_http_error"
                is WebClientRequestException -> "control_transport_error"
                else -> "invalid_control_response"
            }
            return GatewayAdmissionFailure(stage, code, message, cause)
        }
    }
}
