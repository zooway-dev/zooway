package org.zooway.control.customerrate

import org.zooway.common.billing.BillingMode
import org.springframework.beans.factory.InitializingBean
import org.springframework.stereotype.Component

@Component
internal class StrictTpmService(private val rates: CustomerRateQuery) : InitializingBean {
    override fun afterPropertiesSet() {
        if (BillingMode.current != BillingMode.OFF) return
        check(!rates.activeTpm()) { "BILLING_MODE_TPM_INCOMPATIBLE: remove active team, member and Key TPM limits before selecting off" }
    }
}
