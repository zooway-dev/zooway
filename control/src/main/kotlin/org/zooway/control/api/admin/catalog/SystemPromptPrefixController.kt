package org.zooway.control.api.admin.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.catalog.policy.SystemPromptPrefixService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

internal data class SystemPromptInput(val prefix: String? = null)

@RestController
@RequestMapping("/admin/outbound/system-prompt-prefixes")
internal class SystemPromptPrefixController(private val credentials: CatalogTokens, private val prefixes: SystemPromptPrefixService) {
    @GetMapping
    fun list(request: HttpServletRequest): List<RuntimeCatalog.SystemPromptPrefix> {
        credentials.admin(request)
        return prefixes.list()
    }

    @PutMapping("/{scope}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun put(request: HttpServletRequest, @PathVariable scope: String, @RequestParam(defaultValue = "") target: String,
            @RequestBody body: SystemPromptInput) {
        credentials.admin(request)
        request.setAttribute(OperatorAudit.targetDetails, "scope=$scope, target=${target.take(256)}")
        prefixes.write(scope, target, body.prefix, remove = false)
    }

    @DeleteMapping("/{scope}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(request: HttpServletRequest, @PathVariable scope: String, @RequestParam(defaultValue = "") target: String) {
        credentials.admin(request)
        request.setAttribute(OperatorAudit.targetDetails, "scope=$scope, target=${target.take(256)}")
        prefixes.write(scope, target, null, remove = true)
    }
}
