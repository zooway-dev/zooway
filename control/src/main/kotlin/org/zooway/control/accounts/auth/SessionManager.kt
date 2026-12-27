package org.zooway.control.accounts.auth

import org.zooway.common.i18n.uiText
import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.audit.currentAuditSourceIp
import org.zooway.control.http.conflict
import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal val LOGIN_FAILED: String get() = uiText("auth.loginFailed")
internal val PASSWORD_CHANGE_FAILED: String get() = uiText("auth.passwordChange")

@Component
internal class SessionManager(
    private val writes: TransactionTemplate,
    private val accounts: AccountRepo,
    private val operators: OperatorAccountRepo,
    private val audit: OperatorAuditRepo,
) {
    /** Run before the issuance transaction. Cleanup must not hold a session lock while we wait for its owner. */
    fun expireSessions(audience: WebAudience) {
        if (audience == WebAudience.ADMIN) operators.expireSessions() else accounts.expireSessions()
    }

    fun loginPortal(user: UUID, login: String, hash: String): String =
        checkNotNull(writes.execute { issuePortal(user, login, hash) })

    fun loginOperator(user: UUID, login: String, epoch: Long): String =
        checkNotNull(writes.execute { issueOperator(user, login, epoch) })

    /** The external caller holds the explicitly verified binding; a password caller supplies the hash it matched. */
    fun issuePortal(user: UUID, login: String, passwordHash: String?, provider: String? = null,
                    request: HttpServletRequest? = null, jitProvisioned: Boolean = false): String {
        val token = newSecret(WebAudience.PORTAL.prefix)
        val added = accounts.issueSession(credentialDigest(token), user, provider != null, login, passwordHash)
        if (added == 0) unauthorized(LOGIN_FAILED.takeIf { provider == null })
        audit.auditChange("auth.login","user",user,actor=user,login=login,
            summary=provider?.let { mapOf("providerId" to it, "jitProvisioned" to jitProvisioned) }.orEmpty(),sourceRequest=request)
        return token
    }

    fun issueOperator(user: UUID, login: String, epoch: Long, provider: String? = null, request: HttpServletRequest? = null): String {
        val token = newSecret(WebAudience.ADMIN.prefix)
        val added = operators.issueSession(credentialDigest(token), user, epoch, provider != null)
        if (added == 0) unauthorized(LOGIN_FAILED.takeIf { provider == null })
        audit.auditChange("auth.login","operator",user,actor=user,actorType="operator",login=login,
            summary=provider?.let { mapOf("providerId" to it) }.orEmpty(),sourceRequest=request)
        return token
    }

    // Both credentials can change concurrently on different nodes. The shared owner row orders the writes
    // before checking the other credential again. All BCrypt work finishes before taking this short lock.
    fun changeOperatorPassword(operator: OperatorPassword, hash: String, portalHash: String?, requestId: String?, route: String) {
        writes.executeWithoutResult {
            val portal = accounts.lockPortalPassword(operator.id)
            if (portal.hash.takeIf { portal.enabled } != portalHash) unauthorized(PASSWORD_CHANGE_FAILED)
            val (id, login) = operators.changePassword(operator.id, operator.epoch, operator.hash, hash)
                ?: unauthorized(PASSWORD_CHANGE_FAILED)
            audit.passwordChanged(id, login, requestId.orEmpty(), route, currentAuditSourceIp())
        }
    }

    fun setPortalPassword(operator: OperatorPassword, digest: String, hash: String) {
        writes.executeWithoutResult {
            accounts.lockPortalPassword(operator.id)
            if (!accounts.setInitialPortalPassword(operator.id, digest, operator.hash, hash))
                conflict(uiText("auth.portalSetupUnavailable"))
            audit.auditChange("operator.portal_password_set", "user", operator.id)
        }
    }

    fun localOperatorHash(user: UUID) = accounts.localOperatorHash(user)

    fun changePortalPassword(user: UUID, digest: String, previous: String, hash: String, operatorHash: String?) {
        writes.executeWithoutResult {
            // As in mailbox recovery, the owner UPDATE serializes against an operator password change.
            // Recheck the other credential only after the UPDATE to reject stale BCrypt results.
            if (!accounts.changePortalPassword(user, digest, previous, hash)) unauthorized()
            if (accounts.localOperatorHash(user) != operatorHash) conflict(uiText("auth.resetPasswordConflict"))
            audit.auditChange("user.password_changed", "user", user, actor = user)
        }
    }

    fun logoutOperator(actor: OperatorIdentity, digest: String) {
        writes.executeWithoutResult {
            val removed = operators.revokeSession(digest)
            if (removed > 0) audit.auditChange("auth.logout","operator",actor.userId,actor=actor.userId,actorType="operator",login=actor.login)
        }
    }

    fun logout(digest: String) {
        writes.executeWithoutResult {
            val owner = accounts.revokeSession(digest) ?: unauthorized()
            audit.auditChange("auth.logout","user",owner,actor=owner)
        }
    }
}
