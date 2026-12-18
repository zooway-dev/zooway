package org.zooway.control.publishing

import java.math.BigDecimal

internal data class IssueCodes(val prefix: String, val label: String, val amount: BigDecimal,
                              val count: Int, val expireDays: Int = 0, val currency: String = "CNY")

internal class RedeemCode(val code: String)
