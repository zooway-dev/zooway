package org.zooway.control.dashboard.billing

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
                "CONTROL_BILLING_DASHBOARD_USD_RATES 需要三位币种及正数美元汇率，USD 固定为 1。"
            }
            require(code == "USD" || !containsKey(code)) { "余额查询汇率配置中存在重复币种。" }
            put(code,value)
        }
    }

    fun usd(currency: String, amount: BigDecimal): BigDecimal =
        amount * (rates[currency] ?: conflict("缺少 ${currency} 的美元折算汇率，请配置 CONTROL_BILLING_DASHBOARD_USD_RATES。"))
}

internal fun dashboardWindow(start: String?, end: String?, today: LocalDate): HistoryWindow {
    fun date(text: String): LocalDate {
        if (text.length != 10) badInput("日期须为 YYYY-MM-DD。")
        return try { LocalDate.parse(text) } catch (_: java.time.DateTimeException) { badInput("日期须为 YYYY-MM-DD。") }
    }
    if ((start == null) != (end == null)) badInput("请同时提供 start_date 与 end_date。")
    val from = start?.let(::date) ?: today.withDayOfMonth(1)
    val until = end?.let(::date) ?: today.plusDays(1)
    if (from.year !in 1..9999 || until.year !in 1..9999 || until <= from || until.toEpochDay()-from.toEpochDay()>93)
        badInput("查询区间须大于零且不超过 93 天，end_date 为不含当日的上界。")
    val zone = DeploymentTime.zone
    return HistoryWindow(from.atStartOfDay(zone).toInstant(),until.atStartOfDay(zone).toInstant())
}
