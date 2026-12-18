package org.zooway.control.api.admin.accounts

import org.zooway.common.access.operatorPermissions
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.accounts.operator.Provisioned
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.reporting.AuditFilters
import org.zooway.control.reporting.OperatorAuditHistoryQuery
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/admin/accounts")
internal class OperatorAdminController(
    private val accounts: AccountCredentialsService,
    private val operators: OperatorAccountService,
    private val management: OperatorQuery,
    private val history: OperatorAuditHistoryQuery,
) {
    data class Grant(val enabled: Boolean?)

    @GetMapping("/operators")
    fun operators(request: HttpServletRequest, @RequestParam page: Int?, @RequestParam size: Int?): Any {
        accounts.admin(request)
        return if (page == null && size == null) management.operators() else management.operators(page ?: 1,size ?: 50)
    }

    @PostMapping("/operators")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(request: HttpServletRequest, @RequestBody input: OperatorAccountService.Create): Provisioned {
        if ("security" !in request.operator().permissions) forbidden()
        val account = operators.create(input)
        request.setAttribute(OperatorAudit.targetDetails, "userId=${account.userId}, keyId=${account.diagnosticKeyId}, permissions=" + input.permissions.sorted().joinToString(","))
        return account
    }

    @GetMapping("/keys/{keyId}/owner")
    fun owner(request: HttpServletRequest, @PathVariable keyId: UUID): Map<String, Any?> {
        if (!request.operator().accounts) forbidden()
        return operators.owner(keyId)
    }

    @PutMapping("/operators/{userId}/{scope}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun grant(request: HttpServletRequest, @PathVariable userId: UUID, @PathVariable scope: String,
              @RequestBody grant: Grant) {
        if ("security" !in request.operator().permissions) forbidden()
        if (scope !in operatorPermissions) badInput("Unknown operator scope")
        val enabled = grant.enabled ?: badInput("Specify whether the scope is enabled")
        request.setAttribute(OperatorAudit.targetDetails, "userId=$userId, scope=$scope, enabled=$enabled")
        operators.grant(userId, scope, enabled)
    }

    @PutMapping("/operators/{userId}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun status(request: HttpServletRequest, @PathVariable userId: UUID, @RequestBody grant: Grant) {
        if ("security" !in request.operator().permissions) forbidden()
        val enabled = grant.enabled ?: badInput("Specify whether the operator is enabled")
        operators.status(userId, enabled)
        request.setAttribute(OperatorAudit.targetDetails, "userId=$userId, enabled=$enabled")
    }

    @GetMapping("/operator-audit")
    fun audit(request: HttpServletRequest, @RequestParam(required = false) userId: UUID?,
              @RequestParam(defaultValue = "50") limit: Int, @RequestParam(required = false) before: Long?,
              @RequestParam from: Instant?, @RequestParam to: Instant?, @RequestParam actorType: String?,
              @RequestParam teamId: UUID?, @RequestParam action: String?, @RequestParam targetType: String?,
              @RequestParam targetId: String?, @RequestParam q: String?): List<Map<String, Any?>> {
        accounts.admin(request)
        val filters = AuditFilters(userId,actorType,teamId,action,targetType,targetId,q)
        return history.rows(filters,limit,before,from,to)
    }
}
