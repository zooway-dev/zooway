package org.zooway.common.observability

import org.zooway.common.observability.context.AttemptMdcAccessor
import org.zooway.common.observability.context.inAttempt
import org.zooway.common.observability.context.withAttempt
import io.micrometer.context.ContextRegistry
import io.micrometer.context.ContextSnapshotFactory
import io.micrometer.context.integration.Slf4jThreadLocalAccessor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import reactor.core.publisher.Mono
import reactor.util.context.Context
import reactor.util.context.ContextView

internal class RequestContextTest {
    private val original = MDC.getCopyOfContextMap()
    private val registry = ContextRegistry().loadContextAccessors().also { AttemptMdcAccessor.register(it) }
    private val snapshots = ContextSnapshotFactory.builder().contextRegistry(registry).clearMissing(true).build()

    @AfterEach fun restoreCallerMdc() {
        if (original == null) MDC.clear() else MDC.setContextMap(original)
    }

    @Test fun `each subscription sees its own attempt and exact MDC even after retry or detach`() {
        val attempt = AttemptRef("request", "second")
        val previous = AttemptRef("request", "first")
        val mdc = Slf4jThreadLocalAccessor.KEY
        val source = Mono.deferContextual { context ->
            snapshots.setThreadLocalsFrom<ContextView>(context).use {
                Mono.just(Triple(context.get<AttemptRef>(AttemptRef::class.java),
                    mapOf("requestId" to MDC.get("requestId"), "attemptId" to MDC.get("attemptId")),
                    context.get<String>("caller")))
            }
        }.inAttempt(attempt)
        val caller = Context.of("caller", "preserved")
        assertFalse(caller.withAttempt(attempt).hasKey(mdc))
        for (context in listOf(caller, caller.withAttempt(attempt), caller.withAttempt(previous),
            caller.withAttempt(attempt).put(mdc, previous.logFields()),
            caller.withAttempt(attempt).put(mdc, attempt.logFields() + ("extra" to "previous")))) {
            assertEquals(Triple(attempt, attempt.logFields(), "preserved"), source.contextWrite(context).block())
        }
    }

    @Test fun `registration uses the attempt key once and no SLF4J map accessor`() {
        AttemptMdcAccessor.register(registry)
        assertSame(AttemptMdcAccessor, registry.threadLocalAccessors.single())
        assertEquals(AttemptRef::class.java, AttemptMdcAccessor.key())
        assertFalse(registry.threadLocalAccessors.any { it is Slf4jThreadLocalAccessor })
    }

    @Test fun `missing attempts clear only managed keys and restore a partially populated caller`() {
        MDC.clear()
        assertNull(AttemptMdcAccessor.getValue())
        MDC.put("thirdParty", "preserved")
        assertNull(AttemptMdcAccessor.getValue())
        for (field in listOf("requestId", "attemptId")) {
            MDC.put(field, "caller")
            val before = MDC.getCopyOfContextMap()
            snapshots.setThreadLocalsFrom<ContextView>(Context.empty()).use {
                assertNull(AttemptMdcAccessor.getValue())
                assertEquals(mapOf("thirdParty" to "preserved"), MDC.getCopyOfContextMap())
            }
            assertEquals(before, MDC.getCopyOfContextMap())
            MDC.remove(field)
        }
    }

    @Test fun `nested retry restores the original attempt without rolling back independent MDC keys`() {
        MDC.clear()
        val first = AttemptRef("request", "first")
        val retry = AttemptRef("request", "retry")
        MDC.put("thirdParty", "outer")
        snapshots.setThreadLocalsFrom<ContextView>(Context.empty().withAttempt(first)).use {
            assertEquals(first, AttemptMdcAccessor.getValue())
            val captured = snapshots.captureAll()
            snapshots.setThreadLocalsFrom<ContextView>(Context.empty().withAttempt(retry)).use {
                assertEquals(retry, AttemptMdcAccessor.getValue())
                assertEquals("outer", MDC.get("thirdParty"))
                MDC.put("thirdParty", "inner")
                captured.setThreadLocals().use { assertEquals(first, AttemptMdcAccessor.getValue()) }
                assertEquals(retry, AttemptMdcAccessor.getValue())
            }
            assertEquals(first, AttemptMdcAccessor.getValue())
        }
        assertNull(AttemptMdcAccessor.getValue())
        assertEquals(mapOf("thirdParty" to "inner"), MDC.getCopyOfContextMap())
    }
}
