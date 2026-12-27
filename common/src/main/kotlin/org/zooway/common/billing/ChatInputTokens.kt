package org.zooway.common.billing

/**
 * Gateway includes the largest applicable system prefix in the UTF-8 byte count.
 * Missing evidence means the provider can expand the input. The 128 tokens allow for
 * message formatting, not a guarantee of the final token count reported by the provider.
 */
fun estimateChatInputTokens(bodyBytes: Long?, contextWindow: Long): Long {
    val overhead = 128L
    if (bodyBytes == null || bodyBytes < 0 || bodyBytes >= contextWindow - overhead) return contextWindow
    return bodyBytes + overhead
}

/** One output grant must fit after the largest applicable system prefix on every mixed text candidate. */
fun mixedChatOutputLimit(bodyBytes: Long?, contextWindow: Long, maxOutputTokens: Long): Long =
    minOf(maxOutputTokens, contextWindow - estimateChatInputTokens(bodyBytes, contextWindow))
