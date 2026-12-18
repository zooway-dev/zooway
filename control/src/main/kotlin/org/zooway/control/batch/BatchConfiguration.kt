package org.zooway.control.batch

import org.zooway.control.billing.wallet.WalletAdmissionService
import org.zooway.control.config.MediaTaskSettings
import org.zooway.control.observability.ingest.BillingEventFacade
import org.zooway.control.tasks.MediaBatchRepo
import org.zooway.control.tasks.TaskReceiptRepo
import org.zooway.control.tasks.TaskSubmissionManager
import org.zooway.control.tasks.TaskSubmissionRepo
import org.zooway.control.tasks.metering.MediaMeterManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Configuration(proxyBeanMethods = false)
internal class BatchConfiguration {
    @Bean
    fun batchMeterManager(repo: BatchMeterRepo, tx: TransactionTemplate, mapper: ObjectMapper,
                          events: BillingEventFacade) =
        BatchMeterManager(repo, tx, mapper, events::acceptBatch, events::batchUsage)

    @Bean
    fun mediaBatchManager(repo: MediaBatchRepo, mapper: ObjectMapper, settings: MediaTaskSettings,
                          events: BillingEventFacade, wallets: WalletAdmissionService) =
        MediaBatchManager(repo, mapper, settings, events::accept) { input, mode ->
            wallets.reserve(input, accounting = mode)
        }

    @Bean
    fun mediaTimeoutManager(repo: MediaBatchRepo, receipts: TaskReceiptRepo, tx: TransactionTemplate,
                            batches: MediaBatchService) =
        MediaTimeoutManager(repo, receipts, tx, batches::recoverSyncReceipt)

    @Bean
    fun taskSubmissionManager(submissions: TaskSubmissionRepo, media: MediaBatchRepo, mapper: ObjectMapper,
                              tx: TransactionTemplate, wallets: WalletAdmissionService) =
        TaskSubmissionManager(submissions, media, mapper, tx,
            { input, mode -> wallets.reserve(input, preparingNewTask = true, accounting = mode) },
            wallets::rejectMediaWallet)

    @Bean
    fun mediaMeterManager(receipts: TaskReceiptRepo, tx: TransactionTemplate, events: BillingEventFacade) =
        MediaMeterManager(receipts, tx, events::accept)
}
