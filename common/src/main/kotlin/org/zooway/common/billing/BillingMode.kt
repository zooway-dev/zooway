package org.zooway.common.billing

/** The Gateway pins the accounting contract for the life of a delegated call. */
enum class BillingMode(val wire: String) {
    FULL("full"), USAGE_ONLY("usage-only"), OFF("off");

    companion object {
        const val HEADER = "X-Internal-Billing-Mode"
        val current = parse(System.getProperty("control.billing.mode") ?: System.getenv("CONTROL_BILLING_MODE") ?: "full")
        // A peer predating this header always performs full accounting and may already hold funds.
        fun forDelegation(value: String?): BillingMode = value?.let(::parse) ?: FULL
        fun parse(value: String): BillingMode = entries.firstOrNull { it.wire == value }
            ?: throw IllegalArgumentException("CONTROL_BILLING_MODE must be full, usage-only or off")
    }
}
