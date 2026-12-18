package org.zooway.control.billing.lease

import org.zooway.common.billing.PrepaidLease
import org.zooway.control.billing.ledger.prepaidLeaseWeek
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import java.math.BigDecimal
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
internal class LeaseReturnService(private val manager: LeaseReturnManager) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun heartbeat(input: PrepaidLease.Heartbeat): PrepaidLease.HeartbeatReply {
        val holder = leaseHolder(input.gatewayInstance())
        val epoch = input.holderEpoch() ?: 0L
        val unusedById = mutableMapOf<UUID, BigDecimal>()
        for (entry in input.returns().orEmpty()) {
            val id = entry.leaseId() ?: badInput("Missing lease ID")
            val unused = entry.unused() ?: badInput("Missing final unused lease amount")
            if (unused.signum() < 0) badInput("Negative unused lease amount")
            val previous = unusedById.put(id, unused)
            if (previous != null && previous.compareTo(unused) != 0) conflict("Contradictory final unused lease amount")
        }
        // Commit healthy newer weeks first. A late return whose week is offline can retry after restore.
        val weeks = unusedById.keys.groupBy(::prepaidLeaseWeek).toSortedMap(reverseOrder())
        for ((week, ids) in weeks) manager.close(week, ids, holder, epoch, unusedById, input)
        return PrepaidLease.HeartbeatReply(manager.recalls(holder, epoch, input))
    }

    @Scheduled(fixedDelayString="\${control.prepaid.lease.reap-interval:5s}")
    fun expire() {
        val released = manager.expire()
        for (lease in released) log.warn("prepaid_lease_forced_release leaseId={} team={} holder={} amount={} currency={}",
            lease.id, lease.team, lease.holder, lease.remaining, lease.currency)
    }
}
