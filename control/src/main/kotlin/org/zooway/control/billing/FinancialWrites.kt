package org.zooway.control.billing

import org.zooway.common.billing.BillingMode
import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus

internal fun requireFinancialWrites() {
    if (BillingMode.current != BillingMode.FULL) throw ControlProblem(HttpStatus.CONFLICT,
        "BILLING_MODE_DISABLED", "billingMode", "New monetary operations require CONTROL_BILLING_MODE=full")
}
