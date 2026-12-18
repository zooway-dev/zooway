package org.zooway.control.observability.fixture

import org.zooway.control.billing.ledger.TokenWindowRepo
import org.zooway.control.billing.settlement.BillingLedgerService
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.InferenceRetention
import org.zooway.control.customerrate.CustomerRateRepo
import org.zooway.control.observability.archive.RequestArchiveQuery
import org.zooway.control.observability.archive.RequestArchiveRepo
import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.archive.TraceQuery
import org.zooway.control.observability.archive.TraceRepo
import org.zooway.control.observability.archive.TraceService
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.InferenceFacade
import org.zooway.control.observability.inference.InferenceFrameRepo
import org.zooway.control.observability.inference.InferenceRecordService
import org.zooway.control.observability.inference.query.InferenceFrameQuery
import org.zooway.control.observability.inference.query.InferencePageQuery
import org.zooway.control.observability.ingest.BillingEventFacade
import org.zooway.control.observability.ingest.BillingEventService
import org.zooway.control.observability.ingest.BillingReceiptManager
import org.zooway.control.observability.ingest.ModelRequestRepo
import org.zooway.control.observability.ingest.ReportCommitManager
import org.zooway.control.observability.ingest.ReportCommitService
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.ingest.ReportSourceRepo
import org.zooway.control.observability.ingest.ReportSummaryManager
import org.zooway.control.routing.ChannelHealthRepo
import org.zooway.control.slots.SlotRepo
import org.zooway.control.tasks.MediaBatchRepo
import org.zooway.control.tasks.TaskReceiptRepo
import org.zooway.control.tasks.store.AsyncTaskQuery
import org.zooway.control.tasks.store.AsyncTaskRepo
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal fun traceService(db: JdbcTemplate, mapper: ObjectMapper, elastic: ElasticLogs? = null, history: ElasticLogs? = elastic) =
    TraceService(TraceQuery(db, mapper), TraceRepo(db), mapper, elastic, history)

internal fun inferenceRecords(db: JdbcTemplate, mapper: ObjectMapper, history: InferenceRetention, tx: TransactionTemplate,
                              external: ExternalObservability? = null) =
    InferenceRecordService(InferenceFrameQuery(db), InferenceFrameRepo(db, mapper, tx), mapper, history, external)

internal fun requestArchives(db: JdbcTemplate, history: InferenceRetention, tx: TransactionTemplate,
                             external: ExternalObservability? = null) =
    RequestArchiveService(RequestArchiveQuery(db), RequestArchiveRepo(db, tx), history, external)

internal fun billingEvents(db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper, ledger: BillingLedgerService) =
    BillingEventFacade(BillingEventService(BillingReceiptManager(tx, WalletRepo(db), ChannelHealthRepo(db)),
        TaskReceiptRepo(db, mapper), MediaBatchRepo(db), AsyncTaskRepo(db), AsyncTaskQuery(db),
        reportSummaries(db, mapper, tx, InferenceRetention(Duration.ofDays(30)))), ledger)

private fun reportSummaries(db: JdbcTemplate, mapper: ObjectMapper, tx: TransactionTemplate, history: InferenceRetention) =
    ReportSummaryManager(ModelRequestRepo(db, mapper, tx), CustomerRateRepo(db), TokenWindowRepo(db), tx, mapper, history)

/** The reader and the receipt writer share the caller's database and retention settings. */
internal class RequestHistoryFixture(
    private val db: JdbcTemplate, private val history: InferenceRetention, private val tx: TransactionTemplate,
    val external: ExternalObservability? = null,
) {
    private val mapper = JsonMapper.shared()
    private val summaries = writer(mapper)

    fun writer(mapper: ObjectMapper) = reportSummaries(db, mapper, tx, history)

    val reader = queries(traceService(db, mapper, external?.elastic, external?.archive),
        inferenceRecords(db, mapper, history, tx, external))

    fun queries(traces: TraceService, records: InferenceRecordService) =
        InferenceFacade(InferencePageQuery(db, tx), InferenceFrameQuery(db), traces, records, history, external)

    fun store(events: List<ObjectNode>, externalTrace: Boolean = external?.elastic != null) = summaries.store(events, externalTrace)

    fun page(page: Int, size: Int, from: Instant?, to: Instant?, filters: Map<String, String>, owner: UUID? = null) =
        reader.page(page, size, from, to, filters, owner)

    fun finalAttempt(team: UUID, user: UUID, request: String) = reader.finalAttempt(team, user, request)
}

internal fun reportIngestion(db: JdbcTemplate, tx: TransactionTemplate, mapper: ObjectMapper, traces: TraceService,
                             acceptBilling: (List<JsonNode>) -> Boolean, inference: InferenceRecordService,
                             requests: RequestHistoryFixture, archives: RequestArchiveService): ReportIngestionFacade {
    val sources = ReportSourceRepo(db)
    val transactions = ReportCommitManager(tx, sources, SlotRepo(db, mapper))
    val commits = ReportCommitService(transactions, sources, requests.writer(mapper))
    return ReportIngestionFacade(commits, mapper, traces, acceptBilling, inference, archives, requests.external)
}
