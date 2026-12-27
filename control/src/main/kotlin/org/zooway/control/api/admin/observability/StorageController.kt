package org.zooway.control.api.admin.observability

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.accounts.operator
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.external.ElasticStorageService
import org.zooway.control.storage.LedgerRepackService
import org.zooway.control.storage.PostgresStorageService
import org.zooway.control.storage.RepackQuery
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/admin/operations/storage")
internal class StorageController(private val pg: PostgresStorageService, private val elastic: ElasticStorageService,
                                 private val repack: LedgerRepackService, private val history: RepackQuery) {
    data class Cleanup(val backend: String, val family: String, val day: LocalDate? = null,
                       val before: LocalDate? = null, val confirm: Boolean = false)
    data class Confirmation(val confirm: Boolean = false, val backupConfirmed: Boolean = false, val acknowledgeExtraDisk: Boolean = false)

    @GetMapping
    fun inventory() = mapOf("weeks" to pg.weeks(), "postgres" to pg.days(), "elasticsearch" to elastic.inventory(),
        "preflight" to repack.preflight())

    @PostMapping("/cleanup")
    fun clean(request: HttpServletRequest, @RequestBody action: Cleanup): Map<String, Any> {
        if (!action.confirm) throw ControlProblem(HttpStatus.BAD_REQUEST, "STORAGE_CONFIRM_REQUIRED", "confirm", uiText("storage.dailyConfirm"))
        val target = "backend=${action.backend.take(10)}, family=${action.family.take(32)}, day=${action.day}, before=${action.before}"
        request.setAttribute(OperatorAudit.targetDetails, target)
        val result = when (action.backend) {
            "pg" -> pg.clean(action.family, action.day, action.before)
            "es" -> elastic.clean(action.family, action.day, action.before)
            else -> throw ControlProblem(HttpStatus.BAD_REQUEST, "STORAGE_BACKEND_INVALID", "backend", uiText("storage.backend"))
        }
        request.setAttribute(OperatorAudit.targetDetails, "$target, releasedBytes=${result["releasedBytes"]}")
        return result
    }

    @PostMapping("/weeks/{week}/precheck")
    fun precheck(@PathVariable week: LocalDate) = pg.precheck(week)

    @PostMapping("/weeks/{week}/archive")
    fun archive(@PathVariable week: LocalDate, @RequestBody body: Confirmation) = pg.archive(week, body.confirm)

    @PostMapping("/weeks/{week}/drop-detached")
    fun dropDetached(@PathVariable week: LocalDate, @RequestBody body: Confirmation) = pg.dropDetached(week, body.backupConfirmed)

    @PostMapping("/weeks/{week}/repack")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun repack(request: HttpServletRequest, @PathVariable week: LocalDate, @RequestBody body: Confirmation): Map<String, Any> {
        val job = repack.submit(week, body.acknowledgeExtraDisk, request.operator().userId)
        request.setAttribute(OperatorAudit.targetDetails, "week=$week, jobId=${job["id"]}")
        return job
    }

    @GetMapping("/repack/jobs")
    fun jobs(@RequestParam week: LocalDate?, @RequestParam status: String?, @RequestParam from: Instant?, @RequestParam to: Instant?,
             @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "10") size: Int) =
        history.jobs(week, status, HistoryWindow.observation(from, to), page, size)

    @GetMapping("/repack/jobs/{id}")
    fun job(@PathVariable id: UUID) = repack.job(id)

    @PostMapping("/repack/jobs/{id}/acknowledge-stop")
    fun acknowledgeStop(@PathVariable id: UUID, @RequestBody body: Confirmation) = repack.acknowledgeStopped(id, body.confirm)
}
