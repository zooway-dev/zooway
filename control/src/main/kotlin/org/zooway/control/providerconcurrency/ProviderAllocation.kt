package org.zooway.control.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency.Lease
import org.zooway.common.concurrency.ProviderConcurrency.Share

internal const val PROVIDER_GRANT_TTL_MS = 305_000L

internal data class Resource(val key: String, val total: Int, val basePercent: Int, val grantPercent: Int, val round: Long,
                            val members: List<String>, val baseBudget: Int, val mobileBudget: Int, val taskDemandRound: Long,
                            val drainingBase: Int, val baseDrainUntil: Long, val revision: Long) {
    private val positions = members.withIndex().associate { it.value to it.index }

    fun base(pod: String): Int {
        val position = positions[pod] ?: return 0
        val size = members.size
        // Rotate the rounding remainder across Pods when the base budget is smaller than the membership.
        val rank = Math.floorMod(position - (round % size).toInt(), size)
        return baseBudget / size + if (rank < baseBudget % size) 1 else 0
    }
}

internal fun share(resource: Resource, pod: String, held: List<Lease>, now: Long): Share {
    val baseUntil = (resource.round + 2) * 60_000
    val base = if (now < baseUntil) resource.base(pod) else 0
    return Share(base, (base.toLong() + held.sumOf { it.remaining().toLong() }).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        held, baseUntil, resource.revision)
}
