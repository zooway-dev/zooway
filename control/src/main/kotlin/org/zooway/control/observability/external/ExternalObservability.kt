package org.zooway.control.observability.external

import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.openElasticLogs
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper

@Component
internal class ExternalObservability(env: Environment, mapper: ObjectMapper, history: InferenceRetention) {
    final val elastic: ElasticLogs?
    final val archive: ElasticLogs?
    final val prometheus: PrometheusTrafficMetricsQuery?
    val pull = env.getProperty("control.observability.collection", "push") == "pull"

    init {
        val mode = env.getProperty("control.observability.mode", "control")
        require(mode in setOf("control", "elk", "elk-prometheus")) { "Expected control, elk or elk-prometheus for control.observability.mode" }
        require(env.getProperty("control.observability.collection", "push") in setOf("push", "pull")) {
            "ZOOWAY_LOG_REPORT_MODE must be push or pull"
        }
        archive = if (mode == "control" && env.getProperty("control.elasticsearch.url").isNullOrBlank()) null else {
            openElasticLogs(env, mapper, history)
        }
        elastic = archive.takeIf { mode != "control" }
        prometheus = if (mode == "elk-prometheus") PrometheusTrafficMetricsQuery(env, mapper) else null
    }
}
