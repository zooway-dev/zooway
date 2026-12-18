package org.zooway.protocol.api

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.ChatAttemptExecutor
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

@RestController
@RequestMapping("/internal", consumes = [MediaType.APPLICATION_JSON_VALUE])
internal class InternalLLMController(private val attempts: ChatAttemptExecutor) {
    @PostMapping("/chat/completions")
    fun createChatCompletion(exchange: ServerWebExchange, @RequestBody body: Mono<ObjectNode>): Mono<Void> =
        attempts.execute(ChatApi.CHAT_COMPLETIONS, exchange, body)

    @PostMapping("/responses")
    fun createResponse(exchange: ServerWebExchange, @RequestBody body: Mono<ObjectNode>): Mono<Void> =
        attempts.execute(ChatApi.RESPONSES, exchange, body)

    @PostMapping("/messages")
    fun createMessage(exchange: ServerWebExchange, @RequestBody body: Mono<ObjectNode>): Mono<Void> =
        attempts.execute(ChatApi.MESSAGES, exchange, body)

    @PostMapping("/gemini")
    fun gemini(exchange: ServerWebExchange, @RequestBody body: Mono<ObjectNode>): Mono<Void> =
        attempts.execute(ChatApi.GEMINI, exchange, body)

    @PostMapping("/systemone")
    fun evaluate(exchange: ServerWebExchange, @RequestBody body: Mono<ObjectNode>): Mono<Void> =
        attempts.execute(ChatApi.SYSTEM_ONE, exchange, body)
}
