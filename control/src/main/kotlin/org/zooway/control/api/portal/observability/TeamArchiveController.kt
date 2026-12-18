package org.zooway.control.api.portal.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.http.response.archiveContent
import org.zooway.control.http.response.archivePage
import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.inference.InferenceFacade
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

@RestController
internal class TeamArchiveController(
    private val records: RequestArchiveService,
    private val auth: AccountCredentialsService,
    private val teams: BillingReportQuery,
    private val requests: InferenceFacade,
) {
    @GetMapping("/account/teams/{team}/archives")
    fun member(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(required = false) requestId: String?,
               @RequestParam(required = false) keyId: UUID?, @RequestParam(defaultValue = "0") after: String,
               @RequestParam(defaultValue = "64") limit: Int, @RequestParam(required = false) from: Instant?,
               @RequestParam(required = false) to: Instant?): ResponseEntity<*> {
        val user = auth.user(request)
        teams.requireMember(user, team)
        return records.archivePage(ArchiveScope(team, user), requestId, keyId, after, limit, from, to)
    }

    @GetMapping("/account/teams/{team}/archives/{id}/content")
    fun ownContent(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable id: UUID): ResponseEntity<StreamingResponseBody> {
        val user = auth.user(request)
        requests.requirePortalAccess(team, user)
        return records.archiveContent(ArchiveScope(team, user), null, id)
    }
}
