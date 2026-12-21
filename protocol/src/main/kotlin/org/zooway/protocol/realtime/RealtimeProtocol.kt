package org.zooway.protocol.realtime

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.delegation.RealtimeDelegation
import org.zooway.common.delegation.RealtimeWebSocket
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.protocol.billing.ProtocolFundsControl
import org.zooway.protocol.catalog.NativeEndpointLookup
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper

@Component
class RealtimeProtocol internal constructor(
    private val endpoints: NativeEndpointLookup, private val mapper: ObjectMapper, private val shutdown: InFlightCalls,
    private val pools: HttpClientPools, private val funds: ProtocolFundsControl,
    private val reporting: org.zooway.common.config.LogReportingSettings,
    adapters: List<RealtimeSessionAdapter>,
    private val slot: org.zooway.common.slots.SlotAdmission? = null,
) : RealtimeDelegation {
    private val adapter = requireNotNull(adapters.singleOrNull { it.api == REALTIME_API }) {
        "Expected one Realtime session adapter for $REALTIME_API"
    }

    override fun execute(exchange: ServerWebExchange, endpointId: String, call: RealtimeCall): Mono<Void> = Mono.deferContextual { context ->
        val endpoint = endpoints.native(endpointId, REALTIME_API)
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Realtime endpoint unavailable")
        if (call.limits != null && !adapter.supportsPrepaid(endpoint))
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Realtime authorization does not cover this provider model")
        val headers = adapter.headers(endpoint)
        val uri = adapter.uri(endpoint)
        val client = endpoint.proxy.configure(pools.provider)
        val accounting = context.getOrEmpty<BillingMode>(BillingMode::class.java).orElse(BillingMode.current)
        val mq = BillingMqNode.active
        if (mq != null && accounting == BillingMode.FULL) mq.requireReady()
        val fundingId = call.limits?.let { call.funding(endpointId, Instant.now()) }
        val stream = if (mq == null && accounting == BillingMode.FULL) BillingShards.reserveStream() else null
        val events = adapter.events(mapper, call, endpoint, reporting.captureMode == "errors-only", accounting, stream)
        val deadline = minOf(call.deadlineMs, System.currentTimeMillis() + 300_000)
        val guard = slot?.let { RealtimeWebSocket.frameGuard(it::ready) }
        val funding = call.limits?.let {
            FundedRealtime(mapper, checkNotNull(fundingId), funds, events, it, adapter.defaultVadSilenceMs)
        }
        val open = RealtimeWebSocket.open(exchange, uri, headers, client, deadline,
            frames = { caller, peer, invalid ->
                val localVendor = stream?.let {
                    val text = caller::textMessage
                    return@let { frame: WebSocketMessage -> events.localVendorFrame(frame, text) }
                }
                if (funding != null) fundedFrames(caller, peer, events, funding, invalid, guard, localVendor)
                else Mono.whenDelayError(RealtimeWebSocket.pipe(caller,peer,if (guard == null) events::fromClient else { frame -> guard(); events.fromClient(frame) },invalid),
                    if (localVendor == null) RealtimeWebSocket.pipe(peer, caller, events::fromVendor, invalid)
                    else localVendorPipe(peer, caller, invalid, localVendor))
            }, onInvalid = { events.end("invalid_event") })
        shutdown.track(incomingRequest = true, onFinish = {
            val reason = when {
                shutdown.forcing -> "shutdown"
                RealtimeWebSocket.deadlineReached(exchange, deadline) -> "deadline"
                else -> "disconnected"
            }
            events.end(reason)
        }) { it.interruptible(open) }
    }
}
