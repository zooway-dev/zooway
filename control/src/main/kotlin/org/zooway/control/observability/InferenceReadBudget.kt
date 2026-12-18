package org.zooway.control.observability

import java.time.Duration
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal interface InferenceLocalRead {
    fun <T : Any> committedRead(read: () -> T): T
}

/** Servlet diagnostics share one wall-clock budget across JDBC pages and blocking ES calls on the same thread. */
internal object InferenceReadBudget {
    private data class Scope(val until: Long, val queries: InferenceLocalRead)
    private val active = ThreadLocal<Scope>()
    fun <T : Any> local(read: () -> T): T = active.get()?.queries?.committedRead(read) ?: read()

    fun remaining(max: Duration): Duration {
        val deadline = active.get()?.until ?: return max
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) throw unavailable()
        return minOf(max, Duration.ofNanos(nanos))
    }

    fun <T> list(queries: InferenceLocalRead, work: () -> T): T {
        val previous = active.get()
        val budget = Duration.ofSeconds(5)
        active.set(previous ?: Scope(System.nanoTime() + budget.toNanos(),queries))
        return try { work().also { remaining(budget) } }
        finally { if (previous == null) active.remove() else active.set(previous) }
    }
}

internal fun unavailable(cause: Throwable? = null) =
    ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Observability store unavailable", cause)
