package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.RuntimeCatalog
import tools.jackson.databind.node.ObjectNode

/** These are the concrete compatibility operations reported by the channel health check. */
internal fun RuntimeCatalog.Compat.applyRewrites(body: ObjectNode) {
    for (rule in rewriteRules().orEmpty()) when (rule) {
        "max_completion_tokens -> max_tokens" -> body.remove("max_completion_tokens")?.let { limit ->
            val existing = body.get("max_tokens")
            if (existing == null || !existing.isIntegralNumber || limit.isIntegralNumber && limit.bigIntegerValue() < existing.bigIntegerValue()) {
                body.set("max_tokens", limit)
            }
        }
        "role: developer -> system" -> for (message in body.path("messages")) {
            if (message is ObjectNode && message.path("role").asString() == "developer") message.put("role", "system")
        }
        "response_format" -> {
            val format = body.get("response_format") as? ObjectNode ?: continue
            if (format.path("type").asString() != "json_schema") continue
            val schema = format.path("json_schema").get("schema") as? ObjectNode ?: continue
            format.remove("json_schema")
            format.put("type", "json_object")
            val instruction = body.objectNode().put("role", "system").put("content", "Return JSON matching this schema: $schema")
            body.withArray("messages").insert(0, instruction)
        }
    }
}
