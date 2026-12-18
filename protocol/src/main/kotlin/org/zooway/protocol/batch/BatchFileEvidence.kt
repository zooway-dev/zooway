package org.zooway.protocol.batch

import org.zooway.common.files.UploadWorkFiles
import org.springframework.core.io.buffer.DataBuffer
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

internal fun <T : Any> withBatchUploadFiles(upload: (Path, BatchFileEvidence) -> Mono<T>): Mono<T> =
    withBatchFile({ UploadWorkFiles.create("zooway-batch-", ".jsonl") }, { Files.deleteIfExists(it) }) { file ->
        withBatchFile(::BatchFileEvidence, BatchFileEvidence::close) { evidence -> upload(file, evidence) }
    }.cancelOn(Schedulers.boundedElastic()) // Cancelling an in-progress write can close the JSONL channel synchronously.

// Terminal signals and cancellation can arrive on a network thread. Schedule the cleanup itself.
private fun <R : Any, T : Any> withBatchFile(open: () -> R, close: (R) -> Unit, use: (R) -> Mono<T>): Mono<T> =
    Mono.usingWhen(Mono.fromCallable(open), use) { file ->
        Mono.fromRunnable<Void> { close(file) }.subscribeOn(Schedulers.boundedElastic())
    }.subscribeOn(Schedulers.boundedElastic())

/** Fixed 48-byte rows keep this sidecar smaller than its input. Digest covers the exact uploaded bytes including LF. */
internal class BatchFileEvidence : AutoCloseable {
    val path = UploadWorkFiles.create("batch-bounds-", ".bin")
    private val rows = try {
        DataOutputStream(Files.newOutputStream(path).buffered())
    } catch (failure: IOException) {
        Files.deleteIfExists(path)
        throw failure
    }
    private val fileDigest = MessageDigest.getInstance("SHA-256")
    private val idDigest = MessageDigest.getInstance("SHA-256")

    fun row(id: String, body: ObjectNode, wire: DataBuffer, cap: Long?, mapper: ObjectMapper) {
        wire.readableByteBuffers().use { parts ->
            for (part in parts) fileDigest.update(part)
        }
        rows.write(idDigest.digest(id.toByteArray(Charsets.UTF_8)))
        // A byte-level tokenizer can fall back to one token per UTF-8 byte. Allow an additional copy for
        // template rendering, plus fixed wrappers per message/tool. Never count a Unicode character as one byte.
        val bytes = mapper.writeValueAsBytes(body).size.toLong()
        val input = 2 * bytes + 256 + 64L * body.path("messages").size() + 128L * body.path("tools").size()
        rows.writeLong(input)
        rows.writeLong(cap ?: 0)
    }

    fun seal(): String {
        rows.close()
        return HexFormat.of().formatHex(fileDigest.digest())
    }

    override fun close() { try { rows.close() } finally { Files.deleteIfExists(path) } }
}
