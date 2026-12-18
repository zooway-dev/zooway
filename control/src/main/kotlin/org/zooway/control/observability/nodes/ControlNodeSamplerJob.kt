package org.zooway.control.observability.nodes

import org.zooway.common.config.NodeSettings
import org.zooway.common.metrics.NodeSampling
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.DependsOn
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

@Component
@DependsOn("partitionMaintenance")
@ConditionalOnProperty(name = ["control.embedded-in-gateway"], havingValue = "false", matchIfMissing = true)
internal class ControlNodeSamplerJob(
    private val nodes: RuntimeNodesService,
    private val node: NodeSettings,
    private val context: ApplicationContext,
) {
    private val loop = NodeSampling(node.instanceId, listOf("control"))

    @PostConstruct fun start() {
        loop.start(node.sampleInterval, node.reportBatchSize, { null }, { null }, node.metricsToken.isNotEmpty()) { nodes.storeBatch(it) }
    }

    @EventListener fun draining(event: ContextClosedEvent) {
        if (event.applicationContext === context) loop.beginDrain()
    }

    @PreDestroy fun stop() = loop.close()
}
