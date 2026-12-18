package org.zooway.control.billing.reports

import org.zooway.control.billing.SupplierStatement
import org.zooway.control.billing.requireFinancialWrites
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

@Service
internal class SupplierStatementService(
    private val reports: BillingReportQuery,
    private val changes: SupplierStatementManager,
    private val mapper: ObjectMapper,
) {
    fun recordSupplier(reference: String, supplier: SupplierStatement, actor: UUID) {
        requireFinancialWrites()
        val ref = label(reference, 256)
        val source = mapper.writeValueAsString(supplier)
        // A retained reference owns its original statement even after withdrawal. Only new statements scan the billing period.
        if (changes.recorded(supplier.endpointId, ref, source)) return
        val comparison = reports.compare(supplier)
        changes.record(supplier.endpointId, ref, source, comparison, actor)
    }
}
