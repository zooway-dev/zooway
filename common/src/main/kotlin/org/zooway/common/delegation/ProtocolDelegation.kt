package org.zooway.common.delegation

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.media.AcceptedMediaTask
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.observability.AttemptRef
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.TaskSubmission
import java.time.Instant
import java.util.UUID
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpMethod
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

interface ChatDelegation {
    fun acceptGatewayRequest(response: ServerHttpResponse, source: Mono<Void>): Mono<Void>
    fun execute(api: ChatApi, exchange: ServerWebExchange): Mono<Void>
}

interface BatchDelegation {
    fun <T : Any> exchange(endpointId: String, method: HttpMethod, path: String, publicModel: String, deadlineMs: Long,
                           body: Flux<DataBuffer>, filename: String?, consume: (ClientResponse) -> Mono<T>): Mono<T>
}

interface MediaDelegation {
    fun lookup(task: TaskSubmission, deadline: Long, admitted: Boolean = false): Mono<AcceptedMediaTask>
    fun exchange(endpointId: String, api: MediaApi, model: String, owner: String, deadline: Long,
                 payload: ObjectNode?, task: String?, gatewayStartedAt: Instant? = null, submission: MediaSubmission? = null,
                 delete: Boolean = false, asyncOption: String? = null, onCreateTrace: ((ProviderTaskTrace) -> Mono<Void>)? = null,
                 prepaidLimits: MediaPrepaidLimits? = null): Mono<MediaReply>
}

interface RealtimeDelegation {
    fun execute(exchange: ServerWebExchange, endpointId: String, call: RealtimeCall): Mono<Void>
}

interface InferenceDelegation {
    fun execute(id: String, api: InferenceApi, model: String, team: UUID, accepted: Instant, deadline: Long,
                payload: ObjectNode, grant: MediaPrepaidLimits?, admitted: Boolean = false): Mono<HttpReply>
}

interface DiagnosticDelegation {
    fun prepare(call: DiagnosticCall, language: UiLanguage = UiLanguage.ZH_CN): ObjectNode
    fun execute(call: DiagnosticCall, attempt: AttemptRef, deadline: Long, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode>
}

interface ProbeDelegation {
    /** Fixed factory providers only. No caller-supplied credential reference or upstream request. */
    fun presetCredentials(): ObjectNode
    /** Deployment-defined aliases only. No credentials, token exchange or cloud lookup. */
    fun azureIdentities(host: String): ObjectNode
    /** Catch up this instance's catalog without issuing a provider request. */
    fun syncForTrial(revision: Long): Mono<Void>
    fun plan(target: ProbeTarget, language: UiLanguage = UiLanguage.ZH_CN): ObjectNode
    fun discover(target: ProviderDiscoveryTarget, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode>
}
