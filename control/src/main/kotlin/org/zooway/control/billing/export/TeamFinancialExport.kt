package org.zooway.control.billing.export

import org.zooway.control.http.HistoryWindow
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID

/** The portal contract always requires a team and only exposes its own sale and wallet records. */
internal interface TeamFinancialExport {
    fun teamRequests(window: HistoryWindow, team: UUID, response: HttpServletResponse, authorized: () -> Unit)
    fun walletEntries(window: HistoryWindow, team: UUID, response: HttpServletResponse, authorized: () -> Unit)
}
