package org.zooway.control.routing

import org.zooway.control.taskconcurrency.providerOccupancy
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class ChannelRoutingQuery(private val db: JdbcTemplate) {
    fun occupancy(endpoints: List<String>) = db.providerOccupancy(endpoints)

    fun ttft(endpoint: String, api: String): Double? {
        val values = db.queryForList("""SELECT (v->>1)::float8 FROM routing_ttft_recent r
            CROSS JOIN LATERAL jsonb_array_elements(r.samples) WITH ORDINALITY s(v,pos)
            WHERE endpoint_id=? AND api=? AND NOT deleted AND (v->>0)::bigint BETWEEN
            extract(epoch FROM now()-interval '5 minutes')*1000000 AND extract(epoch FROM now())*1000000
            ORDER BY pos""", Double::class.java, endpoint, api)
        val samples = values.filterNotNull()
        if (samples.size < 3) return null
        return samples.asReversed().reduce { prev, sample -> 0.75 * prev + 0.25 * sample }
    }
}
