package org.zooway.control.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.control.http.badInput
import org.zooway.control.pricing.PricingQuery
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class ChannelRoutingService(
    private val health: ChannelHealthRepo,
    private val routing: ChannelRoutingQuery,
    private val prices: PricingQuery,
) {
    fun finish(token: UUID) = health.finish(token)

    fun metrics(query: QuoteRequest): Metrics {
        if (query.endpoints().size !in 1..512 || (query.price() && query.teamId() == null)) badInput("Invalid routing candidates")
        val now = Instant.now()
        val busy = if (query.busy()) routing.occupancy(query.endpoints()) else emptyMap()
        val values = query.endpoints().distinct().associateWith { endpoint ->
            val price = if (query.price()) prices.routingPrice(query.teamId(), query.model(), endpoint, now, query.priceBasis()) else null
            Metric(price?.currency, price?.amount?.toDouble(), if (query.ttft()) routing.ttft(endpoint, query.api()) else null, busy[endpoint])
        }
        return Metrics(values)
    }
}
