package org.zooway.control.customerrate

import org.zooway.common.billing.BillingMode
import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus

internal fun checkStrictTpm(limit: Long?) {
    if (BillingMode.current == BillingMode.OFF && limit != null && limit > 0)
        throw ControlProblem(HttpStatus.CONFLICT, "BILLING_MODE_TPM_INCOMPATIBLE", "tpmLimit",
            "Actual-token TPM limits require CONTROL_BILLING_MODE=usage-only or full")
}
