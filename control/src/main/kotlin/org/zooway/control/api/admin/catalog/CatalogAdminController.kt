package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.channel.CatalogAdminQuery
import org.zooway.control.catalog.channel.CatalogItemService
import org.zooway.control.publishing.PublicationService
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.CatalogParty
import org.zooway.control.catalog.CatalogPublication
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.zooway.control.http.ControlProblem
import org.springframework.web.bind.annotation.*
import org.springframework.web.bind.annotation.RequestMethod.POST
import org.springframework.web.bind.annotation.RequestMethod.PUT
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/admin/catalog")
internal class CatalogAdminController(
    private val credentials: CatalogTokens,
    private val catalog: CatalogItemService,
    private val listings: CatalogAdminQuery,
    private val publications: PublicationService,
) {
    @RequestMapping("/vendors/{*id}", method = [POST, PUT])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun vendor(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogParty) {
        credentials.admin(request)
        catalog.vendor(id, body, createOnly = request.method == "POST")
    }

    @RequestMapping("/providers/{*id}", method = [POST, PUT])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun provider(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogParty,
                 @RequestParam(defaultValue = "false") onlyIfUnconfigured: Boolean = false,
                 @RequestParam(required = false) expectedRevision: Long? = null) {
        credentials.admin(request)
        catalog.provider(id, body, request.method == "POST", onlyIfUnconfigured, expectedRevision)
    }

    @RequestMapping("/models/{*id}", method = [POST, PUT])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun model(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogModel,
              @RequestParam(required = false) expectedRevision: Long? = null) {
        val actor = credentials.admin(request)
        catalog.model(id, body, createOnly = request.method == "POST", expectedRevision = expectedRevision,
            canEditReference = actor.catalog && "pricing" in actor.permissions)
    }

    // The catch-all accepts IDs with slashes. Never interpret an endpoint operation as a new ID.
    @PostMapping("/endpoints/{id}/probe", "/endpoints/{id}/probe/receipt", "/endpoints/{id}/compat-transform")
    fun reservedOperation(request: HttpServletRequest) {
        credentials.admin(request)
        throw ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED)
    }

    @RequestMapping("/endpoints/{*id}", method = [POST, PUT])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun endpoint(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogEndpoint) {
        credentials.admin(request)
        val written = catalog.endpoint(id, body, createOnly = request.method == "POST")
        if (!written) {
            throw ControlProblem(HttpStatus.CONFLICT, "ENDPOINT_BINDING_IMMUTABLE", "endpointId",
                "Create a new endpoint ID to change providerId or modelId. Historical purchases use the existing binding.")
        }
    }

    @PostMapping("/publication-preview/{*id}")
    fun preview(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogPublication): Map<String, Any> {
        val actor = credentials.admin(request)
        return publications.preview(id, body, actor.catalog && actor.accounts)
    }

    @RequestMapping("/publications/{*id}", method = [POST, PUT])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun publication(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogPublication,
                    @RequestParam(required = false) expectedRevision: Long? = null) {
        val actor = credentials.admin(request)
        publications.save(id, body, request.method == "POST", expectedRevision, actor.catalog && actor.accounts)
    }

    @GetMapping("/{kind}")
    fun page(request: HttpServletRequest, @PathVariable kind: String, @RequestParam page: Int?,
             @RequestParam size: Int?, @RequestParam q: String?,
             @RequestParam(required = false) vendorId: String? = null,
             @RequestParam(required = false) kimiBatchModelId: String? = null): Any {
        val actor = credentials.admin(request)
        return listings.page(kind, page, size, q, vendorId, kimiBatchModelId, "pricing" in actor.permissions)
    }

    @DeleteMapping("/{kind}/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun retire(request: HttpServletRequest, @PathVariable kind: String, @PathVariable id: String) {
        credentials.admin(request)
        if (kind == "publications") publications.retire(id) else catalog.retire(kind, id)
    }

    @GetMapping("/{kind}/{*id}")
    fun detail(request: HttpServletRequest, @PathVariable kind: String, @PathVariable id: String): Map<String, Any?> {
        val actor = credentials.admin(request)
        return listings.detail(kind, id, "pricing" in actor.permissions)
    }

}
