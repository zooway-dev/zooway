package org.zooway.protocol.realtime

import org.zooway.common.billing.BillingMode
import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.observability.reporting.BillingStream
import org.zooway.protocol.catalog.UpstreamEndpoint
import java.net.URI
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.socket.WebSocketMessage
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper

/** A shared adapter builds one independent event processor for each accepted session. */
internal interface RealtimeSessionAdapter {
    val api: String
    val defaultVadSilenceMs: Int
    fun supportsPrepaid(endpoint: UpstreamEndpoint): Boolean
    fun headers(endpoint: UpstreamEndpoint): HttpHeaders
    fun uri(endpoint: UpstreamEndpoint): URI
    fun events(mapper: ObjectMapper, call: RealtimeCall, endpoint: UpstreamEndpoint, captureErrors: Boolean,
               accounting: BillingMode, stream: BillingStream?): RealtimeEvents
}

internal interface RealtimeEvents {
    fun fromClient(frame: WebSocketMessage): String?
    fun fromVendor(frame: WebSocketMessage): String?
    fun localVendorFrame(frame: WebSocketMessage, textMessage: (String) -> WebSocketMessage): Mono<WebSocketMessage>
    fun invalidFrame(frame: WebSocketMessage, client: Boolean)
    fun fundedRound(id: String, round: Int)
    fun end(reason: String)
}
