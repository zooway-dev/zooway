package org.zooway.control.api.internal.tasks

import org.zooway.common.tasks.MediaTaskPage
import org.zooway.common.tasks.BatchResource
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.tasks.BatchResourceService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/internal/accounts/teams/{team}/batch-resources/{kind}")
internal class BatchResourcesController(
    private val credentials: AccountCredentialsService,
    private val resources: BatchResourceService,
) {
    @PutMapping("/{id}")
    fun save(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String,
             @PathVariable id: String, @RequestBody resource: BatchResource): ResponseEntity<BatchResource> {
        credentials.gateway(request)
        val saved = resources.save(request.getHeader("X-Request-Id"), request.getHeader("X-Attempt-Id"), team, kind, id, resource)
        return if (saved == null) ResponseEntity.status(HttpStatus.CONFLICT).build() else ResponseEntity.ok(saved)
    }

    @GetMapping("/{id}")
    fun get(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String,
            @PathVariable id: String, @RequestParam(defaultValue="false") withFileTokenBound: Boolean=false): BatchResource {
        credentials.gateway(request)
        return resources.get(team, kind, id, withFileTokenBound)
    }

    @GetMapping
    fun list(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String, @RequestParam limit: Int,
             @RequestParam ascending: Boolean, @RequestParam after: String?, @RequestParam purpose: String?,
             @RequestParam("api", required = false) apis: Set<String>?): List<BatchResource> {
        credentials.gateway(request)
        return resources.list(team, kind, limit, ascending, after, purpose, apis)
    }

    @GetMapping("/page")
    fun mediaPage(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String,
                  @RequestParam("api") apis: Set<String>, @RequestParam page: Int, @RequestParam size: Int): MediaTaskPage {
        credentials.gateway(request)
        return resources.mediaPage(team, kind, apis, page, size)
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String, @PathVariable id: String) {
        credentials.gateway(request)
        resources.remove(team, kind, id)
    }

    @GetMapping("/{id}/can-delete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun canDelete(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String, @PathVariable id: String) {
        credentials.gateway(request)
        resources.canDelete(team, kind, id)
    }

    @PutMapping("/{id}/observed")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun observed(request: HttpServletRequest, @PathVariable team: UUID, @PathVariable kind: String, @PathVariable id: String,
                 @RequestParam status: String) {
        credentials.gateway(request)
        resources.observed(team, kind, id, status)
    }

    @ExceptionHandler(DuplicateKeyException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun conflictingBinding() = Unit
}
