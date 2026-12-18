package org.zooway.gateway.access

import org.zooway.gateway.api.paths.ChatEndpoints
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class ModelKeyCredentialTest {
    private val credential = ModelKeyCredential(emptyList())

    private fun headers(secret: String) = HttpHeaders().also { it.setBearerAuth(secret) }

    @Test fun `validate the optional tag from the end even if the secret starts or ends with hyphens`() {
        val random = "-_9" + "B".repeat(39) + "-"
        for (tag in listOf("", "x-", "userapi-dev-", "01--23-", "z".repeat(16) + "-")) {
            val key = "sk-$tag$random"
            assertEquals(credentialHash(key), credential.digest(headers(key), false))
            assertEquals(credentialHash(key), credential.digest(HttpHeaders().also { it.add("x-api-key", key) }, false))
        }
    }

    @Test fun `reject malformed tag or suffix and keep both web audiences out of model routes`() {
        val random = "a".repeat(43)
        val invalid = listOf("", "sk", "sk-", "lgs_$random", "lgo_$random", "bad_$random", "sk--$random",
            "sk-a$random", "sk--a-$random", "sk-a--$random", "sk-A-$random", "sk-a_b-$random", "sk-主-$random",
            "sk-" + "x".repeat(17) + "-$random", "sk-" + random.drop(1), "sk-" + random.drop(1) + "/",
            "sk-abc-" + random.dropLast(1) + "=", "sk-" + random.dropLast(1) + " ")
        for (key in invalid) {
            val error = assertThrows(ResponseStatusException::class.java) { credential.digest(headers(key), false) }
            assertEquals(HttpStatus.UNAUTHORIZED, error.statusCode)
        }
        val multiple = headers("sk-$random").also { it.add("x-api-key", "sk-$random") }
        assertThrows(ResponseStatusException::class.java) { credential.digest(multiple, false) }
    }

    @Test fun `the loopback allow list contains only generation paths`() {
        val start = "/portal/v1/api/account/teams/team/playground/"
        for (path in listOf("v1/chat/completions", "v1/responses", "v1/messages",
            "v1beta/models/gemini:generateContent", "v1beta/models/gemini:streamGenerateContent")) {
            assertEquals("/gateway/$path", ChatEndpoints.playgroundPath(start + path))
        }
        for (path in listOf("v1/models", "v1/responses/id", "v1/files", "v1beta/models/model:countTokens",
            "v1/messages/../files", "v1/messages;extra", "v1beta/models/a/b:generateContent", "http://example.invalid/")) {
            assertNull(ChatEndpoints.playgroundPath(start + path))
        }
    }
}
