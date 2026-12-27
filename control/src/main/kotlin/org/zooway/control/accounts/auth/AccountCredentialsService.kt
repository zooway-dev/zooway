package org.zooway.control.accounts.auth

import org.zooway.common.access.ModelApiProbe
import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.bearer
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.operator
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.operatorPasswordConflict
import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

@Component
internal class AccountCredentialsService(
    env: Environment,
    private val queries: SessionQuery,
    private val sessions: SessionManager,
    private val passwords: PasswordHashClient,
    private val config: SystemConfigRepo,
) {
    private val admin = env.getRequiredProperty("control.accounts.admin-token")
    private val service = env.getRequiredProperty("control.accounts.service-token")

    init {
        require(admin.length in 32..512 && service.length in 32..512 && admin != service) {
            "Accounts require two distinct admin and service tokens of 32 to 512 characters"
        }
    }

    fun acceptsAdmin(token: String) = MessageDigest.isEqual(admin.toByteArray(), token.toByteArray())

    fun confirmsModelApi(challenge: String, receipt: String?): Boolean {
        val expected = ModelApiProbe.receipt(config.modelApiProbeKey, challenge) ?: return false
        return receipt?.length == expected.length && MessageDigest.isEqual(expected.toByteArray(), receipt.toByteArray())
    }
    fun admin(request: HttpServletRequest) {
        request.operator()
    }
    fun operatorDigest(request: HttpServletRequest) =
        forwarded(request, WebAudience.ADMIN)?.digest ?: credentialDigest(request.bearer())

    fun verifyOperatorRead(request: HttpServletRequest, route: String) {
        val actor = request.operator()
        val current = lookup(WebAudience.ADMIN,operatorDigest(request))
        if (current.userId != actor.userId || !org.zooway.common.access.operatorAllows(current.permissions,route,"GET"))
            org.zooway.control.http.forbidden()
    }

    fun gateway(request: HttpServletRequest) = requireToken(request, service)

    private fun requireToken(request: HttpServletRequest, expected: String) {
        if (!MessageDigest.isEqual(expected.toByteArray(), request.bearer().toByteArray())) unauthorized()
    }

    fun login(name: String, password: String): String {
        val login = name.trim().lowercase()
        val user = queries.portalPassword(login)
        if (!passwords.matchesPassword(password, user?.second) || user == null) unauthorized(LOGIN_FAILED)
        sessions.expireSessions(WebAudience.PORTAL)
        // BCrypt ran outside the transaction. Either disable waits and revokes this session, or the
        // locking read observes the disabled user. Recheck the exact credentials used above.
        return sessions.loginPortal(user.first, login, user.second)
    }

    private fun authenticateOperator(name: String, password: String, failureMessage: String): OperatorPassword {
        val row = queries.operatorPassword(name.trim().lowercase())
        if (!passwords.matchesPassword(password, row?.hash) || row == null) unauthorized(failureMessage)
        return row
    }

    /** A valid temporary password can only be exchanged for a new password. No session is issued. */
    fun loginOperator(name: String, password: String): String? {
        val operator = authenticateOperator(name, password, LOGIN_FAILED)
        if (operator.mustChange) return null
        sessions.expireSessions(WebAudience.ADMIN)
        return sessions.loginOperator(operator.id, name.trim().lowercase(), operator.epoch)
    }

    fun changeOperatorPassword(name: String, current: String, replacement: String, requestId: String?, route: String) {
        val operator = authenticateOperator(name, current, PASSWORD_CHANGE_FAILED)
        if (current == replacement) throw ControlProblem(HttpStatus.BAD_REQUEST,
            "OPERATOR_PASSWORD_UNCHANGED", "newPassword", "Choose a new operator password.")
        val portalHash = queries.portalHash(operator.id)
        if (passwords.matchesPassword(replacement, portalHash)) throw operatorPasswordConflict("newPassword")
        sessions.changeOperatorPassword(operator, passwords.hashPassword(replacement), portalHash, requestId, route)
    }

    fun portalPasswordStatus(user: UUID, digest: String) = queries.portalPasswordStatus(user, digest)

    fun changePortalPassword(digest: String, current: String, replacement: String) {
        val user = lookup(WebAudience.PORTAL, digest).userId
        val previous = queries.portalHash(user)
        if (!passwords.matchesPassword(current, previous) || previous.isNullOrEmpty())
            throw ControlProblem(HttpStatus.BAD_REQUEST, "CURRENT_PASSWORD_INVALID", "", uiText("auth.wrongPortalPassword"))
        val operatorHash = sessions.localOperatorHash(user)
        if (current == replacement || passwords.matchesPassword(replacement, operatorHash))
            throw ControlProblem(HttpStatus.BAD_REQUEST, "PORTAL_PASSWORD_CONFLICT", "", uiText("auth.resetPasswordConflict"))
        sessions.changePortalPassword(user, digest, previous, passwords.hashPassword(replacement), operatorHash)
    }

    fun setPortalPassword(actor: OperatorIdentity, digest: String, current: String, replacement: String) {
        val operator = queries.operatorPassword(actor.login)
        if (!passwords.matchesPassword(current, operator?.hash) || operator == null || operator.id != actor.userId)
            throw ControlProblem(HttpStatus.BAD_REQUEST, "CURRENT_PASSWORD_INVALID", "", uiText("auth.wrongOperatorPassword"))
        if (current == replacement) throw operatorPasswordConflict("newPassword")
        sessions.setPortalPassword(operator, digest, passwords.hashPassword(replacement))
    }

    fun operatorSession(token: String, loginResponse: Boolean = false): OperatorIdentity {
        val reason = LOGIN_FAILED.takeIf { loginResponse }
        if (!token.startsWith("lgo_")) unauthorized(reason)
        return queries.lookup(WebAudience.ADMIN, credentialDigest(token), reason).operator()
    }

    fun lookup(audience: WebAudience, digest: String): WebSession = queries.lookup(audience, digest)

    /** Only the Control proxy sets this header, with its own service credential. */
    fun forwarded(request: HttpServletRequest, audience: WebAudience): WebSession? {
        val encoded = request.getHeader(WebSession.HEADER) ?: return null
        gateway(request)
        val session = runCatching {
            JsonMapper.shared().readValue(Base64.getUrlDecoder().decode(encoded), WebSession::class.java)
        }.getOrElse { unauthorized() }
        if (session.audience != audience || !session.expiresAt.isAfter(java.time.Instant.now())) unauthorized()
        return session
    }

    fun logoutOperator(request: HttpServletRequest) {
        val actor = request.operator()
        sessions.logoutOperator(actor, operatorDigest(request))
    }

    fun user(request: HttpServletRequest): UUID = lookup(WebAudience.PORTAL, portalDigest(request)).userId

    fun optionalUser(request: HttpServletRequest): UUID? =
        if (request.getHeader(HttpHeaders.AUTHORIZATION) == null && request.getHeader(WebSession.HEADER) == null) null else user(request)

    fun portalDigest(request: HttpServletRequest): String =
        forwarded(request, WebAudience.PORTAL)?.digest ?: directPortalDigest(request)

    private fun directPortalDigest(request: HttpServletRequest): String {
        val token = request.bearer()
        if (!token.startsWith(WebAudience.PORTAL.prefix)) unauthorized()
        return credentialDigest(token)
    }

    fun logout(request: HttpServletRequest) = sessions.logout(portalDigest(request))
}
