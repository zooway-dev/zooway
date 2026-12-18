package org.zooway.control.billing.reports

import org.zooway.control.billing.ledger.BillingLedgerRepo
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

@Component
internal class SupplierStatementManager(
    private val tx: TransactionTemplate,
    private val ledger: BillingLedgerRepo,
    private val mapper: ObjectMapper,
) {
    fun recorded(endpoint: String, reference: String, source: String): Boolean {
        val match = ledger.recordedSupplier(endpoint, reference, source) ?: return false
        if (!match) throw ResponseStatusException(HttpStatus.CONFLICT, "Supplier reference already has different totals or period")
        return true
    }

    fun record(endpoint: String, reference: String, source: String, comparison: Map<String, Any?>, actor: UUID) {
        tx.executeWithoutResult {
            val added = ledger.insertSupplier(endpoint, reference, source, mapper.writeValueAsString(comparison), actor)
            if (added == 0) check(recorded(endpoint, reference, source)) { "Conflicting statement disappeared" }
        }
    }
}
