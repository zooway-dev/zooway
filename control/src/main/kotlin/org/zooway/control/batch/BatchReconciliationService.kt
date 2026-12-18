package org.zooway.control.batch

import org.zooway.control.http.missing
import org.springframework.stereotype.Service

@Service
internal class BatchReconciliationService(private val repo: BatchMeterRepo, private val query: BatchTaskQuery) {
    fun lookup(id: String): Map<String, Any?> = query.reconciliation(id) ?: missing()

    fun recheck(id: String) {
        if (repo.requestRecheck(id) == 0) lookup(id)
    }
}
