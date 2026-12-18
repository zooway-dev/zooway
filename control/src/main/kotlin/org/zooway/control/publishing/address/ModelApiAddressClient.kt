package org.zooway.control.publishing.address

import org.zooway.common.access.ModelApiProbe
import jakarta.annotation.PreDestroy
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component

internal data class ModelApiAddressCheck(val ok: Boolean, val code: String, val checkedUrl: URI, val httpStatus: Int?)

@Component
internal class ModelApiAddressClient {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build()

    fun check(target: URI, challenge: String, confirms: (String, String?) -> Boolean): ModelApiAddressCheck {
        val request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(4))
            .method("HEAD", HttpRequest.BodyPublishers.noBody()).header(ModelApiProbe.CHALLENGE, challenge).build()
        return try {
            val response = http.send(request, HttpResponse.BodyHandlers.discarding())
            val status = response.statusCode()
            val receipt = response.headers().allValues(ModelApiProbe.RECEIPT).singleOrNull()
            val code = when {
                status != HttpStatus.UNAUTHORIZED.value() -> "UNEXPECTED_STATUS"
                confirms(challenge, receipt) -> "VERIFIED"
                else -> "GATEWAY_NOT_VERIFIED"
            }
            ModelApiAddressCheck(code == "VERIFIED", code, target, status)
        } catch (_: HttpTimeoutException) {
            ModelApiAddressCheck(false, "TIMEOUT", target, null)
        } catch (_: IOException) {
            ModelApiAddressCheck(false, "UNREACHABLE", target, null)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ModelApiAddressCheck(false, "INTERRUPTED", target, null)
        }
    }

    @PreDestroy
    fun close() = http.close()
}
