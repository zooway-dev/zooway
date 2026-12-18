package org.zooway.gateway.api

import org.zooway.gateway.api.paths.MediaEndpoints
import org.zooway.gateway.media.MediaGeneration
import org.zooway.gateway.media.MediaTasks
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class MediaController(private val generation: MediaGeneration, private val tasks: MediaTasks) {
    @PostMapping(MediaEndpoints.IMAGES, MediaEndpoints.IMAGES_V3, MediaEndpoints.MULTIMODAL,
        MediaEndpoints.IMAGE_TASK, MediaEndpoints.VIDEO_TASK, MediaEndpoints.VIDEO_TASKS)
    fun create(exchange: ServerWebExchange) =
        generation.create(MediaEndpoints.create.getValue(exchange.request.path.pathWithinApplication().value()), exchange)

    @GetMapping(MediaEndpoints.TASKS)
    fun listByCursor(exchange: ServerWebExchange) = tasks.listByCursor(exchange)

    @GetMapping(MediaEndpoints.VIDEO_TASKS)
    fun listByPage(exchange: ServerWebExchange) = tasks.listByPage(exchange)

    @GetMapping(MediaEndpoints.TASKS + "/{id}", MediaEndpoints.VIDEO_TASKS + "/{id}")
    fun get(@PathVariable id: String, exchange: ServerWebExchange) = tasks.get(id, exchange)

    @DeleteMapping(MediaEndpoints.VIDEO_TASKS + "/{id}")
    fun delete(@PathVariable id: String, exchange: ServerWebExchange) = tasks.delete(id, exchange)
}
