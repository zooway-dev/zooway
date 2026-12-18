package org.zooway.control.billing.realtime

import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.RealtimeFunding
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

@Component
internal class RealtimeRateClient(private val json: ObjectMapper, env: Environment) {
    private val timeout=Duration.ofSeconds(2)
    private val http=HttpClient.newBuilder().connectTimeout(timeout).build()
    private val token=env.getRequiredProperty("control.accounts.service-token")

    fun call(s: RealtimeFunding, first: Int, last: Int, boot: UUID, target: String): RealtimeFunding {
        val turn = CustomerRates.Turn(boot, s.requestId(), s.attemptId(), first, last)
        val request=HttpRequest.newBuilder(URI.create(target+CustomerRates.PRIVATE_TOKEN_PATH)).timeout(timeout)
            .header("Content-Type","application/json").header("Authorization",turn.authorization(token))
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(turn))).build()
        // The acknowledgement is in the headers. Close an unexpected response body without draining it on a Control worker.
        val response=try { http.send(request,HttpResponse.BodyHandlers.ofInputStream()).also { it.body().close() } }
            catch (interrupted: InterruptedException) { Thread.currentThread().interrupt(); realtimeRateUnavailable() }
            catch (failed: java.io.IOException) { realtimeRateUnavailable() }
        if(response.statusCode()==429) throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Customer token limit reached")
        val receipt = response.headers().firstValue(CustomerRates.TURN_RECEIPT).orElse(null)
        if(response.statusCode()!=204 || !CustomerRates.proofMatches(turn.receipt(token), receipt)) realtimeRateUnavailable()
        return s.withRateBoot(boot)
    }
}

internal fun realtimeRateUnavailable(): Nothing =
    throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Originating Gateway is unavailable for Realtime token authorization")
