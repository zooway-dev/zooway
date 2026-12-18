package org.zooway.common.config

import java.time.Duration
import org.springframework.beans.factory.annotation.Value

class NodeSettings(
    @param:Value("\${spring.application.name}") val serviceName: String,
    @param:Value("\${zooway.log-service:\${spring.application.name}}") val logService: String,
    @param:Value("\${ZOOWAY_INSTANCE_ID:}") val instanceId: String,
    @param:Value("\${gateway.protocol-mode:embedded}") val protocolMode: String,
    @param:Value("\${gateway.control-embedded-active:false}") val controlEmbedded: Boolean,
    @param:Value("\${ZOOWAY_METRICS_TOKEN:}") val metricsToken: String,
    @param:Value("\${ZOOWAY_NODE_SAMPLE_INTERVAL:15s}") val sampleInterval: Duration,
    @param:Value("\${ZOOWAY_NODE_REPORT_BATCH_SIZE:4}") val reportBatchSize: Int,
)
