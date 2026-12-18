package org.zooway.control.providerconcurrency

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.zooway.common.concurrency.ProviderConcurrency.*
import org.zooway.common.metrics.ControlPoolMetrics
import jakarta.annotation.PreDestroy
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Semaphore
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

@Component
internal class ProviderGrantManager(source: HikariDataSource) {
    private val permits = Semaphore(3)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = source.jdbcUrl
        username = source.username
        password = source.password
        dataSourceProperties = source.dataSourceProperties
        poolName = "control-provider-concurrency-grants"
        isRegisterMbeans = true
        maximumPoolSize = 3
        minimumIdle = 0
        connectionTimeout = 1000
        initializationFailTimeout = -1
    })
    private val limits = ProviderLimitRepo.forGrants(pool)
    private val tx = TransactionTemplate(JdbcTransactionManager(pool)).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    internal fun time() = limits.time()

    fun grant(body: Grant, id: UUID): Reply = transact { issueOrReplay(body, id) }

    private fun issueOrReplay(body: Grant, id: UUID): Reply {
        // Two Controls can observe the last slot. Only the holder may award it; contenders leave immediately.
        val resource = try {
            limits.lockGrant(body.providerConcurrencyKey())
        } catch (failure: DataAccessException) {
            if ((failure.mostSpecificCause as? SQLException)?.sqlState != "55P03") throw failure
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Provider concurrency pool busy", failure)
        }
        val now = time()
        val round = now / 60_000
        if (resource == null) return Reply("stale", round, limits.version(), null)
        val pod = body.podId()
        val prior = limits.prior(id)
        // A retry keeps its first round. Only an existing live receipt may authorize that request in a later round.
        val status = when {
            prior != null && (prior.key != resource.key || prior.pod != pod) -> throw ResponseStatusException(HttpStatus.CONFLICT, "Grant ID already used")
            prior != null && prior.expires > now && prior.remaining > 0 -> "granted"
            resource.round != round || body.round() != round -> "stale"
            prior != null -> if (prior.granted == 0) "exhausted" else "stale"
            !limits.podSeen(pod, round) -> "stale"
            else -> issue(resource, body, id, now)
        }
        val published = if (prior == null && status == "granted") resource.copy(revision = limits.advanceRevision(resource.key)) else resource
        return Reply(status, round, limits.version(), share(published, pod, limits.liveGrants(pod, now, resource.key)[resource.key].orEmpty(), now))
    }

    private fun issue(resource: Resource, body: Grant, id: UUID, now: Long): String {
        val retiring = if (now < resource.baseDrainUntil) resource.drainingBase else 0
        val shared = minOf(resource.mobileBudget.toLong(), resource.total.toLong() - resource.baseBudget) - retiring
        val available = limits.unallocated(resource.key, shared, now)
        // available is between zero and the Int-sized pool total; grantPercent is 1..100.
        val awarded = ((available * resource.grantPercent + 99) / 100).toInt()
        val inserted = limits.issue(id, resource, body.podId(), awarded, now)
        if (inserted == 0) throw ResponseStatusException(HttpStatus.CONFLICT, "Grant ID already used")
        return if (awarded > 0) "granted" else "exhausted"
    }

    fun <T : Any> transact(work: () -> T): T {
        // Servlet threads can race for the last of three dedicated connections. Reading Hikari's
        // idle count cannot reserve it. Reject the fourth caller immediately, and return the permit
        // only after this transaction has released its connection, including on rollback.
        if (!permits.tryAcquire()) {
            ControlPoolMetrics.grantBusy()
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Provider concurrency allocator busy")
        }
        try {
            return tx.execute { work() }
        } finally {
            permits.release()
        }
    }

    @PreDestroy fun close() = pool.close()
}
