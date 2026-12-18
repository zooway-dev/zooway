package org.zooway.control.billing.realtime

import org.zooway.common.billing.RealtimeFunding
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.customerrate.meteredSessionBinding
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class RealtimeRateQuery(private val db: JdbcTemplate) {
    fun binding(s: RealtimeFunding) =
        db.query("""SELECT h.hold_gateway_instance,n.callback_url FROM billing_request h
            LEFT JOIN LATERAL (SELECT callback_url FROM customer_rate_node
                WHERE boot_id::text=h.hold_gateway_instance AND NOT deleted AND last_update_time>=now()-interval '24 hours'
                ORDER BY heartbeat_day DESC LIMIT 1) n ON true
            WHERE ${ledgerRequest("h")} AND h.hold_realtime_session=? AND h.hold_team_id=? AND h.hold_key_id=? AND NOT h.hold_deleted AND NOT h.deleted""",
            { r,_ -> r.getString(1) to r.getString(2) },s.holdId(1),s.requestId(),s.team(),s.key()).singleOrNull()

    fun meteredBinding(s: RealtimeFunding) = db.meteredSessionBinding(s)
}
