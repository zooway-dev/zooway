package org.zooway.control.storage

import org.zooway.control.http.ControlProblem
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
internal class RepackManager(private val jobs: RepackRepo, private val tx: TransactionTemplate) {
    fun acknowledgeStopped(id: UUID, confirmed: Boolean): Map<String,Any> {
        if (!confirmed) throw ControlProblem(HttpStatus.BAD_REQUEST,"STORAGE_CONFIRMATION_REQUIRED","confirm","请先确认原执行节点的 pg_repack 进程已退出")
        return tx.execute {
            if (!jobs.tryLockRunner()) storageConflict("REPACK_BUSY","执行节点仍持有重排名额")
            if (jobs.runnerConnected(id)) storageConflict("REPACK_BUSY","数据库仍有 pg_repack 连接，请先核对执行节点")
            if (jobs.failInterrupted(id) != 1) storageConflict("REPACK_NOT_INTERRUPTED","只有已中断的任务可以确认停止")
            jobs.job(id)
        }
    }
}
