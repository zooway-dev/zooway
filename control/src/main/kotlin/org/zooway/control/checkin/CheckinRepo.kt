package org.zooway.control.checkin

import org.zooway.common.i18n.uiText
import org.zooway.control.http.conflict
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class CheckinRepo(private val db: JdbcTemplate) {
    fun claim(user: UUID, team: UUID, day: LocalDate, ref: UUID, currency: String, amount: BigDecimal): Int =
        db.query("""INSERT INTO checkin_record(user_id,team_id,checkin_day,reference,currency,amount,streak)
            VALUES (?,?,?,?,?,?,1+coalesce((SELECT streak FROM checkin_record WHERE user_id=? AND checkin_day=? AND NOT deleted),0))
            ON CONFLICT(user_id,checkin_day) DO NOTHING RETURNING streak""",
            { r,_ -> r.getInt(1) },user,team,day,ref,currency,amount,user,day.minusDays(1)).singleOrNull()
            ?: conflict(uiText("checkin.already"))
}
