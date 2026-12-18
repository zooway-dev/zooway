package org.zooway.gateway.access

import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.media.MediaApi
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/** Only an operator diagnostic can override routing. Portal requests are ordinary model calls. */
internal open class ModelDispatch(val identity: ModelKeyIdentity, val path: String, val deadline: Long)

internal val diagnosticMediaApis = MediaApi.entries.map { it.id }.toSet()

internal class DiagnosticDispatch(identity: ModelKeyIdentity, path: String, val call: DiagnosticCall,
                                  val parentRequestId: String, deadline: Long) : ModelDispatch(identity, path, deadline) {
    // Set by the child request after the single-use ticket is consumed. Its response can time out.
    @Volatile var childRequestId: String? = null

    fun mediaPublication(view: AccessSnapshot): AccessSnapshot {
        val published = view.publicationEndpoints()[call.publicModel]?.get(call.protocol).orEmpty()
        if (call.endpointId !in published) throw ResponseStatusException(HttpStatus.FORBIDDEN, "Diagnostic endpoint not published")
        val endpoint = mapOf(call.publicModel to mapOf(call.protocol to setOf(call.endpointId)))
        return AccessSnapshot(view.keys(), view.teamModels(), endpoint, view.customerConcurrencyLimits(), view.businessPools(),
            view.poolPreferences(), view.modelApiProbeKey(), view.additionalKeyHeaders())
    }

    companion object {
        val attribute: String = DiagnosticDispatch::class.java.name
    }
}

@Component
internal class ModelTickets {
    private val pending = ConcurrentHashMap<String, ModelDispatch>()
    private val random = SecureRandom()

    fun <T : Any> withTicket(dispatch: ModelDispatch, send: (String) -> Mono<T>): Mono<T> =
        Mono.using({ "lgd_" + HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes)) }, { ticket ->
            pending[ticket] = dispatch
            send(ticket)
        }, { pending.remove(it) })

    fun consume(exchange: ServerWebExchange): ModelDispatch? {
        val request = exchange.request
        val header = request.headers[HttpHeaders.AUTHORIZATION]?.singleOrNull() ?: return null
        if (!header.startsWith("Bearer lgd_")) return null
        if (request.remoteAddress?.address?.isLoopbackAddress != true || request.method != HttpMethod.POST)
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val dispatch = pending.remove(header.removePrefix("Bearer ")) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        if (request.uri.rawPath != dispatch.path || System.currentTimeMillis() >= dispatch.deadline)
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        if (dispatch is DiagnosticDispatch) {
            dispatch.childRequestId = request.headers.getFirst("X-Request-Id")
            exchange.attributes[DiagnosticDispatch.attribute] = dispatch
        }
        return dispatch
    }
}
