package org.zooway.control.billing.realtime

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class RealtimeWalletQuery(private val db: JdbcTemplate) {
    fun expiredUnsent() =
        db.queryForList("""SELECT request_id,hold_team_id AS team_id FROM billing_request WHERE hold_realtime_session<>''
            AND NOT hold_realtime_armed AND hold_state='held' AND NOT hold_deleted AND NOT deleted AND hold_accepted_at<now()-interval '305 seconds' LIMIT 256""")
}
