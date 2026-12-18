package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.dashboard.ExternalDashboard
import org.zooway.control.observability.dashboard.ExternalDashboardSettingsService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.JsonNode

@RestController
@RequestMapping("/admin/observability/external-dashboards")
internal class ExternalDashboardsController(
    private val credentials: AccountCredentialsService,
    private val dashboards: ExternalDashboardSettingsService,
) {
    @GetMapping
    fun list(request: HttpServletRequest): JsonNode {
        credentials.admin(request)
        return dashboards.list()
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun replace(request: HttpServletRequest, @RequestBody items: List<ExternalDashboard>) {
        credentials.admin(request)
        dashboards.replace(items)
    }
}
