package org.zooway.control.api.portal.catalog

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.catalog.publication.ModelFilter
import org.zooway.control.catalog.runtime.ModelDirectoryFacade
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@FinancialResponse
@RequestMapping("/catalog/models")
internal class CatalogDirectoryController(
    private val credentials: AccountCredentialsService,
    private val models: ModelDirectoryFacade,
) {
    @GetMapping
    fun list(request: HttpServletRequest, @RequestParam(required = false) teamId: UUID?, @ModelAttribute filter: ModelFilter):
        ResponseEntity<Map<String, Any?>> {
        filter.validatePage()
        val user = viewer(request, teamId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(models.list(user, teamId, filter))
    }

    @GetMapping("/{*publicModel}")
    fun detail(request: HttpServletRequest, @RequestParam(required = false) teamId: UUID?, @PathVariable publicModel: String):
        ResponseEntity<Map<String, Any?>> {
        val user = viewer(request, teamId)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(models.detail(user, teamId, publicModel))
    }

    private fun viewer(request: HttpServletRequest, team: UUID?) =
        if (team == null) credentials.optionalUser(request) else credentials.user(request)
}
