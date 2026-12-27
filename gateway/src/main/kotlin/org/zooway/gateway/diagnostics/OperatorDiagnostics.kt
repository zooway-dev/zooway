package org.zooway.gateway.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.config.HttpClientPools
import org.zooway.common.access.AuditOrigin
import org.zooway.common.billing.BillingMode
import org.zooway.common.catalog.CatalogRefresh
import org.zooway.common.catalog.ChatApi
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.access.TrialAuthorization
import org.zooway.common.delegation.*
import org.zooway.common.media.MediaApi
import org.zooway.common.observability.AttemptRef
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.gateway.access.DiagnosticDispatch
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.access.ModelTickets
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.api.paths.MediaEndpoints
import org.zooway.gateway.control.ControlDestination
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.routing.ChannelAdmission
import org.zooway.gateway.routing.GatewayModels
import java.net.URI
import java.time.Duration
import java.util.concurrent.TimeoutException
import org.springframework.core.codec.DecodingException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.reactive.function.UnsupportedMediaTypeException
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

private val ServerWebExchange.uiLanguage: UiLanguage
    get() = UiLanguage.from(request.headers.getFirst(HttpHeaders.ACCEPT_LANGUAGE))

internal data class OperatorInvocation(val protocol: String = "openai-chat", val endpointId: String? = null, val publicModel: String? = null,
    val stream: Boolean = false, val applyCompatTransform: Boolean = true, val body: ObjectNode? = null,
    val prompt: String = "ping", val features: Set<String> = emptySet())
internal data class ProbeInput(val protocol: String = "openai-chat", val publicModel: String? = null,
                                val confirmation: ObjectNode? = null)

@Component
internal class OperatorDiagnostics(destination: ControlDestination, private val models: GatewayModels, private val catalogs: CatalogRefresh,
    private val channels: ChannelAdmission,
    private val transport: DiagnosticTransport, private val tickets: ModelTickets, private val access: ManagedAccess,
    pools: HttpClientPools, settings: ControlClientSettings, gateway: GatewaySettings) {
    private val metadataTimeout = gateway.diagnosticMetadataTimeout
    private val serviceToken = settings.catalogToken
    private val control = pools.controlClient().baseUrl(destination.uri.toString()).build()
    private val loopback = pools.internalClient().codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }.build()

    // An unapproved route can request validation, never a model ticket. The client must read
    // the approved endpoint again before the separate, rate-limited trial authorization.
    fun syncForTrial(exchange: ServerWebExchange, id: String, input: ObjectNode): Mono<Boolean> = Mono.deferContextual { context ->
        val ref = context.get<GatewayAttempts>(GatewayAttempts::class.java).current
        val language = exchange.uiLanguage
        val expected = trialRevision(input, language)
        authorization(exchange, "trial-sync", id, ref).bodyToMono(Long::class.javaObjectType).awaitControl()
            .flatMap { revision ->
                if (revision < expected) throw ResponseStatusException(HttpStatus.CONFLICT, language.text("trial.refresh"))
                transport.syncForTrial(revision, ref, language).thenReturn(true)
            }
    }

    fun trial(exchange: ServerWebExchange, id: String, input: ObjectNode): Mono<ObjectNode> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val language = exchange.uiLanguage
        val revision = trialRevision(input, language)
        val ref = attempts.current
        val deadline = attempts.startedAt.toEpochMilli() + 30_000
        metadata(exchange, "trial", id, ref, null, revision).bodyToMono(TrialAuthorization::class.java).awaitControl()
            .onErrorMap(ResponseStatusException::class.java) { error ->
                when (error.statusCode.value()) {
                    403, 404 -> ResponseStatusException(error.statusCode, language.text("trial.unavailable"))
                    429 -> ResponseStatusException(error.statusCode, language.text("trial.limit"))
                    else -> error
                }
            }
            .flatMap { grant ->
                val target = grant.target
                if (target.catalogRevision != revision || target.endpointId != id)
                    throw ResponseStatusException(HttpStatus.CONFLICT)
                val call = DiagnosticCall(id, target.protocol, target.publicModel, false, true,
                    prompt = language.text("trial.prompt"), maxOutputTokens = target.outputCap,
                    trial = TrialExecution(revision, target.providerId, BillingMode.current))
                awaitTrialReady(target, channels, language, catalogs::syncForTrial) { models.installedRevision }
                    .then(Mono.defer { transport.prepare(call, ref, deadline, language) })
                    .flatMap { body -> dispatch(exchange, grant.identity, call.copy(body = body), ref, deadline, grant) }
                    .map { trialResult(it, target, language) }
            }
            .timeout(remaining(deadline))
            .onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, language.text("trial.timeout")) }
            .onErrorMap({ it is ResponseStatusException && it.statusCode.value() == 409 }) {
                ResponseStatusException(HttpStatus.CONFLICT, language.text("trial.refresh"))
            }
    }

    fun invoke(exchange: ServerWebExchange, input: OperatorInvocation): Mono<ObjectNode> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val deadline = attempts.startedAt.toEpochMilli() + 300_000
        val target = input.endpointId ?: input.publicModel ?: input.body?.path("model")?.asString()
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, exchange.uiLanguage.text("probe.missingTarget"))
        authorize(exchange, "invoke", target, attempts.current).flatMap { actor ->
            val model = resolveModel(input.publicModel ?: input.body?.path("model")?.asString(), input.endpointId, input.protocol, exchange.uiLanguage)
            val call = DiagnosticCall(input.endpointId.orEmpty(), input.protocol, model, input.stream, input.applyCompatTransform,
                input.body, input.prompt, input.features)
            val prepared = input.body?.let { Mono.just(it) } ?: transport.prepare(call, attempts.current, deadline, exchange.uiLanguage)
            prepared.flatMap { body ->
                dispatch(exchange, actor, call.copy(body = body), attempts.current, deadline)
            }
        }.timeout(remaining(deadline))
    }

    fun presetCredentials(exchange: ServerWebExchange): Mono<ObjectNode> = Mono.deferContextual { context ->
        val ref = context.get<GatewayAttempts>(GatewayAttempts::class.java).current
        exchange.response.headers.cacheControl = "no-store"
        authorization(exchange, "preset-credentials", "providers", ref).toBodilessEntity().awaitControl()
            .flatMap { transport.presetCredentials(ref, exchange.uiLanguage) }
    }

    fun azureIdentities(exchange: ServerWebExchange, host: String): Mono<ObjectNode> = Mono.deferContextual { context ->
        val ref = context.get<GatewayAttempts>(GatewayAttempts::class.java).current
        exchange.response.headers.cacheControl = "no-store"
        authorization(exchange, "azure-identities", "providers", ref).toBodilessEntity().awaitControl()
            .flatMap { transport.azureIdentities(host, ref, exchange.uiLanguage) }
    }

    fun discover(exchange: ServerWebExchange, providerId: String, expectedRevision: Long?): Mono<ObjectNode> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val ref = attempts.current
        val deadline = System.currentTimeMillis() + 12_000
        authorization(exchange, "discover-models", providerId, ref)
            .bodyToMono(ProviderDiscoveryTarget::class.java).awaitControl()
            .flatMap { target ->
                // A first connection must contact the address the operator reviewed, even if another admin just edited it.
                if (target.providerId != providerId || expectedRevision != null && target.catalogRevision != expectedRevision)
                    throw ResponseStatusException(HttpStatus.CONFLICT, exchange.uiLanguage.text("trial.refresh"))
                transport.discover(target, ref, deadline, exchange.uiLanguage)
            }
    }

    fun probe(exchange: ServerWebExchange, id: String, input: ProbeInput): Mono<ObjectNode> = Mono.deferContextual { context ->
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val ref = attempts.current
        val deadline = attempts.startedAt.toEpochMilli() + 300_000
        val api = MediaApi.entries.firstOrNull { it.id == input.protocol }
        val names = models.byName.values.filter { id in it.candidates(input.protocol) }.map { it.name }.sorted()
        if (names.isEmpty()) throw ResponseStatusException(HttpStatus.NOT_FOUND, exchange.uiLanguage.text("probe.unpublished"))
        val model = input.publicModel ?: names.first()
        if (model !in names) throw ResponseStatusException(HttpStatus.BAD_REQUEST, exchange.uiLanguage.text("probe.reselect"))
        val limits = if (api == null) Mono.just(ProbeLimits()) else {
            metadata(exchange, "probe-limits", id, ref, ProbeEstimate(api.id, model))
                .bodyToMono(ProbeLimits::class.java).awaitControl()
        }
        limits.flatMap { bounds ->
            val target = ProbeTarget(id, input.protocol, bounds.mediaLimits)
            transport.plan(target, ref, deadline, exchange.uiLanguage).flatMap { plan ->
                val sample = plan.remove("estimate") as ObjectNode
                sample.put("publicModel", model).put("protocol", input.protocol)
                    .put("catalogRevision", plan.path("catalogRevision").longValue())
                bounds.blocked?.let { sample.put("blocked", it) }
                metadata(exchange, "probe-estimate", id, ref, sample).bodyToMono(ObjectNode::class.java).awaitControl()
                    .flatMap { quote -> confirmOrPreview(exchange, input, names, quote, plan, api, ref, deadline) }
            }
        }.timeout(remaining(deadline))
    }

    private fun confirmOrPreview(exchange: ServerWebExchange, input: ProbeInput, names: List<String>, quote: ObjectNode,
                                 plan: ObjectNode, api: MediaApi?, ref: AttemptRef, deadline: Long): Mono<ObjectNode> {
        if (input.confirmation == null) {
            val preview = JsonNodeFactory.instance.objectNode()
            val available = preview.putArray("publicModels")
            for (name in names) available.add(name)
            preview.set("estimate", quote)
            return Mono.just(preview)
        }
        // Recompute the full plan for the caller. Never take the body, price or endpoint from a confirmation.
        if (quote != input.confirmation || quote.hasNonNull("blocked"))
            throw ResponseStatusException(HttpStatus.CONFLICT, exchange.uiLanguage.text("probe.quote"))
        if (quote.path("insufficientFunds").asBoolean(false))
            throw ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, exchange.uiLanguage.text("probe.credits"))
        val id = plan.path("endpointId").asString()
        val model = quote.path("publicModel").asString()
        val run = if (api == null) chatProbe(exchange, id, model, input.protocol, plan, ref, deadline)
        else authorize(exchange, "probe", id, ref).flatMap { actor ->
            mediaProbe(exchange, actor, id, model, api, plan, ref, deadline)
        }
        return run.flatMap {
            plan.set("estimate", quote)
            control.put().uri("$DIAGNOSTIC_REPORT_PATH?endpointId={id}", id).headers { operatorHeaders(it, exchange, ref) }
                .bodyValue(plan).retrieve().onStatus({ it.isError }) { Mono.just(ResponseStatusException(it.statusCode())) }
                .toBodilessEntity().awaitControl().thenReturn(plan)
                .onErrorResume { Mono.just(plan.put("reportNotSaved", true)) }
        }
    }

    private fun chatProbe(exchange: ServerWebExchange, id: String, model: String, protocol: String, plan: ObjectNode,
                          ref: AttemptRef, deadline: Long): Mono<ObjectNode> {
        val fields = plan.path("cases").toList()
        val cases = plan.putArray("cases")
        return Flux.fromIterable(fields).concatMap { item ->
            val field = item.path("field").asString()
            val stream = item.path("stream").asBoolean(false)
            val call = DiagnosticCall(id, protocol, model, stream, false, item.get("body") as ObjectNode, probeField = field)
            // Re-read the named session before each separately metered model POST.
            authorize(exchange, "probe", id, ref).flatMap { actor -> dispatch(exchange, actor, call, ref, deadline) }
                .map { result ->
                    val verdict = result.path("verdict") as ObjectNode
                    verdict.put("requestId", result.path("requestId").asString())
                    verdict.set("usage", result.get("usage"))
                    cases.add(verdict)
                    verdict
                }
        }.takeUntil { it.path("httpStatus").asInt() in setOf(401, 402, 403, 429) }.then(Mono.fromCallable {
            plan.put("requestId", ref.requestId())
            for (key in listOf("httpStatus", "latencyMs", "providerRequestId")) plan.set(key, cases.first().get(key))
            plan
        })
    }

    private fun mediaProbe(exchange: ServerWebExchange, actor: ModelKeyIdentity, id: String, model: String,
                           api: MediaApi, plan: ObjectNode, ref: AttemptRef, deadline: Long): Mono<ObjectNode> {
        val body = (plan.remove("mediaBody") as ObjectNode).put("model", model)
        val path = MediaEndpoints.create.entries.single { it.value == api }.key
        val call = DiagnosticCall(id, api.id, model, false, false, body)
        val ticket = DiagnosticDispatch(actor, path, call, ref.requestId(), deadline)
        val start = System.nanoTime()
        // A failed access refresh precedes submission. Only a submitted probe can have an unknown result.
        return access.prepareDiagnostic(actor, model).then(Mono.defer {
            submit(exchange, ticket, body) { response -> readMediaProbe(response, api, plan, exchange.uiLanguage) }
                .timeout(remaining(deadline).minusMillis(1000).coerceAtLeast(Duration.ofMillis(1)))
                .onErrorResume { Mono.just(unknownMediaResult(plan, exchange.uiLanguage)) }
        }).doOnNext { result -> ticket.childRequestId?.let { result.put("requestId", it) } }
            .map { it.put("latencyMs", (System.nanoTime() - start) / 1_000_000).put("parentRequestId", ref.requestId()) }
    }

    private fun resolveModel(name: String?, endpoint: String?, api: String, language: UiLanguage): String {
        if (!name.isNullOrBlank()) return name
        val names = models.byName.values.filter { endpoint in it.candidates(api) }
        return when (names.size) {
            0 -> throw ResponseStatusException(HttpStatus.NOT_FOUND, language.text("probe.publish"))
            1 -> names.single().name
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.selectModel"))
        }
    }

    private fun authorize(exchange: ServerWebExchange, action: String, target: String, ref: AttemptRef): Mono<ModelKeyIdentity> =
        authorization(exchange, action, target, ref).bodyToMono(ModelKeyIdentity::class.java).awaitControl()

    private fun authorization(exchange: ServerWebExchange, action: String, target: String, ref: AttemptRef) =
        metadata(exchange, action, target, ref, null)

    private fun metadata(exchange: ServerWebExchange, action: String, target: String, ref: AttemptRef, body: Any?, revision: Long? = null)
            : org.springframework.web.reactive.function.client.WebClient.ResponseSpec {
        val query = if (revision == null) "" else "&expectedRevision=$revision"
        val request = control.post().uri("$DIAGNOSTIC_AUTHORIZATION_PATH?target={target}$query", action, target)
            .headers { operatorHeaders(it, exchange, ref) }
        return (if (body == null) request else request.bodyValue(body)).retrieve()
            .onStatus({ it.isError }) { Mono.just(ResponseStatusException(it.statusCode())) }
    }

    private fun <T : Any> Mono<T>.awaitControl(): Mono<T> = timeout(metadataTimeout)
        .onErrorMap({ it is TimeoutException || it is WebClientRequestException }) {
            GatewayAdmissionFailure.control("operator_diagnostics", "Control diagnostics unavailable", it)
        }

    private fun operatorHeaders(headers: HttpHeaders, exchange: ServerWebExchange, ref: AttemptRef) {
        val bearer = exchange.request.headers[HttpHeaders.AUTHORIZATION]?.singleOrNull() ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        headers.setBearerAuth(serviceToken)
        headers.set(HttpHeaders.ACCEPT_LANGUAGE, exchange.uiLanguage.tag)
        headers.set(DIAGNOSTIC_OPERATOR_HEADER, bearer)
        exchange.getAttribute<AuditOrigin>(AuditOrigin.HEADER)?.let { headers.set(AuditOrigin.HEADER, it.header) }
        headers.set("X-Request-Id", ref.requestId())
    }

    private fun dispatch(exchange: ServerWebExchange, actor: ModelKeyIdentity, call: DiagnosticCall, ref: AttemptRef, deadline: Long,
                         trial: TrialAuthorization? = null): Mono<ObjectNode> {
        val api = ChatApi.entries.firstOrNull { it.profile == call.protocol } ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val path = if (api == ChatApi.GEMINI) {
            ChatEndpoints.GEMINI_MODELS + UriUtils.encodePathSegment(call.publicModel, Charsets.UTF_8) +
                if (call.stream) ":streamGenerateContent" else ":generateContent"
        } else ChatEndpoints.post.entries.first { it.value == api }.key
        val body = requireNotNull(call.body).deepCopy()
        if (api != ChatApi.GEMINI) body.put("model", call.publicModel).put("stream", call.stream)
        val dispatch = DiagnosticDispatch(actor, path, call.copy(body = body), ref.requestId(), deadline, trial)
        return access.prepareDiagnostic(actor, call.publicModel.takeUnless { trial?.target?.published == false }).then(Mono.defer {
            submit(exchange, dispatch, body) { response ->
                val failure = dispatch.trialChannelFailure
                if (failure == null) readDiagnosticResult(response, exchange.uiLanguage)
                else {
                    val reason = if (failure == "channel_unavailable") exchange.uiLanguage.text("trial.cooling")
                        else exchange.uiLanguage.text("trial.sync")
                    Mono.error(ResponseStatusException(HttpStatus.PRECONDITION_FAILED, reason))
                }
            }
        }).timeout(remaining(deadline))
    }

    private fun submit(exchange: ServerWebExchange, dispatch: DiagnosticDispatch, body: ObjectNode,
                       read: (ClientResponse) -> Mono<ObjectNode>): Mono<ObjectNode> {
        val port = exchange.request.localAddress?.port ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)
        return tickets.withTicket(dispatch) { ticket ->
            loopback.post().uri(URI.create("http://127.0.0.1:$port${dispatch.path}")).headers {
                it.setBearerAuth(ticket)
                it.set(HttpHeaders.ACCEPT_LANGUAGE, exchange.uiLanguage.tag)
            }
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchangeToMono(read)
        }
    }

    private fun remaining(deadline: Long) = Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(1))
}

// Only synchronize the local snapshot. Never resubscribe to authorization, preparation or the model POST.
internal fun awaitTrialReady(target: TrialTarget, channels: ChannelAdmission, language: UiLanguage,
                             sync: (Long) -> Mono<Void>, installedRevision: () -> Long?): Mono<Void> =
    sync(target.catalogRevision)
        .onErrorMap { ResponseStatusException(HttpStatus.PRECONDITION_FAILED, language.text("trial.sync")) }
        .then(Mono.defer {
            if (installedRevision() != target.catalogRevision) Mono.error(ResponseStatusException(HttpStatus.CONFLICT))
            else channels.synchronizeTrialTarget(target.endpointId, target.channel).onErrorReturn(false)
        }).timeout(Duration.ofSeconds(5), Mono.just(false)).flatMap { ready ->
            when {
                !ready -> Mono.error(ResponseStatusException(HttpStatus.PRECONDITION_FAILED, language.text("trial.sync")))
                channels.cooling(target.endpointId) ->
                    Mono.error(ResponseStatusException(HttpStatus.PRECONDITION_FAILED, language.text("trial.cooling")))
                else -> Mono.empty()
            }
        }

internal fun trialRevision(input: ObjectNode, language: UiLanguage): Long {
    val field = input.path("expectedRevision")
    val value = if (field.isIntegralNumber || field.isString) field.asString("").toLongOrNull() else null
    if (input.size() != 1 || value == null || value < 0)
        throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("trial.invalid"))
    return value
}

// A successful HTTP status without visible model output is not a successful trial.
internal fun trialResult(result: ObjectNode, target: TrialTarget, language: UiLanguage): ObjectNode {
    val reply = result.path("reply").asString("").trim()
    if (!result.path("ok").asBoolean(false) || reply.isEmpty() ||
        result.path("endpointId").asString("") != target.endpointId || result.path("providerId").asString("") != target.providerId)
        throw ResponseStatusException(HttpStatus.BAD_GATEWAY, language.text("trial.noReply"))
    val cost = when (BillingMode.current) {
        BillingMode.FULL -> if (target.purchaseConfigured) "pending" else "missing_price"
        BillingMode.USAGE_ONLY -> "usage_only"
        BillingMode.OFF -> "off"
    }
    val response = JsonNodeFactory.instance.objectNode().put("ok", true).put("reply", reply)
        .put("requestId", result.path("requestId").asString("")).put("durationMs", result.path("durationMs").asLong(0))
        .put("costStatus", cost)
    val usage = result.path("usage")
    val input = usage.path("promptTokens").asLong(-1)
    val output = usage.path("completionTokens").asLong(-1)
    if (input >= 0 && output >= 0) response.putObject("usage").put("promptTokens", input).put("completionTokens", output)
    return response
}

internal fun readDiagnosticResult(response: ClientResponse, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode> {
    val status = response.statusCode().takeIf { it.isError } ?: HttpStatus.BAD_GATEWAY
    return response.bodyToMono(ObjectNode::class.java)
        .onErrorMap({ it is DecodingException || it is UnsupportedMediaTypeException }) { diagnosticAdmissionFailure(status, null, language) }
        .map { result -> if (result.has("httpStatus")) result else throw diagnosticAdmissionFailure(status, result, language) }
        .switchIfEmpty(Mono.error { diagnosticAdmissionFailure(status, null, language) })
}

// Only messages emitted by the local Gateway can select operator advice. Arbitrary provider text may contain credentials.
private val diagnosticAdmissionAdvice = mapOf(
    "Expected a JSON request body" to "probe.jsonBody",
    "Expected a JSON object" to "probe.jsonObject",
    "Expected a single JSON object" to "probe.single",
    "Invalid JSON request" to "probe.jsonFormat",
    "Expected a model string" to "probe.modelString",
    "Unknown model" to "probe.checkModel",
    "Model is unavailable on this API" to "probe.checkProtocol",
    "Model is unavailable to this team" to "probe.authorization",
    "No authorized endpoint supports the requested features" to "probe.features",
    "Insufficient available spending amount" to "probe.credits",
    "Customer token limit reached" to "probe.tokens",
)

private fun diagnosticAdmissionFailure(status: HttpStatusCode, body: ObjectNode?, language: UiLanguage): ResponseStatusException {
    val advice = listOfNotNull(body?.path("error")?.get("message"), body?.get("message")).firstNotNullOfOrNull {
        if (it.isString) diagnosticAdmissionAdvice[it.stringValue()] else null
    }
    val fallback = when (status.value()) {
        400, 422 -> "probe.admission"
        402 -> "probe.wallet"
        else -> null
    }
    return ResponseStatusException(status, (advice ?: fallback)?.let { language.text(it) })
}
