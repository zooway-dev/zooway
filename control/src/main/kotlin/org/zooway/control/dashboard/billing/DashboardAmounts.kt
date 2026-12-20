package org.zooway.control.dashboard.billing

import org.zooway.common.i18n.uiText
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import java.math.BigDecimal
import java.time.LocalDate

internal class DashboardRates(configuration: String) {
    private val rates = buildMap {
        put("USD",BigDecimal.ONE)
        for (entry in configuration.split(',').filter(String::isNotBlank)) {
            val code = entry.substringBefore('=').trim()
            val value = entry.substringAfter('=',"").trim().toBigDecimalOrNull()
            require(code.length == 3 && code.all { it in 'A'..'Z' } && value != null && value.signum() > 0 &&
                value.precision() <= 38 && value.scale() in 0..30 && (code != "USD" || value.compareTo(BigDecimal.ONE)==0)) {
                uiText("dashboard.rates")
            }
            require(code == "USD" || !containsKey(code)) { uiText("dashboard.duplicate") }
            put(code,value)
        }
    }

    fun usd(currency: String, amount: BigDecimal): BigDecimal =
        amount * (rates[currency] ?: conflict(uiText("dashboard.missingRate", currency)))
}

internal fun dashboardWindow(start: String?, end: String?, today: LocalDate): HistoryWindow {
    fun date(text: String): LocalDate {
        if (text.length != 10) badInput(uiText("dashboard.date"))
        return try { LocalDate.parse(text) } catch (_: java.time.DateTimeException) { badInput(uiText("dashboard.date")) }
    }
    if ((start == null) != (end == null)) badInput(uiText("dashboard.both"))
    val from = start?.let(::date) ?: today.withDayOfMonth(1)
    val until = end?.let(::date) ?: today.plusDays(1)
    if (from.year !in 1..9999 || until.year !in 1..9999 || until <= from || until.toEpochDay()-from.toEpochDay()>93)
        badInput(uiText("dashboard.interval"))
    val zone = DeploymentTime.zone
    return HistoryWindow(from.atStartOfDay(zone).toInstant(),until.atStartOfDay(zone).toInstant())
}
