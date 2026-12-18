package org.zooway.control.api.admin.identity

import org.zooway.control.accounts.operator
import org.zooway.control.directory.DirectoryRunRequest
import org.zooway.control.directory.DirectorySourceInput
import org.zooway.control.directory.store.DirectoryHistoryQuery
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.directory.sync.DirectoryRunFacade
import org.zooway.control.directory.sync.DirectorySourceService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/directory-sources")
internal class DirectorySourceController(
    private val sources: DirectorySourceQuery,
    private val settings: DirectorySourceService,
    private val runs: DirectoryRunFacade,
    private val history: DirectoryHistoryQuery,
) {
    @GetMapping fun list(request: HttpServletRequest, @RequestParam(defaultValue="1") page: Int,
        @RequestParam(defaultValue="50") size: Int) = sources.list(request.operator(),page,size)

    @GetMapping("/{id}") fun get(request: HttpServletRequest, @PathVariable id: String) = sources.describe(request.operator(),id)

    @PutMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable id: String, @RequestBody input: DirectorySourceInput) =
        settings.save(request.operator(),id,input)

    @PostMapping("/{id}/runs") fun run(request: HttpServletRequest, @PathVariable id: String,
        @RequestBody input: DirectoryRunRequest) = runs.manual(request.operator(),id,input)

    @GetMapping("/{id}/runs") fun listRuns(request: HttpServletRequest, @PathVariable id: String,
        @RequestParam(defaultValue="50") size: Int, @RequestParam(required=false) before: UUID?) =
        history.list(request.operator(),id,size,before)

    @GetMapping("/{id}/runs/{runId}") fun detail(request: HttpServletRequest, @PathVariable id: String,
        @PathVariable runId: UUID) = history.detail(request.operator(),id,runId)
}
