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

@RestController
@RequestMapping("/admin/catalog")
internal class CatalogAdminController(
    private val credentials: CatalogTokens,
    private val catalog: CatalogItemService,
    private val listings: CatalogAdminQuery,
    private val publications: PublicationService,
) {
    @PutMapping("/vendors/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun vendor(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogParty) {
        credentials.admin(request)
        catalog.vendor(id, body)
    }

    @PutMapping("/providers/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun provider(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogParty) {
        credentials.admin(request)
        catalog.provider(id, body)
    }

    @PutMapping("/models/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun model(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogModel) {
        credentials.admin(request)
        catalog.model(id, body)
    }

    @PutMapping("/endpoints/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun endpoint(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogEndpoint) {
        credentials.admin(request)
        val written = catalog.endpoint(id, body)
        if (!written) {
            throw ControlProblem(HttpStatus.CONFLICT, "ENDPOINT_BINDING_IMMUTABLE", "endpointId",
                "Create a new endpoint ID to change providerId or modelId. Historical purchases use the existing binding.")
        }
    }

    @PutMapping("/publications/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun publication(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: CatalogPublication) {
        credentials.admin(request)
        publications.save(id, body)
    }

    @GetMapping("/{kind}")
    fun page(request: HttpServletRequest, @PathVariable kind: String, @RequestParam page: Int?,
             @RequestParam size: Int?, @RequestParam q: String?): Any {
        credentials.admin(request)
        return listings.page(kind, page, size, q)
    }

    @DeleteMapping("/{kind}/{*id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun retire(request: HttpServletRequest, @PathVariable kind: String, @PathVariable id: String) {
        credentials.admin(request)
        if (kind == "publications") publications.retire(id) else catalog.retire(kind, id)
    }

    @GetMapping("/{kind}/{*id}")
    fun detail(request: HttpServletRequest, @PathVariable kind: String, @PathVariable id: String): Map<String, Any?> {
        credentials.admin(request)
        return listings.detail(kind, id)
    }

}
