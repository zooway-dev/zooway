package org.zooway.gateway.routing

import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAccess
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAdmission
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyDecision
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyPermit
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyAdmission
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyDecision
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyPermit
import java.util.concurrent.atomic.AtomicInteger
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

internal class GatewayConcurrencyDenied(status: HttpStatus, stage: String, code: String, reason: String) :
    GatewayAdmissionFailure(stage, code, reason, status = status)
internal class UnconfirmedDelegation(cause: Throwable) :
    ResponseStatusException(HttpStatus.BAD_GATEWAY, "Lost the Protocol response before execution was confirmed", cause)

@Component
class GatewayConcurrency internal constructor(
    private val customer: CustomerConcurrencyAdmission,
    private val provider: ProviderConcurrencyAdmission,
) {
    private val customerSkips = java.util.concurrent.atomic.LongAdder()
    private val providerSkips = java.util.concurrent.atomic.LongAdder()
    internal fun skipCounts() = mapOf("customer_full_skips_total" to customerSkips.sum(), "provider_full_skips_total" to providerSkips.sum())

    internal fun <T : Any> withRequest(
        access: CustomerConcurrencyAccess?, model: String, deadline: Long, route: (CustomerRequestSlots?) -> Mono<T>,
    ): Mono<T> = customer.acquireRequest(access, model, deadline).flatMap { decision ->
        when (decision) {
            CustomerConcurrencyDecision.Unlimited -> route(null)
            is CustomerConcurrencyDecision.Full -> Mono.error(customerLimitReached(decision.scope))
            is CustomerConcurrencyDecision.Granted -> {
                val slots = CustomerRequestSlots(decision.permit)
                Mono.usingWhen(Mono.just(slots), route, { it.leave() }, { value, error ->
                    if (error is UnconfirmedDelegation) Mono.empty<Void>() else value.leave()
                }, { it.leave() })
            }
        }
    }

    /** A synchronous generation or WebSocket owns one request and one selected endpoint for its whole execution. */
    internal fun <T : Any> withEndpoint(
        access: CustomerConcurrencyAccess?, model: String, endpoints: List<String>, deadline: Long, use: (String) -> Mono<T>,
    ): Mono<T> =
        withRequest(access, model, deadline) {
            Mono.usingWhen(select(access, endpoints, 0, deadline), { slots -> use(endpoints[slots.index]) },
                { it.release() }, { slots, error ->
                    // A remote Protocol may still be generating. Both permits already expire at the original deadline.
                    if (error is UnconfirmedDelegation) Mono.empty<Void>() else slots.release()
                }, { it.release() })
        }

    internal fun select(
        access: CustomerConcurrencyAccess?, endpoints: List<String>, first: Int, deadline: Long, channels: ChannelAdmission? = null,
    ): Mono<EndpointSlots> = Mono.defer {
        // concatMap examines one candidate at a time. Only the first dispatch needs to attribute an empty result.
        var passedCustomerLimit = false
        var unavailableChannel = false
        val available = Flux.range(first, endpoints.size - first).concatMap({ index ->
            val endpoint = endpoints[index]
            if (channels?.cooling(endpoint) == true) {
                unavailableChannel = true
                return@concatMap Mono.empty()
            }
            customer.acquireEndpoint(access, endpoint, deadline).flatMap { decision ->
                if (decision is CustomerConcurrencyDecision.Full) {
                    customerSkips.increment()
                    return@flatMap Mono.empty()
                }
                passedCustomerLimit = true
                val customerSlot = (decision as? CustomerConcurrencyDecision.Granted)?.permit
                val pick = acquireProvider(index, endpoint, deadline, customerSlot)
                if (channels == null) pick else pick.flatMap { slots ->
                    slots.admit(channels.admit(endpoint, deadline)).doOnSuccess { if (it == null) unavailableChannel = true }
                }
            }
        }, 1).next().doOnDiscard(EndpointSlots::class.java, EndpointSlots::discard)
        if (first > 0) return@defer available
        available.switchIfEmpty(Mono.defer {
            val failure = if (unavailableChannel) GatewayConcurrencyDenied(HttpStatus.SERVICE_UNAVAILABLE,
                "channel_health", "channel_unavailable", "Eligible channels are cooling down or awaiting a health check")
                else if (passedCustomerLimit) GatewayConcurrencyDenied(HttpStatus.SERVICE_UNAVAILABLE,
                "provider_concurrency", "capacity_exhausted", "All eligible providers are at capacity")
                else customerLimitReached("endpoint")
            Mono.error(failure)
        })
    }

    private fun customerLimitReached(scope: String) =
        GatewayConcurrencyDenied(HttpStatus.TOO_MANY_REQUESTS, "customer_concurrency", "capacity_exhausted", "Customer concurrency limit reached (scope=$scope)")

    private fun acquireProvider(index: Int, endpoint: String, deadline: Long, customerSlot: CustomerConcurrencyPermit?): Mono<EndpointSlots> {
        val pick = provider.acquire(endpoint, deadline).flatMap { decision ->
            when (decision) {
                ProviderConcurrencyDecision.NoSnapshot -> Mono.error(GatewayConcurrencyDenied(HttpStatus.SERVICE_UNAVAILABLE,
                    "provider_concurrency", "snapshot_unavailable", "Provider concurrency snapshot unavailable"))
                ProviderConcurrencyDecision.Full -> {
                    providerSkips.increment()
                    (customerSlot?.release() ?: Mono.empty()).then(Mono.empty())
                }
                ProviderConcurrencyDecision.Unlimited -> Mono.just(EndpointSlots(index, customerSlot, null))
                is ProviderConcurrencyDecision.Granted -> Mono.just(EndpointSlots(index, customerSlot, decision.permit))
            }
        }
        if (customerSlot == null) return pick
        // Before selection a cancellation returns the customer slot. A successful selection transfers it to the dispatch.
        return Mono.usingWhen(Mono.just(customerSlot), { pick }, { Mono.empty<Void>() }, { slot, _ -> slot.release() }, { it.release() })
    }
}

internal class EndpointSlots(
    val index: Int,
    private val customerEndpoint: CustomerConcurrencyPermit? = null,
    private val provider: ProviderConcurrencyPermit? = null,
) {
    var channel: ChannelPermit? = null
        private set

    // Flux.next cancels the candidate search synchronously upon selection. Mono.usingWhen finishes
    // the admission scope before publishing a winner, so that cancellation cannot return its live slots.
    fun admit(admission: Mono<ChannelPermit>): Mono<EndpointSlots> =
        Mono.usingWhen(Mono.just(this), { slots ->
            admission.map { slots.channel = it; slots }
                .switchIfEmpty(Mono.defer { slots.release().then(Mono.empty()) })
        }, { Mono.empty<Void>() }, { slots, _ -> slots.release() }, { it.release() })

    fun release(): Mono<Void> {
        provider?.release()
        return customerEndpoint?.release() ?: Mono.empty()
    }

    fun discard() { release().subscribe() }

    fun response(streaming: Boolean, deadline: Long, request: CustomerRequestSlots?): LimitedChatResponse? {
        if (request == null && customerEndpoint == null && provider == null) return null
        return LimitedChatResponse(streaming, deadline) { Mono.whenDelayError(release(), request?.leave() ?: Mono.empty<Void>()) }
    }
}

/** One owner schedules candidates. An actual Protocol call also holds the request until its outcome is known.
 * This lets an SSE finish after the scheduler has been cancelled, without counting another request for a retry. */
internal class CustomerRequestSlots(private val permit: CustomerConcurrencyPermit) {
    private val owners = AtomicInteger(1)
    fun enterExecution(): Boolean = owners.getAndUpdate { if (it > 0) it + 1 else 0 } > 0
    fun leave(): Mono<Void> = Mono.defer { if (owners.decrementAndGet() == 0) permit.release() else Mono.empty() }
}
