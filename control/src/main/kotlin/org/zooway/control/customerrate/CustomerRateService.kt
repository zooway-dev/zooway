package org.zooway.control.customerrate

import org.zooway.common.access.CustomerRates
import org.zooway.control.http.badInput
import org.springframework.stereotype.Service

@Service
internal class CustomerRateService(private val manager: CustomerRateManager, private val tokens: TokenWindowQuery) {
    fun window(pod: CustomerRates.Heartbeat, directPeer: String? = null): CustomerRates.Snapshot {
        val url = CustomerRateAllocator.callbackOrigin(pod, directPeer)
        val registered = manager.register(pod, url)
        val callbackAvailable = registered.isNotEmpty() && (url.isEmpty() || registered == url)
        return manager.window(pod, callbackAvailable)
    }

    fun actual(ids: List<String>): Map<String, Long> {
        if (ids.size > 256 || ids.any { it.isEmpty() || it.length > 128 }) badInput("Invalid customer token receipt batch")
        if (ids.isEmpty()) return emptyMap()
        return tokens.actual(ids)
    }
}
