package org.zooway.protocol.provider.ark

import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.stereotype.Component
import tools.jackson.databind.node.ObjectNode

@Component
class ArkTokenUsage : ChatUsageFormat {
    override val id = "ark-system-one"
    override fun reconcile(usage: ObjectNode?) = with(TokenReconciliation(usage)) {
        val input = counter("input_tokens")
        val output = counter("output_tokens")
        if (output != null && output != 0L) issues.add("System One output_tokens must be zero")
        // Decision evaluation bills every input token at the model input rate. There is no cache tier.
        val zero = input?.let { 0L }
        if (input != null) listOf("cacheHitTokens", "cacheMissTokens", "cacheWriteTokens", "totalTokens").forEach(derived::add)
        finish(input, zero, input, output, input.takeIf { output == 0L }).put("cacheWriteTokens", zero)
    }
}
