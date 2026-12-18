package org.zooway.control.observability.nodes

import org.zooway.common.observability.RuntimeNodeSample
import org.zooway.control.http.badInput
import java.time.Instant
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

@Service
internal class RuntimeNodesService(private val manager: NodeSampleManager, private val mapper: ObjectMapper) {
    private val retention = NODE_SAMPLE_RETENTION

    fun storeBatch(samples: List<RuntimeNodeSample?>, now: Instant = Instant.now()) {
        if (samples.size !in 1..RuntimeNodeSample.MAX_BATCH_SIZE) badInput("Expected 1–16 node samples")
        val rows = samples.mapNotNull { input ->
            val sample = input ?: badInput("Missing node sample")
            prepare(sample, now)
        }
        if (rows.isNotEmpty()) manager.store(rows)
    }

    private fun prepare(sample: RuntimeNodeSample, now: Instant): PreparedNodeSample? {
        val at = sample.sampledAt() ?: badInput("Missing sample time")
        val modules = sample.modules().orEmpty()
        val main = modules.firstOrNull() ?: badInput("Missing node modules")
        if (modules.distinct() != modules || modules.any { it !in setOf("control","gateway","protocol") } ||
            modules.size > 1 && main != "gateway") badInput("Invalid node modules")
        if (at.isBefore(now.minus(retention))) return null
        if (at.isAfter(now.plusSeconds(45))) badInput("Node sample time is in the future")
        val data = sample.data() ?: badInput("Missing sample")
        if (sample.bootId() == null || ((data["instance"] as? String)?.length ?: 0) !in 1..256 ||
            data["hostMetrics"] !is Map<*,*> || data["jvm"] !is Map<*,*>) badInput("Invalid node sample")
        val interval = (data["reportIntervalMs"] ?: 15_000L).toString().toLongOrNull()
        if (interval == null || interval !in 1..retention.toMillis()) badInput("Invalid node reporting interval")
        val onlineUntil = at.plusMillis(maxOf(45_000L, interval + interval / 2))
        val fields = data.toMutableMap()
        (data["netty"] as? Map<*,*>)?.let { fields["netty"] = it - "routingTtft" }
        val json = mapper.writeValueAsString(fields + mapOf("modules" to modules, "onlineUntil" to onlineUntil.toString()))
        if (json.toByteArray(Charsets.UTF_8).size > RuntimeNodeSample.MAX_SAMPLE_BYTES) badInput("Node sample exceeds 128 KiB")
        return PreparedNodeSample(sample, main, at, json)
    }
}
