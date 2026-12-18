package org.zooway.protocol.provider.ark

import org.zooway.protocol.llm.validation.RequestFormat
import org.zooway.protocol.llm.validation.RequestFormatProvider
import org.zooway.protocol.llm.validation.independentMedia
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode

@Component
internal class ArkPrepaidPolicy : RequestFormatProvider {
    override val formats = listOf(RequestFormat("ark-public-inputs", ::arkPublicInputs))
}

private fun arkPublicInputs(request: JsonNode): Boolean {
    // An Ark API key can access the whole workspace. Only inline function definitions can be supplied by tenants.
    if (request.hasNonNull("model_fallback") || request.hasNonNull("context_id") || request.hasNonNull("mcp_servers")) return false
    if (request.path("tools").any { tool ->
            val type = tool.get("type")
            type != null && type.asString("") !in setOf("function", "custom")
        }) return false
    return independentMedia(request, inlineOnly = false, state = request.get("state"))
}
