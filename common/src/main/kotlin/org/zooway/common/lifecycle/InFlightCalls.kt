package org.zooway.common.lifecycle

import org.zooway.common.config.NodeSettings
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.Disposable
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import reactor.core.publisher.Sinks

class ServiceStopping : ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Service is shutting down")

@Component
class InFlightCalls(nodeSettings: NodeSettings) {
    private val service = nodeSettings.serviceName

    private val log = LoggerFactory.getLogger(javaClass)
    private val accepting = AtomicBoolean(true)
    val isAccepting: Boolean get() = accepting.get()
    private val operations = ConcurrentHashMap.newKeySet<Operation>()
    // One initial registration keeps the gate open until the web server starts its drain phase.
    private val registrations = AtomicInteger(1)
    private val drained = CompletableFuture<Void>()
    private val drainListeners = ConcurrentHashMap.newKeySet<Runnable>()
    @Volatile final var forcing = false
        private set

    class Operation internal constructor() {
        private val stop = Sinks.empty<Nothing>()
        @Volatile var stopped = false
            private set

        // When shutdown wins, cancel the HTTP subscription before delivering its terminal error.
        fun <T : Any> interruptible(source: Mono<T>): Mono<T> =
            if (stopped) Mono.error(ServiceStopping()) else Mono.firstWithSignal(stop.asMono(), source)

        internal fun cancel() {
            stopped = true
            stop.tryEmitError(ServiceStopping())
        }
    }

    fun trackRequest(
        response: ServerHttpResponse,
        source: Mono<Void>,
        checkAdmission: Boolean,
        onFinish: (SignalType) -> Unit = {},
    ): Mono<Void> = track(incomingRequest = checkAdmission, onFinish = onFinish) { operation ->
        operation.interruptible(source).onErrorResume(ServiceStopping::class.java) { error ->
            if (response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE)) response.setComplete() else Mono.error(error)
        }
    }

    fun <T : Any> track(
        incomingRequest: Boolean = false,
        onFinish: (SignalType) -> Unit = {},
        work: (Operation) -> Mono<T>,
    ): Mono<T> = Mono.defer {
        val operation = Operation()
        registrations.incrementAndGet()
        operations.add(operation)
        // Register before checking the gate so a concurrent force cannot miss this subscription.
        if (forcing || drained.isDone || (incomingRequest && !accepting.get())) operation.cancel()
        Mono.defer { work(operation) }.doFinally { signal ->
            try {
                onFinish(signal)
            } finally {
                operations.remove(operation)
                release()
            }
        }
    }

    fun onDrain(callback: Runnable): Disposable {
        drainListeners.add(callback)
        // A stream can acquire its provider response after the web server has already closed admission.
        if (!accepting.get()) notifyDrain(callback)
        return Disposable { drainListeners.remove(callback) }
    }

    private fun notifyDrain(callback: Runnable) {
        if (drainListeners.remove(callback)) callback.run()
    }

    internal fun drain(callback: Runnable) {
        if (accepting.compareAndSet(true, false)) {
            log.info("{}_draining", service)
            drainListeners.forEach(::notifyDrain)
            release()
        }
        drained.thenRun(callback)
    }

    internal fun forceRemaining(callback: Runnable) {
        if (!drained.isDone) {
            forcing = true
            log.warn("{}_forcing_shutdown operations={}", service, operations.size)
            operations.forEach(Operation::cancel)
        }
        drained.thenRun(callback)
    }

    private fun release() {
        if (registrations.decrementAndGet() == 0) drained.complete(null)
    }
}

@Configuration(proxyBeanMethods = false)
class InFlightCallPhases {
    private val webDrainPhase = WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE

    @Bean fun waitForCalls(shutdown: InFlightCalls): SmartLifecycle =
        Phase(webDrainPhase, shutdown::drain)

    // Spring advances here when the server and our calls have drained, or their shared grace has expired.
    @Bean fun cancelRemainingCalls(shutdown: InFlightCalls): SmartLifecycle =
        Phase(webDrainPhase - 1, shutdown::forceRemaining)

    private class Phase(private val order: Int, private val action: (Runnable) -> Unit) : SmartLifecycle {
        @Volatile private var running = false
        override fun getPhase() = order
        override fun isRunning() = running
        override fun isPauseable() = false
        override fun start() { running = true }
        override fun stop() = stop(Runnable {})
        override fun stop(callback: Runnable) = action {
            running = false
            callback.run()
        }
    }
}
