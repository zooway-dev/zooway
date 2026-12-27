package org.zooway.control.api.portal.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.observability.inference.InferenceFacade
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class TeamInferenceController(
    private val credentials: AccountCredentialsService,
    private val inference: InferenceFacade,
) {
    @GetMapping("/account/teams/{team}/inference-logs")
    fun ownRequests(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam(defaultValue = "1") page: Int,
                    @RequestParam(defaultValue = "25") size: Int, @RequestParam(required = false) from: Instant?,
                    @RequestParam(required = false) to: Instant?, @RequestParam(required = false) publicModel: String?,
                    @RequestParam(required = false) keyId: UUID?, @RequestParam(required = false) outcome: String?): ResponseEntity<*> {
        val result = inference.ownRequests(credentials.user(request), team, page, size, from, to, publicModel, keyId, outcome) {
            credentials.user(request)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }

    @GetMapping("/account/teams/{team}/inference-logs/{requestId}")
    fun ownRequest(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable requestId: String,
                   @RequestParam(defaultValue = "0") after: String, @RequestParam(defaultValue = "256") limit: Int): ResponseEntity<*> {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(inference.ownRequest(credentials.user(request), team, requestId, after, limit).also { credentials.user(request) })
    }
}
