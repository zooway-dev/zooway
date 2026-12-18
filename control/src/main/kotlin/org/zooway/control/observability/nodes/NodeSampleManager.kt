package org.zooway.control.observability.nodes

import org.zooway.common.observability.RuntimeNodeSample
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class NodeSampleManager(private val repo: NodeSampleRepo, private val tx: TransactionTemplate) {
    fun store(rows: List<PreparedNodeSample>) {
        tx.executeWithoutResult {
            // Only the first accepted copy of each sample contributes to the routing statistics.
            repo.insert(rows).forEach { routingSamples(it) }
        }
    }

    private fun routingSamples(sample: RuntimeNodeSample) {
        val netty = sample.data()["netty"] as? Map<*,*> ?: return
        val channels = netty["routingTtft"] as? List<*> ?: return
        for (channel in channels.take(48).filterIsInstance<Map<*,*>>()) {
            val endpoint = channel["endpoint"] as? String ?: continue
            val api = channel["api"] as? String ?: continue
            if (endpoint.length !in 1..128 || api.length !in 1..128) continue
            val values = channel["values"] as? List<*> ?: continue
            for (pair in values.take(16).filterIsInstance<List<*>>()) {
                val micros = (pair.getOrNull(0) as? Number)?.toLong() ?: continue
                val ms = (pair.getOrNull(1) as? Number)?.toLong() ?: continue
                if (micros > 0 && ms in 0..305_000)
                    repo.recordRoutingOutput(endpoint, api, Instant.ofEpochSecond(micros / 1_000_000, (micros % 1_000_000) * 1000), ms)
            }
        }
    }
}
