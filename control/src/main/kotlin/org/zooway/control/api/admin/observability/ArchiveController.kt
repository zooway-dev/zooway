package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.http.response.archiveContent
import org.zooway.control.http.response.archivePage
import org.zooway.control.observability.archive.RequestArchiveService
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

@RestController
internal class ArchiveController(
    private val records: RequestArchiveService,
    private val auth: AccountCredentialsService,
) {
    @GetMapping("/admin/observability/requests/{requestId}/archives", "/admin/observability/archives")
    fun admin(request: HttpServletRequest, @PathVariable(required = false) requestId: String?, @RequestParam(required = false) keyId: UUID?,
              @RequestParam(name = "requestId", required = false) selectedRequest: String?,
              @RequestParam(required = false) from: Instant?, @RequestParam(required = false) to: Instant?,
              @RequestParam(defaultValue = "0") after: String, @RequestParam(defaultValue = "64") limit: Int,
              @RequestParam(required = false) teamId: UUID? = null): ResponseEntity<*> {
        auth.admin(request)
        if (requestId != null && selectedRequest != null && selectedRequest != requestId)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Conflicting request IDs")
        return records.archivePage(null, requestId ?: selectedRequest, keyId, after, limit, from, to, teamId)
    }

    @GetMapping("/admin/observability/requests/{requestId}/archives/{id}/content")
    fun adminContent(request: HttpServletRequest, @PathVariable requestId: String, @PathVariable id: UUID): ResponseEntity<StreamingResponseBody> {
        auth.admin(request)
        return records.archiveContent(null, requestId, id)
    }
}
