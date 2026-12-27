package org.zooway.control.billing

import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.lease.LeaseReturnManager
import org.zooway.control.billing.lease.LeaseReturnService
import org.zooway.control.billing.lease.PrepaidLeaseManager
import org.zooway.control.billing.lease.PrepaidLeaseService
import org.zooway.control.billing.ledger.BillingAdjustmentRepo
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.reports.SupplierStatementManager
import org.zooway.control.billing.reports.SupplierStatementService
import org.zooway.control.billing.reports.WalletHistoryQuery
import org.zooway.control.billing.settlement.BillingLedgerManager
import org.zooway.control.billing.settlement.BillingLedgerService
import org.zooway.control.billing.wallet.WalletAdmissionManager
import org.zooway.control.billing.wallet.WalletAdmissionService
import org.zooway.control.billing.wallet.WalletFundingService
import org.zooway.control.billing.wallet.WalletManager
import org.zooway.control.billing.wallet.WalletQuery
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.PrepaidLeaseSettings
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.publishing.InboxManager
import org.zooway.control.publishing.InboxQuery
import org.zooway.control.publishing.InboxRepo
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

/** One data source and transaction template, exactly as in the Control context. No mocks. */
internal class WalletFixture(db: JdbcTemplate, tx: TransactionTemplate, pricing: PricingQuery) {
    val repo = WalletRepo(db)
    val query = WalletQuery(db)
    val history = WalletHistoryQuery(db)
    private val teams = TeamRepo(db)
    private val ledger = BillingLedgerRepo(db)
    private val audit = OperatorAuditRepo(db)
    val funding = WalletFundingService(WalletManager(tx, teams, repo, ledger, audit), query)
    val admission = WalletAdmissionService(
        WalletAdmissionManager(tx, teams, PortalKeyRepo(db), repo, ledger, TokenWindowRepo(db), audit),
        pricing, query, ledger, repo, InboxManager(tx, InboxRepo(db), teams), InboxQuery(db),
    )
}

internal fun billingLedger(db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper, pricing: PricingQuery,
                           journal: BillingEvidenceJournal = BillingEvidenceJournal(mapper)): BillingLedgerService {
    val ledger = BillingLedgerRepo(db)
    val wallets = WalletRepo(db)
    val audit = OperatorAuditRepo(db)
    val changes = BillingLedgerManager(tx, TeamRepo(db), ledger, wallets, BillingAdjustmentRepo(db), audit)
    return BillingLedgerService(ledger, changes, wallets, TokenWindowRepo(db), AccountRepo(db), mapper, pricing, journal, audit)
}

internal fun prepaidLeases(db: JdbcTemplate, tx: TransactionTemplate, pricing: PricingQuery, settings: PrepaidLeaseSettings) =
    PrepaidLeaseService(PrepaidLeaseManager(tx, TeamRepo(db), WalletRepo(db), BillingLedgerRepo(db), settings), pricing)

internal fun leaseReturns(db: JdbcTemplate, tx: TransactionTemplate) =
    LeaseReturnService(LeaseReturnManager(tx, WalletRepo(db), BillingLedgerRepo(db)))

internal fun supplierStatements(reports: BillingReportQuery, db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper) =
    SupplierStatementService(reports, SupplierStatementManager(tx, BillingLedgerRepo(db), mapper), mapper)
