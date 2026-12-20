package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import java.time.LocalDate
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class PostgresStorageService(
    private val weeks: LedgerStorageManager,
    private val inventory: LedgerStorageQuery,
    private val days: DayStorageManager,
) {
    fun weeks() = inventory.weeks()
    fun days() = days.inventory()
    fun clean(family: String, day: LocalDate?, before: LocalDate?) = days.clean(family, day, before)
    fun precheck(week: LocalDate) = weeks.precheck(week)

    fun archive(week: LocalDate, confirmed: Boolean): Map<String, Any> {
        requireConfirmation(confirmed, "confirm")
        return weeks.archive(week)
    }

    fun dropDetached(week: LocalDate, backupConfirmed: Boolean): Map<String, Any> {
        requireConfirmation(backupConfirmed, "backupConfirmed")
        return weeks.dropDetached(week)
    }

    private fun requireConfirmation(confirmed: Boolean, field: String) {
        if (!confirmed) throw ControlProblem(HttpStatus.BAD_REQUEST,"STORAGE_CONFIRMATION_REQUIRED",field,uiText("storage.confirm"))
    }
}
