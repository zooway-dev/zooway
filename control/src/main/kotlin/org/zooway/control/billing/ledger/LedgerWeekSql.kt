package org.zooway.control.billing.ledger

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.springframework.http.HttpStatus

/** Order is part of the detached-week manifest (row counts and relation identities). */
internal val ledgerParents = listOf("billing_request", "billing_attempt", "billing_wallet_entry", "billing_prepaid_lease")

internal fun ledgerLeafNames(week: LocalDate): List<String> {
    if (week.year !in 1..9999 || week.dayOfWeek != DayOfWeek.MONDAY)
        throw ControlProblem(HttpStatus.BAD_REQUEST, "INVALID_LEDGER_WEEK", "week", uiText("ledger.monday"))
    return ledgerParents.map { it + "_w_" + week.format(DateTimeFormatter.BASIC_ISO_DATE) }
}

/** The standalone restore/backup tool reads this same archive SQL from the repository. */
internal class LedgerWeekSql(val week: LocalDate) {
    private companion object {
        val weeklyQueries = requireNotNull(LedgerWeekSql::class.java.getResourceAsStream("/org/zooway/control/ledger-week.queries"))
            .bufferedReader().use { it.readText() }.split("-- @query ").drop(1)
            .associate { it.substringBefore('\n').trim() to it.substringAfter('\n').trim() }
    }

    val children = ledgerLeafNames(week)
    operator fun get(name: String) = weeklyQueries.getValue(name)
        .replace("@week@", "DATE '$week'").replace("@end@", "DATE '${week.plusWeeks(1)}'")
        .replace("@request@",children[0]).replace("@attempt@",children[1]).replace("@entry@",children[2]).replace("@lease@",children[3])
}
