package org.zooway.control.config

import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
internal class PaymentCheckoutSettings(env: Environment) {
    val stripeOrigin = env.getProperty("control.payments.stripe-api-origin","https://api.stripe.com")
    val creemOrigin = env.getProperty("control.payments.creem-api-origin","https://api.creem.io")
    val creemTestOrigin = env.getProperty("control.payments.creem-test-api-origin","https://test-api.creem.io")
    val allowTestSettlement = env.getProperty("control.payments.creem-allow-test-settlement",Boolean::class.javaObjectType)
        ?: env.getProperty("CONTROL_PAYMENTS_CREEM_ALLOW_TEST_SETTLEMENT",Boolean::class.javaObjectType,false)
}
