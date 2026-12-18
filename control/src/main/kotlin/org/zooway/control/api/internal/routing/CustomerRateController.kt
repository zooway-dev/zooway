package org.zooway.control.api.internal.routing

import org.zooway.common.access.CustomerRates
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.customerrate.CustomerRateService
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletRequestWrapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/accounts/customer-rates")
internal class CustomerRateController(private val credentials: AccountCredentialsService, private val rates: CustomerRateService) {
    @PostMapping("/window")
    fun window(request: HttpServletRequest,@RequestBody pod: CustomerRates.Heartbeat): CustomerRates.Snapshot {
        credentials.gateway(request)
        return rates.window(pod, directPeer(request))
    }

    // Forwarded headers describe an earlier hop. Only the direct Gateway connection can supply a callback IP.
    private fun directPeer(request: HttpServletRequest): String? {
        var source: ServletRequest = request
        while (source is ServletRequestWrapper) source = source.request
        val connection = source as? HttpServletRequest ?: return null
        if (connection.getAttribute("org.apache.tomcat.request.forwarded") == true || connection.headerNames.asSequence().any {
            it.equals("Forwarded", true) || it.startsWith("X-Forwarded-", true) || it.equals("X-Real-IP", true)
        }) return null
        return connection.remoteAddr
    }

    @PostMapping("/actual")
    fun actual(request: HttpServletRequest,@RequestBody ids: List<String>): Map<String,Long> {
        credentials.gateway(request)
        return rates.actual(ids)
    }
}
