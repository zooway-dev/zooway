package org.zooway.control.accounts.operator

import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.access.TrialAuthorization
import org.zooway.common.delegation.TrialTarget
import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.PortalPassword
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

internal data class Provisioned(val userId: UUID, val diagnosticTeamId: UUID, val diagnosticKeyId: UUID)

@Component
internal class OperatorAccountManager(
    private val tx: TransactionTemplate,
    private val system: OperatorSystemRepo,
    private val accounts: AccountRepo,
    private val operators: OperatorAccountRepo,
    private val teams: TeamRepo,
    private val keys: PortalKeyRepo,
    private val audit: OperatorAuditRepo,
) {
    fun authorizeTrial(actor: OperatorIdentity, target: TrialTarget, authorizedAt: java.time.Instant,
                       identify: () -> ModelKeyIdentity?): TrialAuthorization = checkNotNull(tx.execute {
        // Two Control replicas can both see the third slot. Serialize just this operator's count
        // and audit update on the existing owner row. No network call or model execution holds it.
        if ("catalog" !in operators.lockPermissions(actor.userId, actor.epoch)) forbidden()
        if (audit.trialLimitReached(actor.userId)) throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, uiText("trial.limit"))
        val identity = identify() ?: missing()
        audit.auditChange("diagnostics.trial_authorized", "endpoint", target.endpointId, identity.teamId,
            summary = mapOf("keyId" to identity.keyId, "providerId" to target.providerId, "publicModel" to target.publicModel,
                "protocol" to target.protocol, "catalogRevision" to target.catalogRevision, "published" to target.published))
        TrialAuthorization(identity, target, authorizedAt)
    })

    fun authorizeDiagnostic(operation: String, target: String, identify: () -> ModelKeyIdentity?): ModelKeyIdentity =
        checkNotNull(tx.execute {
            val identity = identify() ?: missing()
            audit.auditChange("diagnostics.${operation}_authorized", if (operation == "probe") "endpoint" else "diagnostic_target",
                target, identity.teamId, summary = mapOf("keyId" to identity.keyId))
            identity
        })

    fun initialize(name: String, portalHash: String, operatorHash: String, requestId: String?, route: String, mustChange: Boolean): UUID? =
        tx.execute {
            val id = system.lockPendingOperator() ?: return@execute null
            accounts.initialize(id, name, portalHash)
            operators.initialize(id, name, operatorHash, mustChange)
            system.markOperatorInitialized()
            audit.initialized(id, name, requestId, route)
            id
        }

    /** Serialize security changes before locking the owner. Awaiting writers must see the preceding
     * administrator decision, including concurrent imports and global user disablement. */
    fun <T : Any> change(apply: () -> T): T = checkNotNull(tx.execute {
        system.lockChanges()
        apply()
    })

    fun create(id: UUID, name: String, portal: PortalPassword, existing: Boolean, hash: String,
               scopes: Set<String>, lookup: (UUID) -> DiagnosticSlot): Provisioned = change {
        if (!existing) {
            accounts.insertPortal(id, name, portal, "")
        } else if (accounts.lockPortalPassword(id) != portal) {
            // BCrypt used the earlier snapshot outside the transaction. Never link a changed credential on that proof.
            throw ControlProblem(HttpStatus.CONFLICT, "PORTAL_CREDENTIALS_CHANGED", "userId", "Portal credentials changed. Retry operator creation.")
        }
        operators.insert(id, name, hash, scopes, true, "")
        audit.auditChange("operator.created","operator",id,summary=mapOf("permissions" to scopes.sorted()))
        ensureDiagnostic(id, lookup(id))
    }

    /** Call after locking operator system state and the owner (or inserting the new owner). Ordinary operator
     * disable/enable keeps a live key; global user disable revokes it and a later explicit enable mints a new one. */
    fun ensureDiagnostic(id: UUID, slot: DiagnosticSlot): Provisioned {
        val team = slot.team
        if (slot.key != null) return Provisioned(id, team, slot.key)
        teams.ensureDiagnosticMember(id, team)
        val keyId = UuidV7.create()
        val secret = newSecret(ModelKeyFormat.PREFIX)
        keys.insertDiagnostic(keyId, credentialDigest(secret), id, team, ModelKeyFormat.masked(secret))
        return Provisioned(id, team, keyId)
    }

    fun owner(keyId: UUID, lookup: (UUID) -> Map<String, Any?>): Map<String, Any?> = checkNotNull(tx.execute {
        val owner = lookup(keyId)
        audit.auditChange("api_key.owner_viewed", "api_key", keyId, owner["teamId"] as UUID)
        owner
    })

    fun grant(userId: UUID, scope: String, enabled: Boolean, checkSecurity: (UUID) -> Unit) = change {
        accounts.lockStatus(userId)
        val old = operators.lockPermissions(userId)
        val next = if (enabled) old+scope else old-scope
        if ("security" in old && "security" !in next) checkSecurity(userId)
        if (old != next) operators.permissions(userId, next)
        audit.auditChange("operator.permissions_updated","operator",userId,summary=mapOf("scope" to scope,"enabled" to enabled))
    }

    fun status(userId: UUID, enabled: Boolean, checkSecurity: (UUID) -> Unit, lookup: (UUID) -> DiagnosticSlot) = change {
        val status = accounts.lockStatus(userId)
        if (enabled && status != "active") throw ControlProblem(HttpStatus.CONFLICT, "PORTAL_USER_DISABLED", "enabled", "Restore the portal user before enabling this operator.")
        if (!enabled) checkSecurity(userId)
        operators.status(userId, enabled)
        if (enabled) ensureDiagnostic(userId, lookup(userId))
        audit.auditChange("operator.status_updated","operator",userId,summary=mapOf("enabled" to enabled))
    }
}
