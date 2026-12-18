package org.zooway.control.observability.external

import java.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

// Both cleanup paths hold the same transaction-scoped PG lock while checking and removing the ES
// write block. A busy scheduled sweep yields immediately. Interactive callers report the conflict.
@Service
internal class ElasticCleanupManager(private val tx: TransactionTemplate, private val locks: ElasticCleanupRepo) {
    fun <T : Any> tryCleanup(clean: (Instant) -> T): T? = tx.execute {
        // Pin the retention day before the lock round trip, even if it crosses local midnight.
        val started = Instant.now()
        if (locks.tryLock()) clean(started) else null
    }
}
