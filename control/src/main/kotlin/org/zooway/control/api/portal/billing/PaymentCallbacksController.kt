package org.zooway.control.api.portal.billing

import org.zooway.common.access.CREEM_WEBHOOK
import org.zooway.common.access.EPAY_NOTIFY
import org.zooway.common.access.STRIPE_WEBHOOK
import org.zooway.common.access.publicPaymentCallback
import org.zooway.control.commerce.RechargeService
import org.zooway.control.config.PaymentCallbackApi
import org.zooway.control.payments.channel.PaymentNotificationService
import org.zooway.control.payments.channel.PaymentReceipt
import org.zooway.control.payments.channel.invalidNotify
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@PaymentCallbackApi
internal class PaymentCallbacksController(private val payments: PaymentNotificationService, private val orders: RechargeService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RequestMapping(EPAY_NOTIFY, method = [RequestMethod.GET, RequestMethod.POST], produces = [MediaType.TEXT_PLAIN_VALUE])
    fun epay(request: HttpServletRequest) = acknowledge(request, "epay") {
        val form = if (request.method == "GET") request.queryString.orEmpty() else {
            if (!request.contentType.orEmpty().substringBefore(';').trim().equals(MediaType.APPLICATION_FORM_URLENCODED_VALUE, true) ||
                !request.queryString.isNullOrEmpty()) invalidNotify()
            body(request,16384).toString(Charsets.UTF_8)
        }
        payments.epay(form) { orders.channelVersion(it,"epay") }
    }

    @PostMapping(STRIPE_WEBHOOK, produces = [MediaType.TEXT_PLAIN_VALUE])
    fun stripe(request: HttpServletRequest) = acknowledge(request, "stripe") {
        val header = request.getHeaders("Stripe-Signature").asSequence().singleOrNull()
        payments.stripe(body(request,256 * 1024),header,{ orders.channelVersion(it,"stripe") },orders::matchesSession)
    }

    @PostMapping(CREEM_WEBHOOK, produces = [MediaType.TEXT_PLAIN_VALUE])
    fun creem(request: HttpServletRequest) = acknowledge(request, "creem") {
        val header = request.getHeaders("creem-signature").asSequence().singleOrNull()
        payments.creem(body(request,256 * 1024),header,{ orders.channelVersion(it,"creem") },orders::matchesSession)
    }

    private fun acknowledge(request: HttpServletRequest, channel: String, decode: () -> PaymentReceipt?): ResponseEntity<String> {
        if (!publicPaymentCallback(request.method, request.requestURI.removePrefix(request.contextPath))) return reply(404)
        return try {
            decode()?.let { orders.applyNotification(channel,it) }
            reply(200)
        } catch (problem: ResponseStatusException) {
            reply(if (problem.statusCode.is4xxClientError) 400 else 503)
        } catch (problem: Exception) {
            // A committing transaction may have failed: providers must retry. The raw request and secrets never enter logs.
            log.error("recharge_callback_unavailable channel={} cause={}",channel,problem.javaClass.simpleName)
            reply(503)
        }
    }

    private fun body(request: HttpServletRequest, limit: Int): ByteArray {
        if (request.contentLengthLong > limit) invalidNotify()
        return request.inputStream.readNBytes(limit + 1).takeIf { it.size in 1..limit } ?: invalidNotify()
    }

    private fun reply(status: Int): ResponseEntity<String> = ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN)
        .body(if (status == 200) "success" else "fail")
}
