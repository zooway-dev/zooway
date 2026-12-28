package org.zooway.common.catalog.rewrite

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RewriteRules
import tools.jackson.databind.node.ObjectNode

/** A cap can only reduce an existing grant. A provider-specific reasoning alias takes precedence
 * over the configured spelling if an earlier adapter has already selected it. */
internal class BodyLimit(private val api: ChatApi, private val path: String, rule: RewriteRules.Body) {
    private val tokens: Long

    init {
        val valid = when (api) {
            ChatApi.CHAT_COMPLETIONS -> path == "max_tokens" || path == "max_completion_tokens"
            ChatApi.RESPONSES, ChatApi.MESSAGES -> path == api.topLevelOutputLimit
            ChatApi.GEMINI -> path == "generationConfig.maxOutputTokens"
            ChatApi.SYSTEM_ONE -> false
        }
        require(valid) { "Unexpected output limit field" }
        val value = rule.value()
        require(rule.template() == null && rule.generator() == null && value != null && value.isIntegralNumber &&
            value.canConvertToLong() && value.longValue() > 0) { "Output limit requires a positive integer" }
        tokens = value.longValue()
    }

    fun apply(body: ObjectNode, modelLimit: Long?) {
        val limit = if (modelLimit != null && modelLimit > 0) minOf(tokens, modelLimit) else tokens
        when (api) {
            ChatApi.GEMINI -> {
                require(!body.has("generation_config") && !body.path("generationConfig").has("max_output_tokens")) {
                    "Use native Gemini limit fields"
                }
                val config = body.get("generationConfig") ?: body.putObject("generationConfig")
                require(config is ObjectNode) { "Invalid generationConfig" }
                config.put("maxOutputTokens", config.tighten("maxOutputTokens", limit))
            }
            ChatApi.CHAT_COMPLETIONS -> {
                val alternate = if (path == "max_tokens") "max_completion_tokens" else "max_tokens"
                val field = if (body.hasNonNull(path) || !body.hasNonNull(alternate)) path else alternate
                val cap = body.tighten(path, body.tighten(alternate, limit))
                body.remove(if (field == path) alternate else path)
                body.put(field, cap)
            }
            else -> body.put(path, body.tighten(path, limit))
        }
    }

    private fun ObjectNode.tighten(field: String, ceiling: Long): Long {
        val current = get(field)?.takeUnless { it.isNull } ?: return ceiling
        // A zero-token Messages call is valid for a non-prepaid client. Never promote it to a generation.
        val minimum = if (api == ChatApi.MESSAGES) 0L else 1L
        require(current.isIntegralNumber && current.canConvertToLong() && current.longValue() >= minimum) {
            "Invalid existing output limit"
        }
        return minOf(ceiling, current.longValue())
    }

    companion object {
        // Even the nested Gemini field, punctuation and a 19-digit Long fit this wire budget.
        const val MAX_BYTES = 64
    }
}
