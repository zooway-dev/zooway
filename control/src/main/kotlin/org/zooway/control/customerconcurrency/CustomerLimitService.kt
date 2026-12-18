package org.zooway.control.customerconcurrency

import org.zooway.control.customerconcurrency.store.CustomerLimitRepo
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class CustomerLimitService(private val limits: CustomerLimitRepo, private val manager: CustomerLimitManager) {
    fun list() = limits.list()

    fun save(ruleId: UUID, config: CustomerConcurrencyLimitConfig) = manager.save(ruleId, config)

    fun remove(ruleId: UUID) {
        if (limits.remove(ruleId) == 0) missing()
    }
}
