package org.zooway.common.metrics

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/** Without a finance receipt, publish the most recent 16 TTFTs per channel on the existing JVM sampler. */
object LiveRoutingSamples {
    private class Ring {
        val next = AtomicInteger()
        val recent = AtomicReferenceArray<LongArray?>(16)
    }
    private val channels = ConcurrentHashMap<Pair<String,String>,Ring>()
    // Only the JVM sampler drains. Continue its pass next tick so a hot channel cannot starve later ones.
    private var nextChannels: Iterator<Map.Entry<Pair<String,String>,Ring>> = emptyList<Map.Entry<Pair<String,String>,Ring>>().iterator()

    fun observe(endpoint: String, api: String, latency: Long) {
        val now = Instant.now()
        val ring = channels.computeIfAbsent(endpoint to api) { Ring() }
        ring.recent.set(ring.next.getAndIncrement() and 15, longArrayOf(now.epochSecond*1_000_000+now.nano/1000,latency))
    }

    internal fun drain(): List<Map<String,Any>> {
        val result = mutableListOf<Map<String,Any>>()
        if (!nextChannels.hasNext()) nextChannels = channels.entries.iterator()
        while (result.size < 48 && nextChannels.hasNext()) {
            val (key,ring) = nextChannels.next()
            val values = (0 until 16).mapNotNull { ring.recent.getAndSet(it,null) }
            if (values.isEmpty()) channels.remove(key,ring)
            else result += mapOf("endpoint" to key.first,"api" to key.second,"values" to values)
        }
        return result
    }
}
