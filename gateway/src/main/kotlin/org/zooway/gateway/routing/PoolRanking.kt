package org.zooway.gateway.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.gateway.config.GatewayRoutingSettings
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyAdmission
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.random.Random
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

internal data class CandidateOrder(val endpoints: List<String>, val preferred: String? = null)

@Component
internal class PoolRanking(private val control: RouteControl, private val capacity: ProviderConcurrencyAdmission,
                          private val channels: ChannelAdmission,
                          routingConfig: GatewayRoutingSettings) {
    private val interval = routingConfig.metricInterval

    private class Cached(val until: Long, source: Mono<Metrics>) {
        @Volatile var observed: Metrics? = null
            private set
        val value = source.doOnNext { observed = it }.onErrorReturn(Metrics(emptyMap())).cache()
    }
    private val quotes = ConcurrentHashMap<QuoteRequest, Cached>()
    private data class Load(val at: Long, val value: Double)
    private val loads = ConcurrentHashMap<String, Load>()

    init { require(interval.toMillis() in 100..300_000) }

    @Scheduled(fixedDelay = 60_000)
    fun removeExpired() {
        val oldest = System.currentTimeMillis() - 300_000
        quotes.entries.removeIf { it.value.until < oldest }
        loads.entries.removeIf { it.value.at < oldest }
    }

    fun order(original: CandidateOrder, policy: Policy?, team: UUID, model: String, api: String, streaming: Boolean): Mono<CandidateOrder> {
        if (policy == null || original.endpoints.size < 2) return Mono.just(original)
        val price = policy.price() > 0
        val key = QuoteRequest(team.takeIf { price }, model, api, original.endpoints.sorted(), price, streaming && policy.ttft() > 0,
            policy.busy() > 0, policy.priceBasis())
        val metrics = if (key.price() || key.ttft() || key.busy()) metrics(key) else Mono.just(Metrics(emptyMap()))
        return metrics.map { values ->
            val busy = if (policy.busy() == 0.0) emptyMap() else loads(original.endpoints, values.endpoints())
            val unavailable = original.endpoints.filterTo(mutableSetOf()) { channels.cooling(it) || capacity.knownFull(it) }
            original.copy(endpoints = rankPool(original, policy, values.endpoints(), busy, unavailable = unavailable))
        }
    }

    private fun loads(endpoints: List<String>, metrics: Map<String, Metric>): Map<String, Double> {
        val now = System.currentTimeMillis()

        return endpoints.mapNotNull { endpoint ->
            val sample = listOfNotNull(capacity.occupancy(endpoint), metrics[endpoint]?.busy()).maxOrNull() ?: return@mapNotNull null
            val load = loads.compute(endpoint) { _, old -> when {
                old == null || now - old.at > 60_000 -> Load(now, sample)
                now - old.at < 100 -> old
                else -> Load(now, old.value * 0.75 + sample * 0.25)
            } }!!
            endpoint to load.value
        }.toMap()
    }

    private fun metrics(key: QuoteRequest): Mono<Metrics> {
        val now = System.currentTimeMillis()
        quotes[key]?.takeIf { it.until > now }?.let { return it.value }
        return quotes.compute(key) { _, old ->
            if (old != null && old.until > now) return@compute old
            val previous = old?.takeIf { now - it.until < 300_000 }?.observed
            val result = control.http.post().uri("/metrics").bodyValue(key).retrieve().bodyToMono(Metrics::class.java)
                .timeout(Duration.ofSeconds(1)).map { fresh -> smoothPrices(previous, fresh) }
            Cached(now + interval.toMillis(), result)
        }!!.value
    }

    private fun smoothPrices(previous: Metrics?, fresh: Metrics): Metrics {
        if (previous == null) return fresh
        return Metrics(fresh.endpoints().mapValues { (id, metric) ->
            val prior = previous.endpoints()[id]
            if (prior?.price() != null && prior.currency() == metric.currency() && metric.price() != null)
                Metric(metric.currency(), 0.75 * prior.price() + 0.25 * metric.price(), metric.ttft(), metric.busy())
            else metric
        })
    }
}

/** Weighted draws without replacement. A better measured channel has a greater chance of
 * winning its pair. Even two healthy channels with different TTFT retain exploration traffic. */
internal fun rankPool(order: CandidateOrder, policy: Policy, metrics: Map<String, Metric>, busy: Map<String, Double>,
                      random: Random = Random.Default, unavailable: Set<String> = emptySet()): List<String> {
    fun weight(id: String) = policy.members()[id]?.weight() ?: 1.0
    val groups = order.endpoints.groupBy { policy.members()[it]?.priority() ?: 0 }.toSortedMap()
    val result = ArrayList<String>(order.endpoints.size)
    for (group in groups.values) {
        val (eligible, postponed) = group.partition { it !in unavailable }
        val remaining = eligible.toMutableList()
        if (order.preferred != null && remaining.remove(order.preferred)) result.add(order.preferred)
        val currency = eligible.map { metrics[it]?.currency() }.distinct().singleOrNull()
        val usePrice = currency != null && eligible.all { metrics[it]?.price() != null }
        val useTtft = eligible.all { metrics[it]?.ttft() != null }
        val useBusy = eligible.all(busy::containsKey)
        while (remaining.size > 1) {
            val a = draw(remaining, null, ::weight, random)
            val b = draw(remaining, a, ::weight, random)
            fun difference(x: Double, y: Double) = (y-x) / maxOf(x,y,0.000001)
            var score = 0.0
            if (useTtft) score += policy.ttft() * difference(metrics.getValue(a).ttft(),metrics.getValue(b).ttft())
            if (usePrice) score += policy.price() * difference(metrics.getValue(a).price(),metrics.getValue(b).price())
            if (useBusy) score += policy.busy() * (busy.getValue(b)-busy.getValue(a))
            // With no comparable evidence the first weighted draw is already the correct distribution.
            val chosen = if (score == 0.0) a else {
                val odds = (weight(a) / weight(b)) * exp(score.coerceIn(-3.0,3.0))
                if (random.nextDouble() < odds / (1 + odds)) a else b
            }
            remaining.remove(chosen)
            result.add(chosen)
        }
        result.addAll(remaining)
        result.addAll(postponed)
    }
    return result
}

private fun draw(group: List<String>, excluded: String?, weight: (String) -> Double, random: Random): String {
    var point = random.nextDouble() * group.sumOf { if (it == excluded) 0.0 else weight(it) }
    for (id in group) {
        if (id == excluded) continue
        point -= weight(id)
        if (point < 0) return id
    }
    return group.last { it != excluded }
}
