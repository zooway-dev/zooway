package org.zooway.control.accounts.recovery

import org.zooway.control.accounts.keys.UserKeyImpact
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.audit.OperatorAuditRepo
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class UserLifecycleManager(
    private val tx: TransactionTemplate,
    private val system: OperatorSystemRepo,
    private val accounts: AccountRepo,
    private val operators: OperatorAccountRepo,
    private val keys: PortalKeyRepo,
    private val audit: OperatorAuditRepo,
) {
    fun detail(user: UUID, authorize: () -> Map<String, Any?>): Map<String, Any?> = checkNotNull(tx.execute {
        val profile = authorize()
        audit.auditChange("user.viewed", "user", user)
        profile
    })

    fun keyImpact(user: UUID, team: UUID?, inspect: () -> UserKeyImpact): UserKeyImpact = checkNotNull(tx.execute {
        val impact = inspect()
        audit.auditChange("user.key_impact_viewed", "user", user, team, summary = mapOf("scope" to impact.scope))
        impact
    })

    fun change(user: UUID, apply: (String) -> Unit) {
        tx.executeWithoutResult {
            system.lockChanges()
            val old = accounts.lockStatus(user)
            apply(old)
        }
    }

    fun patch(user: UUID, display: String?, external: String?, email: String?, phone: String?, fields: List<String>) {
        if (fields.isNotEmpty()) accounts.patchProfile(user, display, external, email, phone)
        audit.auditChange("user.profile_updated", "user", user, summary=mapOf("fields" to fields))
    }

    fun status(user: UUID, old: String, status: String, reason: String, checkSecurity: (UUID) -> Unit) {
        if (old == status) {
            audit.auditChange("user.status_unchanged", "user", user, summary=mapOf("status" to old))
            return
        }
        if (status == "active") {
            accounts.restore(user)
            audit.auditChange("user.restored", "user", user)
            return
        }
        val revoked = disable(user, reason, checkSecurity)
        audit.auditChange("user.disabled", "user", user, summary=mapOf("revokedKeys" to revoked))
    }

    /** Both lifecycle changes and directory synchronization already hold the singleton, then the owner row. */
    fun disable(user: UUID, reason: String, checkSecurity: (UUID) -> Unit): Int {
        checkSecurity(user)
        accounts.disable(user, reason)
        val revoked = keys.revokeUser(user)
        accounts.revokeAffinity(user)
        operators.disable(user)
        return revoked
    }
}
