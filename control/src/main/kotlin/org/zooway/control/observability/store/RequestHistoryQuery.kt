package org.zooway.control.observability.store

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.springframework.jdbc.core.JdbcTemplate

/** The public list orders by completion. Its PG partition key comes from the start of the request. */
internal fun requestHistoryDays(db: JdbcTemplate, from: Instant, to: Instant, args: MutableMap<String, Any>, alias: String = "r"): String {
    val first = from.atZone(ZoneOffset.UTC).toLocalDate()
    val last = to.minusNanos(1).atZone(ZoneOffset.UTC).toLocalDate()
    val days = sortedSetOf<LocalDate>()
    first.datesUntil(last.plusDays(1)).forEach(days::add)
    days += db.queryForList("""SELECT DISTINCT request_day FROM report_request_day_link
        WHERE finished_day BETWEEN ? AND ? AND NOT deleted""", LocalDate::class.java, first, last).filterNotNull()
    val ranges = mutableListOf<String>()
    var start = days.first()
    var end = start
    fun addRange() {
        val index = ranges.size
        args["bucketFrom$index"] = start.toEpochDay() * 8640
        args["bucketTo$index"] = (end.toEpochDay() + 1) * 8640
        ranges += "($alias.request_bucket>=:bucketFrom$index AND $alias.request_bucket<:bucketTo$index)"
    }
    for (day in days.tailSet(start, false)) {
        if (day != end.plusDays(1)) { addRange(); start = day }
        end = day
    }
    addRange()
    return ranges.joinToString(" OR ", "(", ")")
}
