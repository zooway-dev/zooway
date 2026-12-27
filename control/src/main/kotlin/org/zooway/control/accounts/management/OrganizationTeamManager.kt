package org.zooway.control.accounts.management

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.billing.wallet.configureWallet
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class OrganizationTeamManager(
    private val teams: TeamRepo,
    private val wallets: WalletRepo,
    private val tx: TransactionTemplate,
    private val audit: OperatorAuditRepo,
) {
    // Directory sync and manual import both hold the operator singleton until the transaction ends.
    fun save(update: TeamUpdate): ImportedRow {
        val (index, id, old, next) = update
        val result = ImportedRow(index, "team", id, old != next, next.internalUse, next.billingMode)
        if (old == next) return result
        if (old == null) {
            teams.createDepartment(id, next)
            if (!next.internalUse) tx.configureWallet(teams, wallets, audit, id, next.billingMode, "CNY", newTeam = true)
        } else teams.updateSubtree(id, old, next)
        return result
    }
}
