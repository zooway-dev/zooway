package org.zooway.control.api.internal.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.access.GatewayAccessService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/accounts")
internal class GatewayAccessController(
    private val credentials: AccountCredentialsService,
    private val access: GatewayAccessService,
) {
    @GetMapping("/access")
    fun access(request: HttpServletRequest): ResponseEntity<AccessSnapshot> {
        credentials.gateway(request)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(access.access())
    }

    @GetMapping("/teams/{team}/batch-endpoints")
    fun batchEndpoints(request: HttpServletRequest, @PathVariable team: UUID, @RequestParam publicModel: String): List<String> {
        credentials.gateway(request)
        return access.batchEndpoints(team, publicModel)
    }

    @GetMapping("/keys/{key}/affinity")
    fun read(request: HttpServletRequest, @PathVariable key: UUID, @RequestParam model: String,
             @RequestParam api: String, @RequestParam revision: Long, @RequestParam(defaultValue = "") businessId: String = ""): ResponseEntity<AccessSnapshot.Preference> {
        credentials.gateway(request)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(access.read(key, model, api, revision, businessId))
    }

    @PutMapping("/keys/{key}/affinity")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remember(request: HttpServletRequest, @PathVariable key: UUID, @RequestParam model: String, @RequestParam api: String,
                 @RequestParam revision: Long, @RequestBody preference: AccessSnapshot.Preference, @RequestParam(defaultValue = "") businessId: String = "") {
        credentials.gateway(request)
        access.remember(key, model, api, revision, preference, businessId)
    }
}
