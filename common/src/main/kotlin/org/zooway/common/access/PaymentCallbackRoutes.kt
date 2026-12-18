package org.zooway.common.access

import org.zooway.common.config.PORTAL_API_PREFIX

const val EPAY_NOTIFY = "$PORTAL_API_PREFIX/payments/epay/notify"
const val STRIPE_WEBHOOK = "$PORTAL_API_PREFIX/payments/stripe/webhook"

const val CREEM_WEBHOOK = "$PORTAL_API_PREFIX/payments/creem/webhook"

fun paymentCallbackPath(raw: String): Boolean = raw == EPAY_NOTIFY || raw == STRIPE_WEBHOOK || raw == CREEM_WEBHOOK

fun publicPaymentCallback(method: String, raw: String): Boolean = when (raw) {
    EPAY_NOTIFY -> method == "POST" || method == "GET"
    STRIPE_WEBHOOK, CREEM_WEBHOOK -> method == "POST"
    else -> false
}
