package org.zooway.control.http

import org.zooway.control.config.DeploymentTime
import java.time.Instant
import java.sql.Timestamp
import org.springframework.http.HttpStatus

/** Public history filters use local calendar days for the span, and instants for both SQL bounds. */
internal data class HistoryWindow(val from: Instant, val to: Instant) {
    val fromSql: Timestamp get() = sqlBound(from)
    val toSql: Timestamp get() = sqlBound(to)

    companion object {
        private const val FROM = "from"
        private const val TO = "to"
        const val OBSERVATION_DAYS = 31L
        const val KEYWORD_DAYS = 7L

        // Both >= from and < to need the ceiling at the database's microsecond resolution.
        fun sqlBound(instant: Instant): Timestamp {
            val remainder = instant.nano % 1000
            return Timestamp.from(if (remainder == 0) instant else instant.plusNanos((1000 - remainder).toLong()))
        }

        fun observation(from: Instant?, to: Instant?): HistoryWindow? =
            if (from == null && to == null) null else require(from, to, OBSERVATION_DAYS)

        fun require(from: Instant?, to: Instant?, maxDays: Long = 93): HistoryWindow {
            if (from == null || to == null) throw ControlProblem(HttpStatus.BAD_REQUEST, "HISTORY_RANGE_REQUIRED",
                if (from == null) FROM else TO, "请同时提供 from 和 to，时间须包含时区。")
            if (from >= to || from < MIN_TIME || to > MAX_TIME)
                throw ControlProblem(HttpStatus.BAD_REQUEST, "HISTORY_RANGE_INVALID", TO, "$FROM 必须早于 $TO，年份须在 0001 至 9999 之间。")
            if (to > from.atZone(DeploymentTime.zone).plusDays(maxDays).toInstant())
                throw ControlProblem(HttpStatus.BAD_REQUEST, "HISTORY_RANGE_TOO_LONG", TO, "请缩小时间范围，最多可查询 ${maxDays} 天。")
            return HistoryWindow(from, to)
        }

        private val MIN_TIME = Instant.parse("0001-01-01T00:00:00Z")
        private val MAX_TIME = Instant.parse("9999-12-31T23:59:59.999999999Z")
    }
}
