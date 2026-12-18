package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.alerts.AlertChannelInput
import org.zooway.control.alerts.AlertDeliveryService
import org.zooway.control.alerts.AlertManagementService
import org.zooway.control.alerts.AlertRuleInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/alerts")
internal class OperationsAlertsController(
    private val credentials: AccountCredentialsService,
    private val delivery: AlertDeliveryService,
    private val management: AlertManagementService,
) {
    @GetMapping("/overview")
    fun overview(request: HttpServletRequest): Map<String,Any> {
        credentials.admin(request)
        return management.overview()
    }

    @PutMapping("/channels")
    fun channel(request: HttpServletRequest,@RequestBody input: AlertChannelInput): Map<String,String> {
        credentials.admin(request)
        return management.save(input)
    }

    @PostMapping("/channels/{id}/test")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun test(request: HttpServletRequest,@PathVariable id: String) {
        credentials.admin(request)
        delivery.test(id)
    }

    @PutMapping("/rules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun update(request: HttpServletRequest,@PathVariable id: String,@RequestBody input: AlertRuleInput) {
        credentials.admin(request)
        management.update(id, input)
    }
}
