package org.zooway.protocol.diagnostics

import org.zooway.common.catalog.ChatApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

internal class ModelTrialTest {
    private val mapper = JsonMapper.shared()

    @Test fun returnsVisibleTextOnlyAcrossNativeProtocols() {
        assertEquals("Hello", trialReply(mapper, ChatApi.CHAT_COMPLETIONS,
            """{"choices":[{"message":{"reasoning_content":"hidden","content":"Hello"}}]}"""))
        assertEquals("Hello", trialReply(mapper, ChatApi.RESPONSES,
            """{"output":[{"type":"reasoning","text":"hidden"},{"type":"message","content":[{"type":"output_text","text":"Hello"}]}]}"""))
        assertEquals("Hello", trialReply(mapper, ChatApi.MESSAGES,
            """{"content":[{"type":"thinking","text":"hidden"},{"type":"text","text":"Hello"}]}"""))
        assertEquals("Hello", trialReply(mapper, ChatApi.GEMINI,
            """{"candidates":[{"content":{"parts":[{"thought":true,"text":"hidden"},{"text":"Hello"}]}}]}"""))
    }

    @Test fun errorsEmptyOutputAndToolOnlyRepliesCannotCountAsSuccess() {
        val replies = listOf("", "not json", "{}", """{"choices":[{"message":{"content":null,"tool_calls":[{}]}}]}""",
            """{"error":{"message":"private"},"choices":[{"message":{"content":"ignored"}}]}""")
        for (reply in replies) assertEquals("", trialReply(mapper, ChatApi.CHAT_COMPLETIONS, reply))
        assertEquals("", trialReply(mapper, ChatApi.GEMINI,
            """{"candidates":[{"content":{"parts":[{"thought":true,"text":"hidden"}]}}]}"""))
    }
}
