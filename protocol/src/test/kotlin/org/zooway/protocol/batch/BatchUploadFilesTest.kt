package org.zooway.protocol.batch

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.json.JsonMapper

internal class BatchUploadFilesTest {
    @Test fun `success and failure from the response thread finish after both files are removed on a worker`() {
        for (fail in listOf(false, true)) {
            lateinit var files: List<Path>
            val failure = IllegalStateException("mock upstream failed")
            val result = withBatchUploadFiles { body, evidence ->
                files = listOf(body, evidence.path)
                assertTrue(files.all { Files.exists(it) })
                Mono.delay(Duration.ofMillis(1), Schedulers.parallel()).map {
                    assertTrue(Schedulers.isInNonBlockingThread())
                    if (fail) throw failure
                    "receipt"
                }
            }.materialize().doOnNext {
                assertFalse(Schedulers.isInNonBlockingThread())
                assertTrue(files.none { Files.exists(it) })
            }.block(Duration.ofSeconds(5))!!
            if (fail) assertSame(failure, result.throwable) else assertEquals("receipt", result.get())
        }
    }

    @Test fun `cancelling a pending upstream response also removes both upload files`() {
        val acquired = CompletableFuture<List<Path>>()
        val subscription = withBatchUploadFiles { body, evidence ->
            Mono.never<String>().doOnSubscribe { acquired.complete(listOf(body, evidence.path)) }
        }.subscribe()
        val files = acquired.get(5, TimeUnit.SECONDS)
        Schedulers.parallel().schedule(subscription::dispose)
        awaitRemoval(files)
    }

    @Test fun `disconnect during the upload closes the open writer off the network thread`() {
        val opened = CompletableFuture<List<Path>>()
        val cancelledOnNetworkThread = CompletableFuture<Boolean>()
        val jsonl = BatchJsonl(JsonMapper.builder().build())
        val subscription = withBatchUploadFiles { body, evidence ->
            val pending = Flux.never<DataBuffer>()
                .doOnSubscribe { opened.complete(listOf(body, evidence.path)) }
                .doOnCancel { cancelledOnNetworkThread.complete(Schedulers.isInNonBlockingThread()) }
            jsonl.prepare(pending, body, "public", "provider", evidence) {}.thenReturn("uploaded")
        }.subscribe()
        val files = opened.get(5, TimeUnit.SECONDS)
        Schedulers.parallel().schedule(subscription::dispose)
        assertFalse(cancelledOnNetworkThread.get(5, TimeUnit.SECONDS))
        awaitRemoval(files)
    }

    private fun awaitRemoval(files: List<Path>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (files.any { Files.exists(it) } && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(files.none { Files.exists(it) })
    }
}
