package org.zooway.gateway.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.media.MediaApi
import org.zooway.common.tasks.BatchResource
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal fun readMediaProbe(response: ClientResponse, api: MediaApi, plan: ObjectNode, language: UiLanguage): Mono<ObjectNode> {
    plan.put("requestId", response.headers().asHttpHeaders().getFirst("X-Request-Id"))
        .put("httpStatus", response.statusCode().value())
    return response.bodyToMono(ObjectNode::class.java).map { body -> mediaResult(plan, api, body, language) }
        .switchIfEmpty(Mono.fromSupplier { unknownMediaResult(plan, language) })
}

internal fun unknownMediaResult(plan: ObjectNode, language: UiLanguage = UiLanguage.ZH_CN) =
    plan.verdict("unknown", language.text("probe.unknown"))

private fun ObjectNode.verdict(state: String, message: String): ObjectNode {
    put("state", state).put("detail", message)
    putArray("cases").addObject().put("field", "base_liveness").put("status", state).put("detail", message)
    return this
}

internal fun mediaResult(plan: ObjectNode, api: MediaApi, body: JsonNode, language: UiLanguage = UiLanguage.ZH_CN): ObjectNode {
    val status = plan.path("httpStatus").asInt()
    if (status !in 200..299) {
        if (status == 408 || status == 409 || status >= 500) return unknownMediaResult(plan, language)
        return plan.verdict("fail", mediaError(status, body, language))
    }
    if (api.async) {
        val task = if (api == MediaApi.ARK_VIDEO) body.path("id") else body.at("/output/task_id")
        val id = task.asString("")
        val prefix = BatchResource.prefix("media")
        if (!id.startsWith(prefix) || id.length != prefix.length + 64 || !id.drop(prefix.length).all { it in "0123456789abcdef" })
            return unknownMediaResult(plan, language)
        return plan.put("taskId", id).verdict("processing", language.text("probe.processing"))
    }
    val images = when (api) {
        MediaApi.OPENAI_IMAGE, MediaApi.ARK_IMAGE -> body.path("data")
        else -> body.at("/output/choices/0/message/content")
    }
    val received = images.any { part ->
        listOf("url", "image", "b64_json").any { part.path(it).asString("").isNotBlank() }
    } || body.at("/output/results").any { it.path("url").asString("").isNotBlank() }
    return if (received) plan.verdict("pass", language.text("probe.image")) else unknownMediaResult(plan, language)
}

// Classify only. The provider's raw message may contain an endpoint, credentials or a signed media URL.
private fun mediaError(status: Int, body: JsonNode, language: UiLanguage): String {
    val nested = body.path("error")
    val hint = listOf(body, nested, body.path("output")).joinToString(" ") {
        it.path("code").asString("").take(128) + " " + it.path("message").asString("").take(512)
    }.lowercase()
    return when {
        "notactivated" in hint || "notopen" in hint || "not activated" in hint || "开通" in hint ||
            "region" in hint && ("support" in hint || "available" in hint) -> language.text("probe.region")
        "modelnot" in hint || "invalidmodel" in hint || "model_not" in hint || "model not" in hint || status == 404 ->
            language.text("probe.unavailable")
        status == 401 || status == 403 -> language.text("probe.auth")
        status == 402 -> language.text("probe.balance")
        status == 429 -> language.text("probe.rate")
        status == 400 || status == 422 -> language.text("probe.parameters")
        else -> language.text("probe.failed")
    }
}
