package org.zooway.gateway.diagnostics

import org.zooway.common.media.MediaApi
import org.zooway.common.tasks.BatchResource
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal fun readMediaProbe(response: ClientResponse, api: MediaApi, plan: ObjectNode): Mono<ObjectNode> {
    plan.put("requestId", response.headers().asHttpHeaders().getFirst("X-Request-Id"))
        .put("httpStatus", response.statusCode().value())
    return response.bodyToMono(ObjectNode::class.java).map { body -> mediaResult(plan, api, body) }
        .switchIfEmpty(Mono.fromSupplier { unknownMediaResult(plan) })
}

internal fun unknownMediaResult(plan: ObjectNode) =
    plan.verdict("unknown", "结果待确认。请先核对原请求和任务记录，避免重复计费。")

private fun ObjectNode.verdict(state: String, message: String): ObjectNode {
    put("state", state).put("detail", message)
    putArray("cases").addObject().put("field", "base_liveness").put("status", state).put("detail", message)
    return this
}

internal fun mediaResult(plan: ObjectNode, api: MediaApi, body: JsonNode): ObjectNode {
    val status = plan.path("httpStatus").asInt()
    if (status !in 200..299) {
        if (status == 408 || status == 409 || status >= 500) return unknownMediaResult(plan)
        return plan.verdict("fail", mediaError(status, body))
    }
    if (api.async) {
        val task = if (api == MediaApi.ARK_VIDEO) body.path("id") else body.at("/output/task_id")
        val id = task.asString("")
        val prefix = BatchResource.prefix("media")
        if (!id.startsWith(prefix) || id.length != prefix.length + 64 || !id.drop(prefix.length).all { it in "0123456789abcdef" })
            return unknownMediaResult(plan)
        return plan.put("taskId", id).verdict("processing", "已受理，正在按原任务 ID 回查。")
    }
    val images = when (api) {
        MediaApi.OPENAI_IMAGE, MediaApi.ARK_IMAGE -> body.path("data")
        else -> body.at("/output/choices/0/message/content")
    }
    val received = images.any { part ->
        listOf("url", "image", "b64_json").any { part.path(it).asString("").isNotBlank() }
    } || body.at("/output/results").any { it.path("url").asString("").isNotBlank() }
    return if (received) plan.verdict("pass", "已收到图片。") else unknownMediaResult(plan)
}

// Classify only. The provider's raw message may contain an endpoint, credentials or a signed media URL.
private fun mediaError(status: Int, body: JsonNode): String {
    val nested = body.path("error")
    val hint = listOf(body, nested, body.path("output")).joinToString(" ") {
        it.path("code").asString("").take(128) + " " + it.path("message").asString("").take(512)
    }.lowercase()
    return when {
        "notactivated" in hint || "notopen" in hint || "not activated" in hint || "开通" in hint ||
            "region" in hint && ("support" in hint || "available" in hint) -> "地域未开通或服务未启用，请核对供应商地域与账号。"
        "modelnot" in hint || "invalidmodel" in hint || "model_not" in hint || "model not" in hint || status == 404 ->
            "型号不可用，请核对上游型号与接入点的发布状态。"
        status == 401 || status == 403 -> "鉴权或授权失败，请核对诊断团队权限、上游凭据和地域授权。"
        status == 402 -> "诊断团队余额或预算不足。"
        status == 429 -> "请求受限，请核对上游限流与团队并发额度。"
        status == 400 || status == 422 -> "参数不支持，请核对型号、媒体规格和预付限制。"
        else -> "检测失败，请凭请求 ID 查看日志。"
    }
}
