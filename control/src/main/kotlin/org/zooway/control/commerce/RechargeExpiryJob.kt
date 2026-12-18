package org.zooway.control.commerce

import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
internal class RechargeExpiryJob(private val orders: RechargeService) {
    @Scheduled(fixedDelayString = "PT1M")
    fun expire() { orders.expire() }
}
