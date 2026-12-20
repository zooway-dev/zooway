package org.zooway.control.batch

import org.zooway.common.i18n.uiText
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class BatchTimeoutManager(private val repo: BatchMeterRepo, private val tx: TransactionTemplate) {
    private val log = LoggerFactory.getLogger(javaClass)
    private data class Timeout(val job: String, val request: UUID, val endpoint: String, val release: Boolean)

    @Scheduled(fixedDelayString = "\${control.batch.timeout-scan-interval:1m}")
    fun expire() {
        do {
            val expired = tx.execute {
                // The collector and timeout worker both change this job. Lock it through marking review,
                // returning any permits and queuing alerts so a second Control or a late finish sees one outcome.
                // A receipt or a manual recheck can arrive between the deadline and this scan. Preserve its one fetch.
                val jobs = repo.expireDueBatches { r, _ ->
                    Timeout(r.getString(1), r.getObject(2,UUID::class.java), r.getString(3), r.getBoolean(4))
                }
                if (jobs.isNotEmpty()) {
                    repo.reviewTimedOutBatches(jobs.map { it.request })
                    repo.releaseTimedOut(jobs.filter { it.release }.map { it.request })
                    repo.queueBatchTimeouts(jobs.map { "batch-timeout/${it.request}" }.toTypedArray(),
                        jobs.map { uiText("batch.timeout", it.job, it.endpoint, it.request) }.toTypedArray())
                }
                jobs
            }.orEmpty()
            for (job in expired) log.warn("batch_result_timeout requestId={} batchId={} endpoint={} forceRelease={}", job.request, job.job, job.endpoint, job.release)
        } while (expired.size == 64)
    }
}
