package org.zooway.control.api.internal.routing

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.runtime.RuntimeCatalogFacade
import org.zooway.control.http.catalogTag
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
internal class RuntimeCatalogController(
    private val tokens: CatalogTokens,
    private val snapshots: RuntimeCatalogFacade,
) {
    @PutMapping("/internal/catalog/validation/{revision}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun validation(request: HttpServletRequest, @PathVariable revision: Long, @RequestBody checks: List<RuntimeCatalog.EndpointCheck>) {
        tokens.service(request)
        snapshots.validation(revision, checks)
    }

    @GetMapping("/internal/catalog/snapshot")
    fun snapshot(request: HttpServletRequest): ResponseEntity<RuntimeCatalog> {
        tokens.service(request)
        val tags = request.getHeaders(HttpHeaders.IF_NONE_MATCH).asSequence().flatMap { it.split(',').asSequence() }
            .map { it.trim().removePrefix("W/") }.toSet()
        val (revision, catalog) = snapshots.snapshot { "*" in tags || catalogTag(it) in tags }
        val tag = catalogTag(revision)
        return if (catalog == null) ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(tag).build()
        else ResponseEntity.ok().eTag(tag).cacheControl(CacheControl.noCache()).body(catalog)
    }
}
