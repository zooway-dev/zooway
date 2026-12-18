package org.zooway.control.batch

import org.zooway.control.billing.wallet.WalletAdmissionService
import org.zooway.control.config.BatchSettings
import org.zooway.control.config.MediaTaskSettings
import org.zooway.control.observability.ingest.BillingEventFacade
import org.zooway.control.tasks.MediaBatchRepo
import org.zooway.control.tasks.TaskReceiptRepo
import org.zooway.control.tasks.TaskSubmissionRepo
import org.zooway.control.tasks.TaskSubmissionService
import org.zooway.control.tasks.metering.MediaMeterService
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

internal fun taskSubmissions(db: JdbcTemplate, mapper: ObjectMapper, tx: TransactionTemplate,
                             wallets: WalletAdmissionService, batchSettings: BatchSettings = BatchSettings(),
                             mediaSettings: MediaTaskSettings = MediaTaskSettings()): TaskSubmissionService {
    val submissions = TaskSubmissionRepo(db, mapper)
    val manager = BatchConfiguration().taskSubmissionManager(submissions, MediaBatchRepo(db), mapper, tx, wallets)
    return TaskSubmissionService(submissions, manager, TaskReceiptRepo(db, mapper), mapper, batchSettings, mediaSettings)
}

internal fun mediaBatchJobs(db: JdbcTemplate, mapper: ObjectMapper, events: BillingEventFacade,
                            wallets: WalletAdmissionService, settings: MediaTaskSettings = MediaTaskSettings()): MediaBatchService {
    val repo = MediaBatchRepo(db)
    val manager = BatchConfiguration().mediaBatchManager(repo, mapper, settings, events, wallets)
    return MediaBatchService(repo, MediaBatchQuery(db, mapper), manager, mapper)
}

internal fun mediaTimeouts(db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper, batches: MediaBatchService) =
    BatchConfiguration().mediaTimeoutManager(MediaBatchRepo(db), TaskReceiptRepo(db, mapper), tx, batches)

internal fun mediaMetering(db: JdbcTemplate, tx: TransactionTemplate, events: BillingEventFacade,
                           mapper: ObjectMapper): MediaMeterService {
    val receipts = TaskReceiptRepo(db, mapper)
    return MediaMeterService(receipts, BatchConfiguration().mediaMeterManager(receipts, tx, events), mapper)
}

internal fun batchMetering(db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper,
                           events: BillingEventFacade): BatchMeteringService {
    val repo = BatchMeterRepo(db)
    return BatchMeteringService(repo, BatchTaskQuery(db), BatchConfiguration().batchMeterManager(repo, tx, mapper, events), mapper)
}

internal fun batchTimeouts(db: JdbcTemplate, tx: TransactionTemplate) = BatchTimeoutManager(BatchMeterRepo(db), tx)

internal fun batchReconciliation(db: JdbcTemplate) = BatchReconciliationService(BatchMeterRepo(db), BatchTaskQuery(db))
