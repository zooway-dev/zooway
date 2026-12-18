package org.zooway.control.payments.channel

import org.zooway.control.credentials.ManagedCredentials
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.slf4j.LoggerFactory
import org.zooway.control.config.PaymentCheckoutSettings
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Service
internal class PaymentNotificationService(private val repo: PaymentChannelRepo, private val keys: ManagedCredentials,
                                         private val json: JsonMapper,
                                         private val deployment: PaymentCheckoutSettings) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun epay(encoded: String, versionFor: (UUID) -> Long): PaymentReceipt {
        val fields = epayFields(encoded)
        val id = orderId(fields["out_trade_no"])
        val version = versionFor(id)
        val settings = repo.at("epay",version)?.settings ?: invalidNotify()
        val stored = settings.credentials["merchantKey"] ?: invalidNotify()
        val secret = keys.open("payment_channel", "epay:merchantKey", stored)
        if (fields["sign_type"]?.uppercase() != "MD5" || !signatureMatches(epaySignature(fields,secret),fields["sign"]) ||
            fields["pid"] != settings.pid || fields["trade_status"] != "TRADE_SUCCESS") invalidNotify()
        val trade = transactionId(fields["trade_no"])
        val money = fields["money"].orEmpty()
        if (money.length !in 1..32 || money.any { it !in '0'..'9' && it != '.' }) invalidNotify()
        val amount = money.toBigDecimalOrNull() ?: invalidNotify()
        PaymentAmounts.minor(amount,"CNY")
        return PaymentReceipt(id, version, "CNY", amount, trade, "paid")
    }

    fun stripe(body: ByteArray, header: String?, versionFor: (UUID) -> Long, matchesSession: (UUID,String) -> Boolean): PaymentReceipt? {
        val signature = StripeSignature.parse(header, Instant.now().epochSecond)
        val event = try { json.readTree(body) } catch (_: Exception) { invalidNotify() }
        val type = event.text("type")
        if (type !in stripeEvents) {
            if (!matches(repo.latest("stripe"), signature, body)) invalidNotify()
            return null
        }
        val session = event.path("data").path("object")
        val id = orderId(session.path("metadata").text("order_id"))
        val trade = transactionId(session.text("id"))
        val revision = verifiedRevision("stripe",id,trade,versionFor,matchesSession) { matches(it,signature,body) }
        val reference = session.get("client_reference_id")
        if (reference != null && !reference.isNull && session.text("client_reference_id") != id.toString()) invalidNotify()
        if (session.text("mode") != "payment") invalidNotify()
        val status = session.text("status")
        val paymentStatus = session.text("payment_status")
        val outcome = when (type) {
            "checkout.session.completed" -> {
                if (status != "complete") invalidNotify()
                if (paymentStatus == "unpaid") {
                    log.info("recharge_awaiting_async_payment orderId={}",id)
                    return null
                }
                if (paymentStatus != "paid") invalidNotify()
                "paid"
            }
            "checkout.session.async_payment_succeeded" -> {
                if (status != "complete" || paymentStatus != "paid") invalidNotify()
                "paid"
            }
            "checkout.session.async_payment_failed" -> {
                if (status != "complete" || paymentStatus != "unpaid") invalidNotify()
                "failed"
            }
            else -> {
                if (status != "expired" || paymentStatus != "unpaid") invalidNotify()
                "expired"
            }
        }
        val currency = session.text("currency").uppercase()
        val total = session.path("amount_total")
        if (!total.isIntegralNumber || !total.canConvertToLong() || total.longValue() <= 0) invalidNotify()
        val amount = BigDecimal.valueOf(total.longValue(), PaymentAmounts.scale(currency))
        return PaymentReceipt(id,revision.version,currency,amount,trade,outcome)
    }

    fun creem(body: ByteArray, header: String?, versionFor: (UUID) -> Long, matchesSession: (UUID,String) -> Boolean): PaymentReceipt? {
        if (header == null || header.length != 64) invalidNotify()
        fun signed(revision: ChannelVersion): Boolean {
            val key = revision.settings.credentials["webhookSecret"] ?: return false
            val secret = keys.open("payment_channel","creem:webhookSecret",key)
            return signatureMatches(creemSignature(body,secret),header)
        }
        val event = try { json.readTree(body) } catch (_: Exception) { invalidNotify() }
        if (event.text("eventType") != "checkout.completed") {
            if (!signed(repo.latest("creem"))) invalidNotify()
            return null
        }
        val session = event.path("object")
        val id = orderId(session.text("request_id"))
        val revision = verifiedRevision("creem",id,session.text("id"),versionFor,matchesSession,::signed)
        return creemReceipt(session,id,revision,deployment.allowTestSettlement)
    }

    private fun verifiedRevision(channel: String, id: UUID, session: String, versionFor: (UUID) -> Long,
                                 matchesSession: (UUID,String) -> Boolean, signed: (ChannelVersion) -> Boolean): ChannelVersion {
        val original = repo.at(channel,versionFor(id)) ?: invalidNotify()
        if (signed(original)) return original
        // Keys may rotate before a delayed delivery. Another revision must prove ownership of the exact checkout.
        val current = repo.latest(channel)
        if (current.version == original.version || current.settings.testMode != original.settings.testMode ||
            !signed(current) || !matchesSession(id,session)) invalidNotify()
        return original
    }

    private fun matches(revision: ChannelVersion?, signature: StripeSignature, body: ByteArray): Boolean {
        val stored = revision?.settings?.credentials?.get("webhookSecret") ?: return false
        return signature.matches(body, keys.open("payment_channel","stripe:webhookSecret",stored))
    }

    private fun orderId(text: String?): UUID {
        if (text?.length != 36) invalidNotify()
        val id = try { UUID.fromString(text) } catch (_: IllegalArgumentException) { invalidNotify() }
        return id.takeIf { it.toString() == text } ?: invalidNotify()
    }

    private fun transactionId(text: String?): String = text?.takeIf { it.length in 1..160 && it.none { ch -> ch <= ' ' || ch.isISOControl() } }
        ?: invalidNotify()

    private fun JsonNode.text(name: String): String = path(name).takeIf { it.isString }?.stringValue() ?: invalidNotify()

    private val stripeEvents = setOf("checkout.session.completed","checkout.session.async_payment_succeeded",
        "checkout.session.async_payment_failed","checkout.session.expired")
}
