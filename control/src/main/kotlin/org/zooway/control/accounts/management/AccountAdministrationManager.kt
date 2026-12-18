package org.zooway.control.accounts.management

import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.configureWallet
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class AccountAdministrationManager(
    private val tx: TransactionTemplate,
    private val accounts: AccountRepo,
    private val teams: TeamRepo,
    private val wallets: WalletRepo,
    private val audit: OperatorAuditRepo,
    private val state: OperatorSystemRepo,
) {
    fun createUser(id: UUID, login: String, hash: String, contacts: Contacts) {
        tx.executeWithoutResult {
            accounts.createLocal(id, label(login, 80).lowercase(), hash, contacts.emailValue().orEmpty(), contacts.phoneValue().orEmpty())
            audit.auditChange("user.created", "user", id)
        }
    }

    fun createTeam(id: UUID, name: String, mode: String, currency: String?, creditLimit: BigDecimal?, expiresAt: Instant?) {
        tx.executeWithoutResult {
            teams.createManagedTeam(id, label(name, 120), expiresAt)
            tx.configureWallet(teams, wallets, audit, id, mode, currency, creditLimit, newTeam = true)
            val summary = mutableMapOf("billingMode" to mode)
            expiresAt?.let { summary["expiresAt"] = it.toString() }
            audit.auditChange("team.created", "team", id, id, summary = summary)
        }
    }

    fun updateTeam(id: UUID, expiresAt: Instant?, neverExpires: Boolean, validate: (Boolean) -> Unit) {
        tx.executeWithoutResult {
            val requested = expiresAt != null || neverExpires
            validate(requested)
            if (!requested) return@executeWithoutResult
            if (!teams.setTeamExpiry(id, expiresAt)) missing()
            audit.auditChange("team.expiry_updated", "team", id, id, summary = mapOf(
                "expiresAt" to expiresAt?.toString(), "neverExpires" to neverExpires))
        }
    }

    fun addMember(team: UUID, user: UUID, teamAdmin: Boolean?, grant: () -> Boolean) {
        tx.executeWithoutResult {
            val admin = grant()
            val action = if (teamAdmin == null) "team.member_added" else "team.member_role_updated"
            audit.auditChange(action, "user", user, team, summary = mapOf("teamAdmin" to admin))
        }
    }

    fun removeMember(team: UUID, user: UUID, withdraw: () -> MembershipRemoval) {
        tx.executeWithoutResult {
            val result = withdraw()
            if (!result.changed) return@executeWithoutResult
            val action = if (result.lostAccess) "team.member_removed" else "team.member_source_removed"
            audit.auditChange(action, "user", user, team, summary = mapOf("revokedKeys" to result.revokedKeys))
        }
    }

    fun importMember(sourceId: String, change: () -> Boolean): Boolean {
        if (sourceId == "manual" || isDirectorySourceKey(sourceId) || label(sourceId, 128) != sourceId)
            badInput("Expected a distinct organization membership source")
        return checkNotNull(tx.execute { change() })
    }

    @Transactional
    fun models(team: UUID, models: Set<String>) {
        val names = models.map { label(it, 256) }.distinct()
        if (teams.setModels(team, names) == 0) missing()
        audit.auditChange("team.models_updated", "team", team, team, summary = mapOf("modelCount" to names.size))
    }

    fun importOrganization(dryRun: Boolean, rowCount: Int, apply: () -> List<ImportedRow>): AccountImportResult {
        return checkNotNull(tx.execute { status ->
            // Opposing subtree moves must see committed paths. Provisioning also locks the
            // singleton before a user, so a concurrent promotion cannot bypass profile checks.
            // Only bounded admin writes wait here. Password work finishes before this lock.
            state.lockChanges()
            val items = apply()
            if (dryRun) status.setRollbackOnly()
            else audit.auditChange("org.imported", "organization", "", summary = mapOf("rows" to rowCount,
                "changed" to items.count { it.changed }))
            AccountImportResult(dryRun, rowCount, items.sortedBy { it.index })
        })
    }
}
