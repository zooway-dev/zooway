package org.zooway.control.observability.nodes

import org.zooway.common.observability.RuntimeNodeSample
import java.time.Duration
import java.time.Instant

internal val NODE_SAMPLE_RETENTION: Duration = Duration.ofDays(3)

internal class PreparedNodeSample(
    val sample: RuntimeNodeSample,
    val module: String,
    val at: Instant,
    val json: String,
)
