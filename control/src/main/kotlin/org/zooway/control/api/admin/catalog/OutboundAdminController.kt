package org.zooway.control.api.admin.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.policy.CatalogOutboundService
import org.zooway.control.catalog.policy.IsolationInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.node.ObjectNode

@RestController
internal class OutboundAdminController(
    private val credentials: CatalogTokens,
    private val outbound: CatalogOutboundService,
) {
    @GetMapping("/admin/outbound/security")
    fun security(request: HttpServletRequest): IsolationInput {
        credentials.admin(request)
        return outbound.security()
    }

    @PutMapping("/admin/outbound/security")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun security(request: HttpServletRequest, @RequestBody value: IsolationInput) {
        credentials.admin(request)
        outbound.security(value)
    }

    @PutMapping("/admin/outbound/{kind}/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun transport(request: HttpServletRequest, @PathVariable kind: String, @PathVariable id: String,
                  @RequestBody value: ObjectNode, @RequestParam(required = false) expectedRevision: Long?) {
        credentials.admin(request)
        outbound.transport(kind, id, value, expectedRevision)
    }

    @PutMapping("/admin/catalog/endpoints/{id}/compat-transform")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun transform(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: RuntimeCatalog.Compat) {
        credentials.admin(request)
        outbound.transform(id, body)
    }
}
