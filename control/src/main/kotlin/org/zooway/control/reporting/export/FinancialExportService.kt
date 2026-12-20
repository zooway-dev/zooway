package org.zooway.control.reporting.export

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.export.TeamFinancialExport
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class FinancialExportService(private val query: FinancialExportQuery, private val files: CsvDownloadClient) : TeamFinancialExport {
    fun costKeys(response: HttpServletResponse, authorized: () -> Unit, report: () -> Map<String, Any?>) {
        authorized()
        files.stream("cost-keys", response, authorized) { out ->
            val data = report()
            val rows = data.getValue("byKey") as List<*>
            if (rows.size > 50000) badInput(uiText("export.limit"))
            val columns = listOf("teamId", "teamName", "user", "keyId", "keyName", "keyPrefix", "playground",
                "deleted", "expired", "requests", "tokens", "revenue", "cost", "profit", "marginPct", "pending")
            out.write("\uFEFF")
            out.csvRow(listOf("from", "to", "currency") + columns)
            for (row in rows) {
                val key = row as Map<*, *>
                out.csvRow(listOf(data["from"], data["to"], data["currency"]) + columns.map { key[it] })
            }
        }
    }

    override fun teamRequests(window: HistoryWindow, team: UUID, response: HttpServletResponse, authorized: () -> Unit) =
        download(FinancialExport.TEAM_REQUESTS, window, team, response, authorized=authorized)

    override fun walletEntries(window: HistoryWindow, team: UUID, response: HttpServletResponse, authorized: () -> Unit) =
        download(FinancialExport.WALLET_ENTRIES, window, team, response, authorized=authorized)

    fun download(report: FinancialExport, window: HistoryWindow, team: UUID?, response: HttpServletResponse,
                 status: String? = null, channel: String? = null, authorized: () -> Unit) {
        authorized()
        files.stream(report.file, response, authorized) { writer -> query.write(report, window, team, status, channel, writer) }
    }
}
