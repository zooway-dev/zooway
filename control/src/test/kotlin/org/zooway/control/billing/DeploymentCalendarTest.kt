package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.billing.wallet.keyBudgetUsed
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import java.sql.Timestamp
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

@ResourceLock("java.util.TimeZone.default")
internal class DeploymentCalendarTest {
    @Test fun `local midnight agrees across budgets statements charts and daily quota partitions on both DST changes`() {
        val original = TimeZone.getDefault()
        try {
            checkDay("Asia/Shanghai", LocalDate.of(2026,11,1), 24)
            checkDay("GMT+08:00", LocalDate.of(2026,11,1), 24)
            checkDay("America/Los_Angeles", LocalDate.of(2026,3,8), 23)
            checkDay("America/Los_Angeles", LocalDate.of(2026,11,1), 25)
        } finally { TimeZone.setDefault(original) }
    }

    private fun checkDay(name: String, day: LocalDate, hours: Long) {
        val zone = ZoneId.of(name)
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        val start = day.atStartOfDay(zone).toInstant()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant()
        assertEquals(hours,Duration.between(start,end).toHours())
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'calendar')",team)
            val key = pg.apiKey(team)
            val times = listOf(start.minusSeconds(1),start,end.minusSeconds(1),end)
            times.forEachIndexed { i, at ->
                val week = pg.prepareLedgerAt(at)
                pg.db.update("""INSERT INTO billing_request(ledger_week,request_id,accepted_at,first_seen_at,team_id,key_id,sale_status,sale_currency,sale_amount)
                    VALUES (?,?,?,?,?,?,'priced','CNY',?)""",week,"calendar-$i",Timestamp.from(at),Timestamp.from(at),team,key,i+1)
            }
            pg.tx.executeWithoutResult {
                // The actual pgJDBC session inherits the JVM zone even if this cluster was initialized in UTC.
                val sessionDates = times.map { at ->
                    pg.db.queryForObject("SELECT (?::timestamptz)::date", LocalDate::class.java, Timestamp.from(at))
                }
                assertEquals(listOf(day.minusDays(1),day,day,day.plusDays(1)),sessionDates)
                pg.db.execute("SET LOCAL TIME ZONE 'UTC'")
                assertEquals(5,pg.db.keyBudgetUsed(key,"daily","CNY",Timestamp.from(start)).intValueExact())
                if (day.dayOfMonth == 1)
                    assertEquals(9,pg.db.keyBudgetUsed(key,"monthly","CNY",Timestamp.from(start)).intValueExact())
                val statement = BillingReportQuery(pg.db,pg.tx,pg.mapper).statement(team,start,end)
                val row = (statement["dailyTrend"] as List<*>).single() as Map<*,*>
                assertEquals(day.toString(), row["day"].toString())
                assertEquals(5,(row["amount"] as Number).toInt())
                val costs = CostAnalyticsQuery(NamedParameterJdbcTemplate(pg.db)).overview("month",null,null,"CNY",end)
                assertEquals(day.withDayOfMonth(1).atStartOfDay(zone).toInstant(),costs["from"])
                val trend = (costs["dailyTrend"] as List<*>).map { it as Map<*,*> }.single { it["day"] == day }
                assertEquals(5,(trend["revenue"] as Number).toInt())
            }
            pg.partitions().customerRates(day)
            for (at in times) pg.db.update("INSERT INTO customer_rate_epoch(bucket,owners) VALUES (?,'{}')",at.epochSecond/10)
            val inDay = pg.db.queryForList("SELECT bucket FROM customer_rate_d_" + day.toString().replace("-","") + " ORDER BY bucket",Long::class.java)
            assertEquals(listOf(start.epochSecond/10,end.epochSecond/10-1),inDay)
            assertEquals(start.epochSecond/10,CustomerRateHistoryQuery(pg.db).oldest(day.plusDays(2).atStartOfDay(zone).toInstant()))
        }
    }

    @Test fun `changing deployment timezone keeps the old partition and fills uncovered hours without double allocation`() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            PostgresFixture.open().retainingOnFailure { pg ->
                val day = LocalDate.of(2026,11,1)
                pg.partitions().customerRates(day)
                val bucket = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()/10
                pg.db.update("INSERT INTO customer_rate_epoch(bucket,owners) VALUES (?,'{}')",bucket)
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                repeat(2) { pg.partitions().customerRates(day.plusDays(1)) }
                val last = day.plusDays(4).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()/10-1
                pg.db.update("INSERT INTO customer_rate_epoch(bucket,owners) VALUES (?,'{}')",last)
                assertEquals(listOf(bucket,last),pg.db.queryForList("SELECT bucket FROM customer_rate_epoch ORDER BY bucket",Long::class.java))
            }
        } finally { TimeZone.setDefault(original) }
    }
}
