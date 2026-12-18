package org.zooway.control.api.portal.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.traffic.TrafficQuery
import org.zooway.control.http.HistoryWindow
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.web.bind.annotation.*

@RestController
internal class TeamTrafficController(
    private val credentials: AccountCredentialsService,
    private val queries: TrafficQuery,
) {
    @GetMapping("/account/teams/{team}/analytics/requests/{requestId}/timing")
    fun timing(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable requestId: String): Map<String, Any?> = queries.timing(credentials.user(request), team, requestId)

    @GetMapping("/account/teams/{team}/analytics/overview")
    fun tenant(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "24h") range: String,
               @RequestParam(required = false) keyIds: List<UUID>?, @RequestParam from: Instant?,
               @RequestParam to: Instant?): Map<String, Any> =
        queries.tenant(credentials.user(request), team, range, keyIds, HistoryWindow.observation(from, to))
}
