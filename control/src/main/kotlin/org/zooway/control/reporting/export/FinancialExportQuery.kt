package org.zooway.control.reporting.export

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.reports.CUSTOMER_BILLING_ROW
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.billing.reports.walletHistory
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import java.io.Writer
import java.util.UUID
import org.springframework.jdbc.core.PreparedStatementCallback
import org.springframework.jdbc.core.PreparedStatementCreator
import org.springframework.stereotype.Component

internal enum class FinancialExport(val file: String) {
    TEAM_REQUESTS("team-requests"), WALLET_ENTRIES("wallet-entries"), ADMIN_REQUESTS("billing-requests"), ORDERS("recharge-orders")
}

private data class Selection(val columns: String, val source: String, val order: String, val args: List<Any>)

@Component
internal class FinancialExportQuery(private val reporting: ReportingDatabase) {
    /** Count and cursor share a read-only snapshot, including the ledger partition manifest. */
    fun write(report: FinancialExport, window: HistoryWindow, team: UUID?, status: String?, channel: String?, out: Writer) =
        reporting.snapshot {
            val rows = when (report) {
                FinancialExport.TEAM_REQUESTS, FinancialExport.ADMIN_REQUESTS -> requests(report, window, team, status)
                FinancialExport.WALLET_ENTRIES -> entries(window, requireNotNull(team))
                FinancialExport.ORDERS -> orders(window, team, status, channel)
            }
            val count = reporting.jdbc.queryForObject("SELECT count(*) FROM (SELECT 1 ${rows.source} LIMIT 50001) hit",
                Long::class.java, *rows.args.toTypedArray())!!
            if (count > 50000) badInput(uiText("export.limit"))
            val creator = PreparedStatementCreator { conn ->
                conn.prepareStatement("SELECT ${rows.columns} ${rows.source} ORDER BY ${rows.order}").apply {
                    fetchSize = 256
                    rows.args.forEachIndexed { i, arg -> setObject(i + 1, arg) }
                }
            }
            reporting.jdbc.execute(creator, PreparedStatementCallback { stmt ->
                stmt.executeQuery().use { rs ->
                    val columns = 1..rs.metaData.columnCount
                    out.write("\uFEFF")
                    out.csvRow(columns.map(rs.metaData::getColumnLabel))
                    while (rs.next()) out.csvRow(columns.map { rs.getObject(it) })
                }
            })
            Unit
        }

    private fun requests(report: FinancialExport, window: HistoryWindow, team: UUID?, status: String?): Selection {
        val time = if (report == FinancialExport.TEAM_REQUESTS) "r.accepted_at"
            else "coalesce(nullif(r.accepted_at,timestamptz 'epoch'),r.first_seen_at)"
        val args = mutableListOf<Any>(window.fromSql, window.toSql)
        val where = mutableListOf("NOT r.deleted", CUSTOMER_BILLING_ROW, "r.ledger_week IN ${reporting.jdbc.historyWeeks(window)}",
            "$time>=?", "$time<?")
        if (team != null) { where += "r.team_id=?"; args += team }
        if (status != null) { where += "r.sale_status=?"; args += status }
        val columns = """r.request_id,r.team_id,r.public_model,$time AS event_time,r.sale_status,r.sale_currency,r.sale_amount,
            (SELECT coalesce(sum(x.amount),0) FROM billing_adjustment x WHERE x.request_id=r.request_id
             AND x.attempt_id='' AND NOT x.deleted) AS sale_adjustment"""
        return Selection(columns, "FROM billing_request r WHERE " + where.joinToString(" AND "), "$time DESC,r.request_id", args)
    }

    private fun entries(window: HistoryWindow, team: UUID): Selection {
        val period = reporting.jdbc.walletHistory(window, "e", "create_time")
        return Selection("e.create_time,e.team_id,e.kind,e.reference,e.request_id,w.currency,e.amount,e.reason,e.operator_id",
            """FROM billing_wallet_entry e JOIN billing_wallet w ON w.team_id=e.team_id
                WHERE NOT e.deleted AND NOT w.deleted AND e.team_id=? ${period.clause}""",
            "e.create_time DESC,e.kind,e.reference", listOf(team) + period.args)
    }

    private fun orders(window: HistoryWindow, team: UUID?, status: String?, channel: String?): Selection {
        if (status != null && status !in setOf("pending","paid","failed","expired")) badInput(uiText("recharge.status"))
        if (channel != null && channel !in setOf("epay","stripe","creem")) badInput(uiText("recharge.channel"))
        val where = mutableListOf("NOT deleted", "create_time>=?", "create_time<?")
        val args = mutableListOf<Any>(window.fromSql, window.toSql)
        if (team != null) { where += "team_id=?"; args += team }
        if (status != null) { where += "status=?"; args += status }
        if (channel != null) { where += "channel=?"; args += channel }
        return Selection("""id AS order_id,team_id,payer_id,offer_id,channel,currency,amount,bonus_amount,status,
            provider_trade_no,create_time,expires_at,nullif(paid_at,timestamptz 'epoch') AS paid_at""",
            "FROM recharge_order WHERE " + where.joinToString(" AND "), "create_time DESC,id DESC", args)
    }
}
