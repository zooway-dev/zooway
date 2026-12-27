package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.http.controlRequestId
import org.zooway.control.accounts.bearer
import org.zooway.control.http.unauthorized
import org.zooway.control.http.ControlProblem
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class OperatorBootstrapController(private val credentials: AccountCredentialsService, private val operators: OperatorAccountService) {
    class Setup(val login: String = "admin", val password: String, val portalPassword: String? = null)
    @PostMapping("/admin/auth/bootstrap")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(request: HttpServletRequest,@RequestBody input: Setup): Map<String,UUID> {
        if (!credentials.acceptsAdmin(request.bearer())) unauthorized()
        // A self-chosen password is final. Existing two-password installers still issue temporary credentials.
        val id = operators.initialize(input.login, input.password, input.portalPassword,
            request.controlRequestId(), request.requestURI, mustChange = input.portalPassword != null)
            ?: throw ControlProblem(HttpStatus.CONFLICT,"OPERATOR_ALREADY_INITIALIZED","login","Operator already initialized.")
        return mapOf("userId" to id)
    }
}
