package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
internal class RepackManager(private val jobs: RepackRepo, private val tx: TransactionTemplate) {
    fun acknowledgeStopped(id: UUID, confirmed: Boolean): Map<String,Any> {
        if (!confirmed) throw ControlProblem(HttpStatus.BAD_REQUEST,"STORAGE_CONFIRMATION_REQUIRED","confirm",uiText("repack.confirm"))
        return tx.execute {
            if (!jobs.tryLockRunner()) storageConflict("REPACK_BUSY",uiText("repack.held"))
            if (jobs.runnerConnected(id)) storageConflict("REPACK_BUSY",uiText("repack.connected"))
            if (jobs.failInterrupted(id) != 1) storageConflict("REPACK_NOT_INTERRUPTED",uiText("repack.interruptedOnly"))
            jobs.job(id)
        }
    }
}
