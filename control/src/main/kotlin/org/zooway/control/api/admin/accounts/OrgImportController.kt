package org.zooway.control.api.admin.accounts

import org.zooway.control.accounts.management.AccountImportInput
import org.zooway.control.accounts.management.AccountImportResult
import org.zooway.control.accounts.management.OrganizationImportService
import org.zooway.control.accounts.operator
import org.zooway.control.http.forbidden
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class OrgImportController(private val input: AccountImportInput, private val importer: OrganizationImportService) {
    @PostMapping("/admin/accounts/org/import", consumes = ["application/json", "text/csv"])
    fun apply(request: HttpServletRequest, @RequestParam(defaultValue = "true") dryRun: Boolean): AccountImportResult {
        val actor = request.operator()
        if (!actor.accounts) forbidden()
        return importer.apply(actor, input.read(request), dryRun)
    }
}
