package org.zooway.common.delegation

import org.zooway.common.media.MediaPrepaidLimits
import tools.jackson.databind.JsonNode

// All four chat compatibility plans end with an image request at this output limit.
const val PROBE_OUTPUT_TOKENS = 64

data class ProbeTarget(val endpointId: String, val protocol: String, val mediaLimits: MediaPrepaidLimits? = null)

/** Both projections travel only between services. A preview never contains the diagnostic Key. */
data class ProbeLimits(val mediaLimits: MediaPrepaidLimits? = null, val blocked: String? = null)
data class ProbeEstimate(val protocol: String, val publicModel: String, val catalogRevision: Long = 0,
                         val spec: String = "", val calls: Int = 0, val region: String? = null,
                         val usage: JsonNode? = null, val blocked: String? = null)
