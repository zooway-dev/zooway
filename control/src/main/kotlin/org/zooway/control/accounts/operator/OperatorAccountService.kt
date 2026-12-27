package org.zooway.control.accounts.operator

import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.delegation.TrialTarget
import org.zooway.common.access.operatorPermissions
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.OperatorSystemQuery
import org.zooway.control.accounts.store.AccountQuery
import org.zooway.control.accounts.store.PortalPassword
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.operatorPasswordConflict
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

/** Operator credentials never share a password hash or a session with the linked portal identity. */
@Service
internal class OperatorAccountService(
    private val passwords: PasswordHashClient,
    private val changes: OperatorAccountManager,
    private val system: OperatorSystemQuery,
    private val accounts: AccountQuery,
    private val operators: OperatorQuery,
) {
    class Create(val login: String, val password: String, val permissions: Set<String>, val userId: UUID? = null,
                 val portalPassword: String? = null)

    fun authorizeTrial(actor: OperatorIdentity, target: TrialTarget, attempt: AuditAttempt) =
        changes.authorizeTrial(actor, target, attempt.created.toInstant()) { system.diagnosticIdentity(actor.userId) }

    fun authorizeDiagnostic(userId: UUID, operation: String, target: String): ModelKeyIdentity {
        if (operation !in setOf("probe", "invoke") || target.isBlank() || target.length > 256 || target.any(Char::isISOControl)) badInput("Invalid diagnostic target")
        return changes.authorizeDiagnostic(operation, target) { system.diagnosticIdentity(userId) }
    }

    fun initialize(login: String, password: String, portalPassword: String?, requestId: String?, route: String,
                   mustChange: Boolean = true): UUID? {
        if (!system.operatorInitializationPending()) return null
        val name = label(login, 80).lowercase()
        val portalHash = portalPassword?.let { independentPortalPassword(it, password) }.orEmpty()
        val operatorHash = passwords.hashPassword(password)
        return changes.initialize(name, portalHash, operatorHash, requestId, route, mustChange)
    }

    fun create(input: Create): Provisioned {
        val name = label(input.login, 80).lowercase()
        if (input.permissions.isEmpty() || !operatorPermissions.containsAll(input.permissions))
            throw ControlProblem(HttpStatus.BAD_REQUEST, "OPERATOR_PERMISSIONS_INVALID", "permissions", "Select at least one valid operator permission.")
        val user = input.userId
        val portal = if (user == null) {
            val portalPassword = input.portalPassword ?: throw ControlProblem(HttpStatus.BAD_REQUEST,
                "PORTAL_PASSWORD_REQUIRED", "portalPassword", "Provide a separate portal password for the new user.")
            PortalPassword(true, independentPortalPassword(portalPassword, input.password))
        } else {
            if (input.portalPassword != null) throw ControlProblem(HttpStatus.BAD_REQUEST, "PORTAL_PASSWORD_ALREADY_SET", "portalPassword", "The linked user already has portal credentials.")
            val previous = accounts.portalPassword(user)
            if (previous.enabled && passwords.matchesPassword(input.password, previous.hash)) throw operatorPasswordConflict("password")
            previous
        }
        val operatorHash = passwords.hashPassword(input.password)
        val id = user ?: UuidV7.create()
        return changes.create(id, name, portal, user != null, operatorHash, input.permissions, operators::diagnosticSlot)
    }

    fun owner(keyId: UUID) = changes.owner(keyId, operators::owner)

    fun grant(userId: UUID, scope: String, enabled: Boolean) =
        changes.grant(userId, scope, enabled, operators::retainLocalSecurity)

    fun status(userId: UUID, enabled: Boolean) =
        changes.status(userId, enabled, operators::retainLocalSecurity, operators::diagnosticSlot)

    private fun independentPortalPassword(portal: String, operator: String): String {
        if (portal == operator) throw operatorPasswordConflict("portalPassword")
        return passwords.hashPassword(portal)
    }
}
