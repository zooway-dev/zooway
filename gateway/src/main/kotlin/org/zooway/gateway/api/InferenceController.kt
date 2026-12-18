package org.zooway.gateway.api

import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.gateway.inference.InferenceGateway
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class InferenceController(private val inference: InferenceGateway) {
    @PostMapping("$MODEL_API_PREFIX/v1/embeddings", "$MODEL_API_PREFIX/v1/rerank",
        "$MODEL_API_PREFIX/v1/audio/speech", "$MODEL_API_PREFIX/v1/audio/transcriptions", "$MODEL_API_PREFIX/v1/audio/translations")
    fun execute(exchange: ServerWebExchange) = inference.execute(exchange)
}
