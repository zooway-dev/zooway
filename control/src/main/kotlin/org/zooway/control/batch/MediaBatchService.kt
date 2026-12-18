package org.zooway.control.batch

import org.zooway.common.billing.WalletReservation
import org.zooway.common.media.MediaBatch
import org.zooway.control.http.badInput
import org.zooway.control.tasks.MediaBatchRepo
import java.sql.ResultSet
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class MediaBatchService(
    private val repo: MediaBatchRepo,
    private val query: MediaBatchQuery,
    private val manager: MediaBatchManager,
    private val mapper: ObjectMapper,
) {
    fun create(team: UUID, batch: MediaBatch.Submission<ObjectNode>) = manager.create(team, batch)
    fun list(team: UUID, limit: Int, after: UUID?) = query.list(team, limit, after)
    fun batch(team: UUID, batch: UUID) = query.batch(team, batch)
    fun item(team: UUID, batch: UUID, item: UUID) = query.item(team, batch, item)

    fun claim(leaseMs: Long): MediaBatch.Work<ObjectNode>? {
        if (leaseMs !in 1..3_600_000) badInput("Invalid media batch execution deadline")
        return repo.claim(leaseMs) { row, _ -> work(row) }
    }

    private fun work(row: ResultSet) = MediaBatch.Work(row.getObject(1, UUID::class.java), row.getObject(2, UUID::class.java),
        row.getObject(3, UUID::class.java), row.getObject(4, UUID::class.java), row.getTimestamp(5).toInstant(),
        row.getString(6), row.getString(7), row.getString(8), mapper.readValue(row.getString(9), ObjectNode::class.java))

    fun dispatchSync(item: UUID, attempt: UUID, input: WalletReservation.Request) = manager.dispatchSync(item, attempt, input)
    fun defer(item: UUID, attempt: UUID) = repo.defer(item, attempt)
    fun recoverSyncReceipt(request: UUID) = manager.recoverSyncReceipt(request)
    fun finish(item: UUID, done: MediaBatch.Completion<ObjectNode>) = manager.finish(item, done)
}
