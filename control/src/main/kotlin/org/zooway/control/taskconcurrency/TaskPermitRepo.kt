package org.zooway.control.taskconcurrency

import org.zooway.control.customerconcurrency.store.releaseTaskLeases
import org.zooway.control.tasks.store.lockTaskPermitState
import org.zooway.control.tasks.store.releaseTaskPermits
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class TaskPermitRepo(private val db: JdbcTemplate) {
    fun lockTaskPermitState(requestId: UUID) = db.lockTaskPermitState(requestId)

    fun release(requestId: UUID, reason: String) = releaseTaskConcurrency(db, requestId, reason)
}

/** Called alongside a confirmed terminal transition. An archived task still owes its slot until this point. */
internal fun releaseTaskConcurrency(db: JdbcTemplate, requestId: UUID, reviewedReason: String? = null) =
    releaseTaskConcurrency(db,listOf(requestId),reviewedReason)

internal fun releaseTaskConcurrency(db: JdbcTemplate, requestIds: List<UUID>, reviewedReason: String?) {
    if (requestIds.isEmpty()) return
    val operations = db.releaseTaskPermits(requestIds, reviewedReason)
    if (operations.isEmpty()) return
    val released = db.releaseTaskLeases(operations)
    check(operations.all { it.first in released }) { "Missing customer concurrency leases for a task release" }
}
