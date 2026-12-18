package org.zooway.protocol.llm.usage

import tools.jackson.databind.node.ObjectNode

internal fun reconcileOpenAiUsage(
    usage: ObjectNode?, inputName: String, outputName: String, dialect: NativeUsage = NativeUsage.Standard, cacheTtl: String? = null,
): ObjectNode = with(TokenReconciliation(usage)) {
    val input = counter(inputName)
    val output = counter(outputName)
    val total = counter("total_tokens")
    val group = "${inputName}_details"
    val details = details(group)
    val nestedHit = counter("$group.cached_tokens", details?.get("cached_tokens"))
    val flatHit = if (inputName == "prompt_tokens") counter("cached_tokens") else null
    val hit = if (flatHit != null && nestedHit != null && flatHit != nestedHit) {
        issues.add("cached_tokens disagrees with $group.cached_tokens")
        null
    } else nestedHit ?: flatHit
    val writes = dialect.cacheWrites(this, group, details)
    val write = writes.total
    val reasoning = detail("${outputName}_details", "reasoning_tokens")

    val cacheFloor = knownTokenSum(hit, write)
    if (cacheFloor > MAX_TOKEN_COUNT) {
        issues.add("cache reads and writes overflow the signed 64-bit input total")
    } else if (input != null && cacheFloor > input.toBigInteger()) {
        issues.add("cache reads and writes exceed $inputName")
    }
    if (output != null && reasoning != null && reasoning > output) {
        issues.add("reasoning_tokens exceeds $outputName")
    }

    val inputFloor = maxOf((input ?: 0L).toBigInteger(), cacheFloor)
    val outputFloor = maxOf(output ?: 0L, reasoning ?: 0L).toBigInteger()
    val totalFloor = inputFloor + outputFloor
    if (totalFloor > MAX_TOKEN_COUNT) {
        issues.add("input and output counts overflow the signed 64-bit total")
    } else if (total != null && (totalFloor > total.toBigInteger() ||
            (input != null && output != null && totalFloor != total.toBigInteger()))) {
        issues.add("input and output counts cannot reconcile with total_tokens")
    }

    val miss = if (issues.isEmpty && input != null && hit != null) {
        derived.add("cacheMissTokens")
        input - hit
    } else null
    // Contradictory TTL counters also affect the reconciliation status.
    dialect.recordCacheTtl(this, cacheFields(write), writes, cacheTtl, messages = false)
    finish(input, hit, miss, output, total)
}
