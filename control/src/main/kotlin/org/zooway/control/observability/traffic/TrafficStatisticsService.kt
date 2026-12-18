package org.zooway.control.observability.traffic

import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.analytics.trafficWindow
import org.zooway.control.observability.elastic.overview
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.traffic.model.TrafficWindow
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class TrafficStatisticsService(
    private val query: TrafficQuery,
    private val external: ExternalObservability? = null,
) {
    fun overview(range: String, filters: Map<String, String>, owner: UUID? = null, keys: List<UUID> = emptyList(),
                 to: Instant = Instant.now(), details: Boolean = true, absolute: HistoryWindow? = null): Map<String, Any> {
        val window = trafficWindow(range, to, absolute)
        // Arbitrary bounds need exact request times. A Prometheus interval can straddle either edge.
        // All three storage modes retain the per-request facts in PG for the breakdown below.
        val headline = if (owner == null && absolute == null) externalOverview(window, filters) else null
        if (headline != null && !details) return headline
        return query.overview(window, filters, owner, keys, absolute, details, headline)
    }

    private fun externalOverview(window: TrafficWindow, filters: Map<String, String>): Map<String, Any>? {
        val elastic = external?.elastic ?: return null
        if (filters.keys.none { it in setOf("teamId", "userId", "keyId", "businessId", "publicModel", "endpointId") }) {
            external.prometheus?.let { return it.overview(window) }
        }
        // An operator may switch destinations inside the selected range. The single PG request identity
        // then covers both histories and can aggregate percentiles over the complete set once.
        if (query.hasLocalHistory(window)) return null
        return elastic.overview(window, filters)
    }
}
