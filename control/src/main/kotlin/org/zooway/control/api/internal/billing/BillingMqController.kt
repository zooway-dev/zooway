package org.zooway.control.api.internal.billing

import org.zooway.control.billing.mq.BillingMqService
import org.zooway.control.config.ReportReceiverSettings
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@ConditionalOnProperty(name=["zooway.storage-mode"],havingValue="mq")
@RequestMapping("/internal/billing/mq")
internal class BillingMqController(private val mq: BillingMqService, config: ReportReceiverSettings) {
    private val expected = ("Bearer " + config.token.also { require(it.length>=32) }).toByteArray()
    private fun authorize(request: HttpServletRequest) {
        val auth = request.getHeaders("Authorization").asSequence().singleOrNull()
        if (auth==null || !MessageDigest.isEqual(expected,auth.toByteArray())) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    }

    @GetMapping("/status") fun status(request: HttpServletRequest): org.zooway.common.billing.mq.BillingMqStatus {
        authorize(request)
        return mq.status()
    }

    @PostMapping("/event") fun event(request: HttpServletRequest,@RequestBody raw: ByteArray) {
        authorize(request)
        try {
            if (!mq.enqueue(raw)) throw ResponseStatusException(HttpStatus.CONFLICT,"Conflicting billing evidence recorded")
        } catch (failure: org.springframework.dao.DataAccessException) {
            mq.writeFailed()
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Billing outbox unavailable",failure)
        }
    }
}
