package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.BatchPublicationCheck
import org.zooway.control.publishing.PrepaidBatchPublicationFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/admin/catalog/prepaid-batch/{teamId}")
internal class PrepaidBatchPublicationController(private val credentials: AccountCredentialsService, private val releases: PrepaidBatchPublicationFacade) {
    @GetMapping
    fun preview(request: HttpServletRequest, @PathVariable teamId: UUID, @RequestParam publicModel: String, @RequestParam endpointId: String): BatchPublicationCheck {
        credentials.admin(request)
        return releases.preview(teamId, publicModel, endpointId)
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun open(request: HttpServletRequest, @PathVariable teamId: UUID, @RequestParam publicModel: String, @RequestParam endpointId: String) {
        credentials.admin(request)
        releases.open(teamId, publicModel, endpointId)
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun close(request: HttpServletRequest, @PathVariable teamId: UUID, @RequestParam publicModel: String, @RequestParam endpointId: String) {
        credentials.admin(request)
        releases.close(teamId, publicModel, endpointId)
    }
}
