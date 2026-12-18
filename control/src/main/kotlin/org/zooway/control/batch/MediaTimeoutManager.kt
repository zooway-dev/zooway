package org.zooway.control.batch

import org.zooway.control.tasks.MediaBatchRepo
import org.zooway.control.tasks.TaskReceiptRepo
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.support.TransactionTemplate

internal class MediaTimeoutManager(
    private val repo: MediaBatchRepo,
    private val receipts: TaskReceiptRepo,
    private val tx: TransactionTemplate,
    private val recoverSyncReceipt: (UUID) -> MediaResultEvidence,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${control.media.timeout-scan-interval:1m}")
    fun expire() {
        do {
            val children = tx.execute { expireItems() }
            val tasks = tx.execute { expireTasks() }
        } while (children == 64 || tasks == 64)
    }

    private fun expireItems(): Int {
        val rows = repo.lockExpiredItems()
        val (queued,sent) = rows.partition { it.second != "executing" }
        if (queued.isNotEmpty()) {
            val ids = queued.map { it.first }
            rejectUnsent(ids)
            repo.failExpiredItems(ids)
        }
        if (sent.isEmpty()) return rows.size
        val recovered = repo.restoreNativeItems(sent.map { it.first })
        val missing = mutableListOf<Review>()
        for ((request,_,endpoint) in sent) {
            if (request in recovered) continue
            val reason = when (recoverSyncReceipt(request)) {
                MediaResultEvidence.REJECTION_RECOVERED -> continue
                MediaResultEvidence.PROVIDER_ONLY -> "已收到供应商凭证，缺少可交付的媒体结果"
                MediaResultEvidence.MISSING -> "媒体批次外发后未收到完整结果"
            }
            missing.add(Review(request,endpoint,reason))
        }
        if (missing.isNotEmpty()) {
            repo.reviewItems(missing.map { it.request }.toTypedArray(), missing.map { it.reason }.toTypedArray())
            review(missing)
        }
        return rows.size
    }

    private data class Job(val request: UUID, val endpoint: String, val native: String, val sent: Boolean)

    private fun expireTasks(): Int {
        val jobs = repo.lockExpiredMediaTasks { r, _ ->
            Job(r.getObject(1, UUID::class.java), r.getString(2), r.getString(3), r.getBoolean(4))
        }
        val (queued,sent) = jobs.partition { !it.sent && it.native.isEmpty() }
        rejectUnsent(queued.map { it.request })
        if (sent.isEmpty()) return jobs.size
        // The query receipt may settle the original request. Mark only tasks left unresolved after replay.
        for (job in sent) if (job.native.isNotEmpty()) receipts.replay(job.endpoint, job.native)
        val missing = repo.reviewExpiredMediaTasks(sent.map { it.request }.toTypedArray()) { r, _ ->
            Review(r.getObject(1, UUID::class.java), r.getString(2), "异步媒体超过总执行期限，缺少最终结果或用量")
        }
        review(missing)
        return jobs.size
    }

    private fun rejectUnsent(requests: List<UUID>) {
        if (requests.isEmpty()) return
        val changed = repo.rejectUnsentMediaTasks(requests)
        repo.releaseUnsent(changed)
        repo.releaseUnsentMediaHolds(changed)
    }

    private data class Review(val request: UUID, val endpoint: String, val reason: String)

    private fun review(rows: List<Review>) {
        if (rows.isEmpty()) return
        repo.reviewTimedOutMedia(rows.map { it.request.toString() }.toTypedArray())
        repo.queueMediaTimeouts(rows.map { "media-timeout/${it.request}" }.toTypedArray(),
            rows.map { "${it.reason}，已转待核。endpoint=${it.endpoint} requestId=${it.request}" }.toTypedArray())
        rows.forEach { log.warn("media_result_timeout requestId={} endpoint={} reason={}",it.request,it.endpoint,it.reason) }
    }
}
