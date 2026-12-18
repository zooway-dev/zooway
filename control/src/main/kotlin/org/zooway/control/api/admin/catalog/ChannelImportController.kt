package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.accounts.operator
import org.zooway.control.catalog.imports.ChannelImportRequest
import org.zooway.control.catalog.imports.ChannelImportService
import org.zooway.control.catalog.ImportReport
import org.zooway.control.http.forbidden
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
internal class ChannelImportController(private val importer: ChannelImportService) {
    @PostMapping("/admin/catalog/channel-import")
    fun importChannels(request: HttpServletRequest, @RequestBody body: ChannelImportRequest): ImportReport {
        val actor = request.operator()
        val rows = body.rows()
        val auditTarget = rows.joinToString { "${it.index}=${it.kind?.take(10)}/${it.id?.take(256)}" }
        request.setAttribute(OperatorAudit.targetDetails, "dryRun=${body.dryRun}, $auditTarget")
        if (body.items.any { it.hasNonNull("purchaseCardId") || it.hasNonNull("saleCardId") } && "pricing" !in actor.permissions) forbidden()
        val report = importer.execute(body, rows)
        request.setAttribute(OperatorAudit.targetDetails, "dryRun=${body.dryRun}, applied=${report.applied}, $auditTarget")
        return report
    }
}
