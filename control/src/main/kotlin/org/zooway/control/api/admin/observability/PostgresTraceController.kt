package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.archive.TraceService
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/admin/observability")
internal class PostgresTraceController(private val credentials: AccountCredentialsService, private val traces: TraceService) {
    @GetMapping("/requests/{requestId}")
    fun request(request: HttpServletRequest, @PathVariable requestId: String): Map<String, Any> {
        credentials.admin(request)
        return traces.request(requestId)
    }

    @GetMapping("/events")
    fun events(request: HttpServletRequest, @RequestParam(required = false) teamId: String?,
               @RequestParam(required = false) publicModel: String?, @RequestParam(required = false) endpointId: String?,
               @RequestParam(required = false) httpStatus: Int?, @RequestParam(required = false) from: Instant?,
               @RequestParam(required = false) to: Instant?, @RequestParam(defaultValue = "100") limit: Int): Map<String, Any> {
        credentials.admin(request)
        return traces.events(teamId, publicModel, endpointId, httpStatus, from, to, limit)
    }
}
