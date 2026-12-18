package org.zooway.control.api.internal.billing

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.dashboard.billing.KeyDashboardQuery
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
internal class KeyDashboardController(private val auth: AccountCredentialsService, private val dashboard: KeyDashboardQuery) {
    @GetMapping("/internal/accounts/keys/{key}/dashboard/{resource}")
    fun read(request: HttpServletRequest, @PathVariable key: UUID, @PathVariable resource: String,
             @RequestParam revision: Long, @RequestParam(name="start_date") start: String?,
             @RequestParam(name="end_date") end: String?): ResponseEntity<*> {
        auth.gateway(request)
        if (resource !in setOf("subscription","usage")) return ResponseEntity.notFound().build<Any>()
        return try {
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dashboard.read(key,revision,resource=="usage",start,end))
        } catch (e: ResponseStatusException) {
            ResponseEntity.status(e.statusCode).cacheControl(CacheControl.noStore())
                .body(mapOf("error" to mapOf("type" to "billing_error","message" to e.reason)))
        }
    }
}
