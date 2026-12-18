package org.zooway.control.observability.external.http

import org.zooway.control.observability.InferenceReadBudget
import org.zooway.control.observability.unavailable
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import org.springframework.core.env.Environment
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal class ObservationHttpClient(env: Environment, private val mapper: ObjectMapper, system: String, scheme: String) {
    private val base: String
    private val credential = authorization(env, system, scheme)
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build()

    init {
        val origin = runCatching { URI.create(env.getRequiredProperty("control.$system.url")) }.getOrNull()
        require(origin != null && origin.scheme in setOf("http", "https") && origin.host != null &&
            origin.userInfo == null && origin.query == null && origin.fragment == null) { "Configure a valid control.$system.url" }
        base = origin.toASCIIString().trimEnd('/')
    }

    fun json(method: String, path: String, value: Any? = null, allowMissing: Boolean = false): JsonNode =
        call(method, path, value?.let(mapper::writeValueAsBytes), allowMissing = allowMissing)

    fun call(method: String, path: String, bytes: ByteArray?, type: String = "application/json",
             allowMissing: Boolean = false, allowStaleVersion: Boolean = false): JsonNode {
        val request = HttpRequest.newBuilder(URI.create(base + path)).timeout(InferenceReadBudget.remaining(Duration.ofSeconds(4)))
            .header("Content-Type", type).method(method, bytes?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody())
        credential?.let { request.header("Authorization", it) }
        val result = try {
            client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
        } catch (e: IOException) {
            throw unavailable(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw unavailable(e)
        }
        val data = runCatching { mapper.readTree(result.body()) }.getOrNull()
        if (result.statusCode() !in 200..299) {
            if (allowMissing && result.statusCode() == 404) return mapper.missingNode()
            if (allowStaleVersion && result.statusCode() == 409 &&
                data?.path("error")?.path("type")?.asString() == "version_conflict_engine_exception") return data
            // Concurrent Control replicas may both create the same index on first use.
            if (method == "PUT" && result.statusCode() == 400 && data?.path("error")?.path("type")?.asString() == "resource_already_exists_exception") {
                return data
            }
            throw unavailable()
        }
        return data ?: throw unavailable()
    }
}

private fun authorization(env: Environment, system: String, scheme: String): String? {
    val token = env.getProperty("control.$system.token")?.takeIf(String::isNotBlank)
    if (system == "elasticsearch") {
        val user = env.getProperty("control.elasticsearch.username").orEmpty()
        val password = env.getProperty("control.elasticsearch.password").orEmpty()
        if (user.isNotEmpty() || password.isNotEmpty()) {
            require(user.isNotBlank() && ':' !in user && password.isNotEmpty() && token == null) {
                "Configure either an Elasticsearch API key or a complete HTTP Basic username and password."
            }
            return "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
        }
    }
    return token?.let { "$scheme $it" }
}
