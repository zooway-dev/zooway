package org.zooway.control.routing.pools

import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
internal class BusinessPoolManager(
    private val pools: BusinessPoolRepo,
    private val audit: OperatorAuditRepo,
) {
    @Transactional
    fun save(id: UUID, pool: BusinessPoolConfig, validate: () -> Unit) {
        validate()
        val saved = pools.save(id, pool)
        if (saved == 0) badInput("Dynamic pools support at most 512 endpoints")
        audit.auditChange("business_pool.updated", "business_pool", id, team = pool.teamId,
            summary = mapOf("endpointCount" to pool.endpoints.size))
    }

    @Transactional
    fun publishedOrder(id: UUID) {
        if (pools.resetRouting(id) == 0) missing()
        audit.auditChange("business_pool.routing_reset", "business_pool", id)
    }

    @Transactional
    fun remove(id: UUID) {
        if (pools.remove(id) == 0) missing()
        audit.auditChange("business_pool.removed", "business_pool", id)
    }
}
