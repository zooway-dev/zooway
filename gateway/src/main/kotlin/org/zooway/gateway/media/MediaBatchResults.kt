package org.zooway.gateway.media

import org.zooway.common.media.MediaBatch
import org.zooway.common.files.UploadWorkFiles
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.context.withAttempt
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.core.io.FileSystemResource
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.ObjectMapper

/** Acknowledged by Control's result transaction. Only the original result PUT is replayed after a restart. */
internal class MediaBatchResults(private val directory: Path, private val mapper: ObjectMapper,
                                private val http: WebClient, private val timeout: Duration) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun publish(request: UUID, done: MediaBatch.Completion<*>): Mono<Void> {
        val saved = Mono.fromCallable {
            Files.createDirectories(directory)
            val target = directory.resolve("$request.${done.attemptId()}.json")
            val staging = UploadWorkFiles.create("$request.", ".tmp", directory.resolve(".staging"))
            try {
                mapper.writeValue(staging.toFile(),done)
                FileChannel.open(staging,StandardOpenOption.WRITE).use { it.force(true) }
                Files.move(staging,target,StandardCopyOption.ATOMIC_MOVE)
            } finally { Files.deleteIfExists(staging) }
        }.subscribeOn(Schedulers.boundedElastic())
        return saved.onErrorResume { error ->
            log.error("Cannot persist media batch result requestId={} attemptId={}",request,done.attemptId(),error)
            http.put().uri("/internal/media-batches/items/{id}/result",request).bodyValue(done)
                .retrieve().toBodilessEntity().timeout(timeout).then(Mono.empty<Path>())
        }.flatMap(::deliver)
    }

    fun pending(): Mono<Void> = Mono.defer {
        if (!Files.isDirectory(directory)) Mono.empty()
        else Flux.using({ Files.newDirectoryStream(directory,"*.json") },{ Flux.fromIterable(it) },{ it.close() })
            .concatMap(::deliver,1).then()
    }.subscribeOn(Schedulers.boundedElastic())

    private fun deliver(file: Path): Mono<Void> {
        val name = file.fileName.toString().removeSuffix(".json")
        val request = name.substringBefore('.')
        val trace = AttemptRef(request,name.substringAfter('.'))
        return http.put().uri("/internal/media-batches/items/{id}/result",request)
            .contentType(MediaType.APPLICATION_JSON).bodyValue(FileSystemResource(file)).retrieve()
            .toBodilessEntity().timeout(timeout).then(Mono.fromCallable { Files.deleteIfExists(file) }.subscribeOn(Schedulers.boundedElastic()))
            .onErrorResume { error ->
                if (Files.exists(file)) log.warn("Media batch result pending requestId={} cause={}",request,error.javaClass.simpleName)
                Mono.empty()
            }.then().contextWrite { it.withAttempt(trace) }
    }
}
