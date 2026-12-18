package org.zooway.control.billing.realtime

import org.zooway.common.billing.RealtimeFunding
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class RealtimeRateService(private val query: RealtimeRateQuery, private val client: RealtimeRateClient) {
    fun admit(s: RealtimeFunding, first: Int,last: Int): RealtimeFunding {
        // Protocol knows the session identity. Only the original wallet hold selects a trusted Gateway callback address.
        val record = query.binding(s) ?: return s.withRateBoot(null)
        if(record.first=="realtime") return s.withRateBoot(null)
        val boot=runCatching { UUID.fromString(record.first) }.getOrNull() ?: realtimeRateUnavailable()
        val target=record.second?.takeIf(String::isNotEmpty) ?: realtimeRateUnavailable()
        return client.call(s,first,last,boot,target)
    }

    /** The first admission binds the server-discovered Gateway callback for this token-limited session. */
    fun admitMetered(s: RealtimeFunding, first: Int, last: Int): RealtimeFunding? {
        val binding = query.meteredBinding(s) ?: return null
        return client.call(s,first,last,UUID.fromString(binding.first),binding.second?.takeIf(String::isNotEmpty) ?: realtimeRateUnavailable())
    }
}
