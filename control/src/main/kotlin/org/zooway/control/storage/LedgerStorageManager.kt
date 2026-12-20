package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.LedgerWeekSql
import org.zooway.control.http.ControlProblem
import org.zooway.control.maintenance.LedgerPartitionRepo
import java.sql.SQLException
import java.time.LocalDate
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

internal fun storageConflict(code: String, detail: String): Nothing =
    throw ControlProblem(HttpStatus.CONFLICT, code, "week", detail)

@Service
internal class LedgerStorageManager(
    private val ledger: BillingLedgerRepo,
    private val partitions: LedgerPartitionRepo,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
) {
    fun precheck(week: LocalDate): Map<String, Any> = change(week) { sql, archived ->
        val blocked = when {
            archived -> listOf(mapOf("code" to "detached", "detail" to uiText("storage.archived")))
            !partitions.ended(week) -> listOf(mapOf("code" to "current_week", "detail" to uiText("storage.currentWeek")))
            else -> ledger.archiveBlockers(sql)
        }
        val result = mapOf("eligible" to blocked.isEmpty(), "reasons" to blocked)
        val check = ledger.saveWeekCheck(week, mapper.writeValueAsString(result))
        mapOf("week" to week.toString(), "check" to mapper.readTree(check))
    }

    fun archive(week: LocalDate): Map<String, Any> {
        return change(week) { sql, archived ->
            if (archived) return@change mapOf("week" to week.toString(), "state" to "detached", "releasedBytes" to 0L)
            if (!partitions.ended(week)) storageConflict("LEDGER_WEEK_ACTIVE", uiText("storage.future"))
            ledger.lockArchiveInputs(sql)
            val blocked = ledger.archiveBlockers(sql)
            if (blocked.isNotEmpty()) {
                val error = ControlProblem(HttpStatus.CONFLICT, "LEDGER_ARCHIVE_BLOCKED", "week", blocked.joinToString { it.getValue("detail") })
                error.body.setProperty("reasons", blocked)
                throw error
            }
            ledger.carryAndMarkArchived(sql)
            partitions.detach(sql)
            mapOf("week" to week.toString(), "state" to "detached", "releasedBytes" to 0L)
        }
    }

    fun dropDetached(week: LocalDate): Map<String, Any> {
        return change(week) { sql, archived ->
            if (!archived) storageConflict("LEDGER_WEEK_ONLINE", uiText("storage.backup"))
            val removed = mutableListOf<Map<String, Any>>()
            for ((index, name) in sql.children.withIndex()) {
                val oid = partitions.lockExistingLeaf(name) ?: continue
                if (!ledger.ownsDetachedLeaf(week, index, oid, name))
                    storageConflict("LEDGER_DETACHED_IDENTITY_CHANGED", uiText("storage.leaf", name))
                val size = partitions.dropDetachedLeaf(name, oid)
                removed += mapOf("name" to name,"bytes" to size)
            }
            mapOf("week" to week.toString(), "state" to "detached", "removed" to removed,
                "releasedBytes" to removed.sumOf { it.getValue("bytes") as Long })
        }
    }

    internal fun onCompletedOnlineWeek(week: LocalDate, operation: () -> Map<String, Any>) = change(week) { _, archived ->
        if (archived || !partitions.ended(week)) storageConflict("LEDGER_REPACK_WEEK_INELIGIBLE", uiText("storage.repack"))
        operation()
    }

    private fun change(week: LocalDate, work: (LedgerWeekSql, Boolean) -> Map<String, Any>): Map<String, Any> {
        val sql = LedgerWeekSql(week)
        try {
            return tx.execute {
                partitions.prepareWeekChange()
                val archived = ledger.lockWeekForStorage(sql)
                    ?: throw ControlProblem(HttpStatus.NOT_FOUND,"LEDGER_WEEK_UNKNOWN","week",uiText("storage.unknownWeek"))
                work(sql,archived)
            }
        } catch (error: DataAccessException) {
            if ((error.mostSpecificCause as? SQLException)?.sqlState == "55P03")
                storageConflict("STORAGE_LOCK_BUSY",uiText("storage.lock"))
            throw error
        }
    }
}
