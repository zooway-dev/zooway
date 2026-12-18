package org.zooway.control.directory.sync

import org.zooway.common.id.UuidV7
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.audit.currentAuditSourceIp
import org.zooway.control.directory.DirectoryConfirmation
import org.zooway.control.directory.DirectoryRunKey
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.store.DirectoryRunRepo
import org.zooway.control.http.controlRequestId
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

@Service
@Transactional
internal class DirectoryHistoryManager(private val runs: DirectoryRunRepo, private val audit: OperatorAuditRepo) {
    fun begin(source: DirectorySource, mode: String, operation: String): DirectoryRunKey {
        val id = UuidV7.create()
        val request = (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request
        val attempt = request?.getAttribute(AuditAttempt::class.java.name) as? AuditAttempt
            ?: audit.directoryAttempt(source.id,id,request?.controlRequestId() ?: id.toString(),
                request?.method ?: "SYNC",currentAuditSourceIp())
        return runs.create(source,id,mode,operation,attempt)
    }

    fun finish(key: DirectoryRunKey, status: String, code: Int, stats: Map<String,Any?> = emptyMap(),
               digest: String = "", details: Map<String,Any?> = emptyMap(), reason: String = "") {
        if (runs.finish(key,status,stats,digest,details,reason)) audit.directoryResult(key.audit,key.id,status,code,stats)
    }

    fun confirm(source: DirectorySource, approval: DirectoryConfirmation, digest: String, successor: UUID) =
        runs.confirm(source,approval,digest,successor)

    fun interrupt(source: String) {
        val old = runs.interrupted(source) ?: return
        finish(old,"failed",409,reason="Lease expired or source configuration changed.")
    }
}
