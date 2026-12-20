package org.zooway.control.catalog.runtime

import org.zooway.common.i18n.uiText
import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.publication.ConversionSupport
import org.zooway.control.catalog.publication.ProtocolSupport
import org.springframework.jdbc.core.JdbcTemplate

/** Describe only routes the current publication can actually select. Endpoint and provider identities stay private. */
internal fun JdbcTemplate.protocolSupport(publicModels: Array<String>): Map<String, List<ProtocolSupport>> {
    val routes = query("""SELECT DISTINCT a.public_model, s.api, e.protocol_conversions::jsonb ->> s.api AS target
        FROM $AVAILABLE_ENDPOINTS a JOIN catalog_endpoint e ON e.id=a.endpoint_id
        CROSS JOIN LATERAL unnest(a.protocols) s(api)
        WHERE a.public_model=ANY(?::text[]) ORDER BY a.public_model,s.api,target""", { row, _ ->
        Triple(row.getString(1), row.getString(2), row.getString(3))
    }, publicModels)
    return routes.groupBy { it.first }.mapValues { (_, model) ->
        model.groupBy { it.second }.map { (api, entries) ->
            val converted = entries.mapNotNull { it.third }.map { target -> ConversionSupport(target, limitations(api, target)) }
            val mode = when {
                converted.isEmpty() -> "native"
                entries.any { it.third == null } -> "mixed"
                else -> "converted"
            }
            ProtocolSupport(api, mode, converted)
        }
    }
}

private fun limitations(source: String, target: String): List<String> = buildList {
    add(uiText("support.general"))
    add(uiText("support.stream"))
    if (source == "openai-chat" || source == "openai-responses")
        add(uiText("support.instructions"))
    when (source) {
        "anthropic-messages" -> add(uiText("support.messages"))
        "openai-chat" -> add(uiText("support.chat"))
        "openai-responses" -> add(uiText("support.responses"))
        "google-gemini" -> add(uiText("support.gemini"))
    }
    if (target == "anthropic-messages") add(uiText("support.toMessages"))
    if (target == "google-gemini") add(uiText("support.toGemini"))
    if (target == BEDROCK_CONVERSE) add(uiText("support.toBedrock"))
}
