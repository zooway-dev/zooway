package org.zooway.protocol.realtime

import org.zooway.common.delegation.RealtimeFrameError
import java.util.concurrent.TimeoutException
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.socket.CloseStatus
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.reactive.socket.WebSocketSession
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

private data class Frame(val client: Boolean, val text: String)

internal fun localVendorPipe(source: WebSocketSession, target: WebSocketSession, invalid: Sinks.One<CloseStatus>,
                             prepare: (WebSocketMessage) -> Mono<WebSocketMessage>): Mono<Void> {
    val frames = source.receive().concatMap({ frame ->
        try { prepare(frame) } catch (fault: RealtimeFrameError) {
            invalid.tryEmitValue(fault.closeStatus)
            Mono.empty()
        }
    }, 0).doOnDiscard(WebSocketMessage::class.java, WebSocketMessage::release)
    return target.send(frames)
}

internal fun fundedFrames(client: WebSocketSession, peer: WebSocketSession, events: RealtimeEvents,
                         funding: FundedRealtime, invalid: Sinks.One<CloseStatus>, guard: (() -> Unit)? = null,
                         localVendor: ((WebSocketMessage) -> Mono<WebSocketMessage>)? = null): Mono<Void> {
    fun frames(source: WebSocketSession, fromClient: Boolean) = source.receive().handle<Frame> { message,sink ->
        if (message.type==WebSocketMessage.Type.TEXT) sink.next(Frame(fromClient,message.payloadAsText))
        else {
            events.invalidFrame(message, fromClient)
            invalid.tryEmitValue(CloseStatus.NOT_ACCEPTABLE)
        }
    }
    return Flux.merge(1,frames(client,true),frames(peer,false)).concatMap({ frame ->
        val target = if (frame.client) peer else client
        fun edit(): String {
            val copy=target.textMessage(frame.text)
            return try { (if (frame.client) events.fromClient(copy) else events.fromVendor(copy)) ?: frame.text }
            finally { copy.release() }
        }
        Mono.defer {
            if (frame.client) guard?.invoke()
            val outgoing = if (frame.client) edit() else null
            funding.inspect(frame.text,frame.client)
                .onErrorMap(TimeoutException::class.java) { RealtimeFrameError(CloseStatus.SERVER_ERROR.withReason("Realtime funding timed out")) }
                .then(Mono.defer {
                    if (frame.client) guard?.invoke()
                    if (frame.client || localVendor == null) target.send(Mono.just(target.textMessage(outgoing ?: edit())))
                    else {
                        val copy = target.textMessage(frame.text)
                        val prepared = try { localVendor(copy) } finally { copy.release() }
                        target.send(prepared.doOnDiscard(WebSocketMessage::class.java, WebSocketMessage::release))
                    }
                })
        }.onErrorResume { error ->
            // Cancelling either inbound before writing the policy close would turn a 1008 into a TCP hangup.
            val status = when (error) {
                is RealtimeFrameError -> error.closeStatus
                is WebClientResponseException -> when (error.statusCode.value()) {
                    402 -> CloseStatus.POLICY_VIOLATION.withReason("Insufficient spending authority")
                    429 -> CloseStatus.POLICY_VIOLATION.withReason("Key token limit reached")
                    else -> CloseStatus.SERVER_ERROR.withReason("Realtime funding unavailable")
                }
                else -> CloseStatus.SERVER_ERROR.withReason("Realtime relay interrupted")
            }
            invalid.tryEmitValue(status)
            Mono.never<Void>()
        }
    },1).then()
}
