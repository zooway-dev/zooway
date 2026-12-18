package org.zooway.control.api.internal.observability

import org.zooway.control.observability.local.LocalLogService
import org.zooway.control.http.socketRequest
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@ConditionalOnProperty("control.local-observability.enabled", havingValue = "true")
@RequestMapping("/internal/observability")
internal class LocalObservabilityController(private val logs: LocalLogService) {
    @GetMapping("/requests/{requestId}")
    fun request(@PathVariable requestId: String, request: HttpServletRequest): Map<String, Any?> {
        requireLoopback(request)
        return logs.index.request(requestId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }

    @GetMapping("/summary")
    fun summary(request: HttpServletRequest): Map<String, Any?> {
        requireLoopback(request)
        return logs.index.summary() + ("reader" to logs.status)
    }

    private fun requireLoopback(request: HttpServletRequest) {
        val connection = request.socketRequest() ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        if (!loopback(connection.remoteAddr) || !loopback(connection.localAddr) || connection.headerNames.asSequence().any {
            it.equals("Forwarded", true) || it.startsWith("X-Forwarded-", true) || it.equals("X-Real-IP", true)
        }) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
    }

    private fun loopback(value: String): Boolean {
        val address = value.substringBefore('%')
        return address == "::1" || address == "0:0:0:0:0:0:0:1" ||
            (address.startsWith("127.") && address.all { it == '.' || it in '0'..'9' })
    }
}
