package org.zooway.protocol.diagnostics

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.media.MediaApiHandler
import org.zooway.protocol.media.MediaProbe
import org.zooway.protocol.media.validate
import java.time.Instant
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

// Match the actual destination even for catalog aliases. Never return a workspace or a custom host.
internal fun List<ProviderTransportFactory>.probeRegion(host: String?): String? =
    if (host == null) null else firstNotNullOfOrNull { it.probeRegion(host) }

/** No credentials, raw provider payloads or generated assets go into the estimate or the persisted report. */
internal fun mediaProbePlan(mapper: ObjectMapper, revision: Long, endpoint: UpstreamEndpoint, handler: MediaApiHandler,
                            limits: MediaPrepaidLimits?, transports: List<ProviderTransportFactory>): ObjectNode {
    val api = handler.api
    val plan = mapper.createObjectNode().put("catalogRevision", revision).put("endpointId", endpoint.id)
        .put("protocol", api.id).put("probedAt", Instant.now().toString()).put("media", true)
    val body = plan.putObject("mediaBody")
    val estimate = plan.putObject("estimate").put("calls", 1).put("region", transports.probeRegion(endpoint.baseUrl.host))
    val event = estimate.putObject("usage").put("event", "media_upstream_result")
        .put("api", api.id).put("usageFinal", true).put("providerModel", endpoint.model)
    val usage = event.putObject("usage")
    val spec = handler.probe(MediaProbe(endpoint.model, limits, body, estimate, usage)) ?: return plan.unsupported()
    estimate.put("spec", spec)
    try {
        handler.validate(body, endpoint.model)
        if (limits != null) handler.preparePrepaid(body, endpoint.model, limits)
    } catch (_: ResponseStatusException) {
        estimate.put("blocked", "最小测试规格与参数或预付限制冲突，请检查尺寸、分辨率、时长和数量。")
    }
    return plan
}

private fun ObjectNode.unsupported(): ObjectNode {
    val reason = "该型号需要参考素材或尚无已核实的最小规格，无法自动检测。"
    (get("estimate") as ObjectNode).put("calls", 0).put("spec", "无安全测试规格").put("blocked", reason)
    return this
}
