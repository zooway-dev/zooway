package org.zooway.gateway.access

import org.zooway.common.access.AccessSnapshot.Client
import org.zooway.gateway.api.paths.ChatEndpoints
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class ModelKeyCredentialTest {
    private val credential = ModelKeyCredential(listOf("Tenant-Key"))
    private val key = "sk-client-" + "B".repeat(43)
    private val other = "sk-" + "A".repeat(43)
    private val current = client()

    private fun client(expiry: Instant? = null) = Client(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        false, false, 1L, "", expiry, emptySet(), null, false)

    private fun headers(secret: String) = HttpHeaders().also { it.setBearerAuth(secret) }

    private fun reject(headers: HttpHeaders, keys: Map<String, Client>) {
        val error = assertThrows(ResponseStatusException::class.java) { credential.resolve(headers, keys) }
        assertEquals(HttpStatus.UNAUTHORIZED, error.statusCode)
    }

    @Test fun `validate the optional tag from the end even if the secret starts or ends with hyphens`() {
        val random = "-_9" + "B".repeat(39) + "-"
        for (tag in listOf("", "x-", "userapi-dev-", "01--23-", "z".repeat(16) + "-")) {
            val key = "sk-$tag$random"
            val keys = mapOf(credentialHash(key) to current)
            assertSame(current, credential.resolve(headers(key), keys))
            assertSame(current, credential.resolve(HttpHeaders().also { it.add("x-api-key", key) }, keys))
        }
    }

    @Test fun `reject malformed tag or suffix and keep both web audiences out of model routes`() {
        val random = "a".repeat(43)
        val invalid = listOf("", "sk", "sk-", "lgs_$random", "lgo_$random", "bad_$random", "sk--$random",
            "sk-a$random", "sk--a-$random", "sk-a--$random", "sk-A-$random", "sk-a_b-$random", "sk-主-$random",
            "sk-" + "x".repeat(17) + "-$random", "sk-" + random.drop(1), "sk-" + random.drop(1) + "/",
            "sk-abc-" + random.dropLast(1) + "=", "sk-" + random.dropLast(1) + " ")
        for (bad in invalid) {
            val keys = mapOf(credentialHash(bad) to current)
            reject(headers(bad), keys)
            reject(HttpHeaders().also { it.add("Tenant-Key", bad) }, keys)
        }
        reject(HttpHeaders(), emptyMap())
        reject(HttpHeaders().also { it.add("Authorization", "Basic $key") }, mapOf(credentialHash(key) to current))
        reject(HttpHeaders().also { it.add("Unknown", key) }, mapOf(credentialHash(key) to current))
    }

    @Test fun `only distinct well formed candidates reach the snapshot and all credential headers are removed`() {
        val stored = mapOf(credentialHash(key) to current)
        val lookups = mutableListOf<String>()
        val keys = object : Map<String, Client> by stored {
            override fun get(key: String): Client? {
                lookups.add(key)
                return stored[key]
            }
        }
        val input = headers(key).also {
            it.add("Authorization", "Basic external")
            it.add("authorization", "Bearer external.jwt.value")
            it.add("authorization", "bearer $key")
            it.add("X-Api-Key", key)
            it.add("x-api-key", key)
            it.add("api-key", "sk-invalid")
            it.add("x-goog-api-key", "$other, $key")
            it.add("Tenant-Key", other)
            it.add("apikey", "placeholder")
            it.set("Accept", "text/event-stream")
        }
        assertSame(current, credential.resolve(input, keys))
        assertEquals(listOf(credentialHash(key), credentialHash(other)).sorted(), lookups.sorted())
        credential.strip(input)
        assertEquals(setOf("Accept"), input.headerNames())
    }

    @Test fun `a missing or expired second key is ignored while two current keys are ambiguous`() {
        val currentOnly = mapOf(credentialHash(key) to current)
        val both = currentOnly + (credentialHash(other) to client(Instant.MAX))
        val expired = currentOnly + (credentialHash(other) to client(Instant.EPOCH))
        for (name in listOf("x-api-key", "x-goog-api-key", "apikey", "api-key", "Tenant-Key")) {
            val input = headers(other).also { it.add(name, key) }
            assertSame(current, credential.resolve(input, currentOnly))
            assertSame(current, credential.resolve(input, expired))
            reject(input, both)
            reject(headers(key).also { it.add(name, other) }, both)
            reject(HttpHeaders().also {
                it.add(name, key)
                it.add(name, other)
            }, both)
            reject(HttpHeaders().also { it.add(name, "$other, $key") }, both)
        }
        reject(headers(other), expired)
        reject(headers(other), currentOnly)
        reject(headers(key).also { it.add("Authorization", "Bearer $other") }, both)
        reject(headers("$key, Bearer $other"), both)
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
