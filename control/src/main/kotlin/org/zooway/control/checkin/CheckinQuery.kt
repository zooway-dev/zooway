package org.zooway.control.checkin

import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class CheckinQuery(private val db: JdbcTemplate) {
    fun walletCurrency(user: UUID): String? = db.query("""SELECT w.currency FROM referral_profile p
        JOIN account_team t ON t.id=p.personal_team_id AND t.billing_mode='PREPAID' AND NOT t.deleted
        JOIN account_member m ON m.user_id=p.user_id AND m.team_id=t.id AND m.portal_access AND NOT m.deleted
        JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted WHERE p.user_id=? AND NOT p.deleted""",
        { row,_ -> row.getString(1) },user).singleOrNull()

    fun recent(user: UUID, today: LocalDate): List<CheckinDay> = db.query("""SELECT checkin_day,currency,amount,streak
        FROM checkin_record WHERE user_id=? AND checkin_day BETWEEN ? AND ? AND NOT deleted ORDER BY checkin_day DESC""",
        { r,_ -> CheckinDay(r.getObject(1,LocalDate::class.java),r.getString(2),r.getBigDecimal(3).toPlainString(),r.getInt(4)) },
        user,today.minusDays(29),today)
}

internal data class CheckinDay(val day: LocalDate, val currency: String, val amount: String, val streak: Int)
