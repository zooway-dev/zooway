package org.zooway.control.accounts.management

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.configureWallet
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.label
import org.zooway.control.http.missing
import org.zooway.control.http.validationMessage
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.dao.ConcurrencyFailureException
import org.springframework.transaction.TransactionDefinition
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
    private val config: SystemConfigRepo,
) {
    private fun internalSite() = config.sitePreset() == "internal"

    fun createUser(id: UUID, login: String, hash: String, contacts: Contacts) {
        tx.executeWithoutResult {
            accounts.createLocal(id, label(login, 80).lowercase(), hash, contacts.emailValue().orEmpty(), contacts.phoneValue().orEmpty())
            audit.auditChange("user.created", "user", id)
        }
    }

    fun createTeam(id: UUID, name: String, mode: String, currency: String?, creditLimit: BigDecimal?, expiresAt: Instant?,
                   internalUse: Boolean = false) {
        tx.executeWithoutResult {
            if (internalUse && !internalSite()) forbidden(uiText("team.internalPreset"))
            teams.createManagedTeam(id, label(name, 120), expiresAt, internalUse)
            if (!internalUse) tx.configureWallet(teams, wallets, audit, id, mode, currency, creditLimit, newTeam = true)
            val summary = mutableMapOf<String, Any>("billingMode" to mode)
            if (internalUse) summary["internalUse"] = true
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
    fun models(team: UUID, models: Set<String>, expectedModels: Set<String>? = null, exclusions: Boolean = false) {
        val names = models.map { label(it, 256) }.distinct()
        val expected = expectedModels?.map { label(it, 256) }
        if (teams.setModels(team, names, expected, exclusions) == 0) {
            if (expected != null) conflict(validationMessage("409.team.grantsChanged"))
            missing()
        }
        if (exclusions) {
            val before = expected.orEmpty().toSet()
            audit.auditChange("team.diagnostic_exclusions_updated", "team", team, team,
                summary = mapOf("disabled" to (names - before), "enabled" to (before - names.toSet())))
        } else audit.auditChange("team.models_updated", "team", team, team, summary = mapOf("modelCount" to names.size))
    }

    // Read the terms, publication and all candidate prices in one snapshot with the grant.
    // A concurrent team update invalidates the snapshot. Never retry without a fresh review.
    fun addReviewedModel(team: UUID, before: Set<String>, model: String, verify: () -> Unit) {
        val review = TransactionTemplate(tx.transactionManager!!).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }
        try {
            review.executeWithoutResult {
                verify()
                models(team, before + model, before)
            }
        } catch (_: ConcurrencyFailureException) {
            conflict(uiText("pricing.grantChanged"))
        }
    }

    fun importOrganization(dryRun: Boolean, rowCount: Int, apply: (Boolean) -> List<ImportedRow>): AccountImportResult {
        return checkNotNull(tx.execute { status ->
            // Opposing subtree moves must see committed paths. Provisioning also locks the
            // singleton before a user, so a concurrent promotion cannot bypass profile checks.
            // Only bounded admin writes wait here. Password work finishes before this lock.
            state.lockChanges()
            val items = apply(internalSite())
            if (dryRun) status.setRollbackOnly()
            else audit.auditChange("org.imported", "organization", "", summary = mapOf("rows" to rowCount,
                "changed" to items.count { it.changed }, "internalDepartments" to items.count { it.internalUse == true }))
            AccountImportResult(dryRun, rowCount, items.sortedBy { it.index })
        })
    }
}
