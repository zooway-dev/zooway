package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.control.config.BillingEvidenceRetention
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.maintenance.DayLeaf
import org.zooway.control.maintenance.DayStorageRepo
import org.zooway.control.maintenance.partition.DailyPartitions
import org.zooway.control.http.ControlProblem
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

private enum class DayFamily(val id: String, val utc: Boolean, vararg val members: DailyPartitions) {
    INFERENCE("inference", false, DailyPartitions.INFERENCE),
    ARCHIVE("archive", false, DailyPartitions.ARCHIVES, DailyPartitions.ARCHIVE_PIECES),
    AUDIT("audit", true, DailyPartitions.TRACES),
    REQUESTS("requests", true, DailyPartitions.REQUESTS),
    EVIDENCE("billing-evidence", true, DailyPartitions.EVIDENCE),
    NODES("nodes", false, DailyPartitions.NODES);

    val zone get() = if (utc) UTC else DeploymentTime.zone
}

@Service
internal class DayStorageManager(
    private val store: DayStorageRepo,
    private val tx: TransactionTemplate,
    private val evidence: BillingEvidenceRetention,
    private val history: InferenceRetention,
) {
    private fun protected(family: DayFamily, leaf: DayLeaf, now: Instant): String? {
        // UTC trace/request leaves can still cover hours of today's local traffic on either side of midnight.
        val localMidnight = DeploymentTime.startOfDay(now, 0)
        val physicalMidnight = now.atZone(family.zone).toLocalDate().atStartOfDay(family.zone).toInstant()
        if (leaf.end > minOf(localMidnight, physicalMidnight)) return "STORAGE_DAY_ACTIVE"
        if (family == DayFamily.EVIDENCE && leaf.end > evidence.oldestDay(now.atZone(UTC).toLocalDate()).atStartOfDay(UTC).toInstant())
            return "BILLING_EVIDENCE_IN_RETENTION"
        return null
    }

    fun inventory(): List<Map<String, Any>> {
        val at = store.now()
        val families = DayFamily.entries.flatMap { group -> group.members.map { it to group } }.toMap()
        return store.leaves(families.keys.toList()).map { leaf ->
            val family = families.getValue(leaf.member)
            val reason = protected(family, leaf, at)
            mapOf("family" to family.id, "table" to leaf.member.parent, "name" to leaf.name,
                "day" to leaf.start.atZone(family.zone).toLocalDate(), "zone" to family.zone.id,
                "from" to leaf.start, "to" to leaf.end, "tableBytes" to leaf.tableBytes, "indexBytes" to leaf.indexBytes,
                "estimatedRows" to leaf.estimatedRows, "canClean" to (reason == null), "blockedBy" to (reason ?: ""))
        }
    }

    fun clean(name: String, day: LocalDate?, before: LocalDate?): Map<String, Any> {
        val family = DayFamily.entries.firstOrNull { it.id == name }
            ?: throw ControlProblem(HttpStatus.BAD_REQUEST, "STORAGE_FAMILY_INVALID", "family", uiText("storage.family"))
        if ((day == null) == (before == null))
            throw ControlProblem(HttpStatus.BAD_REQUEST, "STORAGE_RANGE_INVALID", "day", uiText("storage.range"))
        val at = store.now()
        val today = at.atZone(family.zone).toLocalDate()
        if (day != null && day >= today || before != null && before > today) deny("STORAGE_DAY_ACTIVE", day ?: before!!)
        if (family == DayFamily.EVIDENCE) {
            val oldest = evidence.oldestDay(at.atZone(UTC).toLocalDate())
            if (day != null && day >= oldest || before != null && before > oldest) deny("BILLING_EVIDENCE_IN_RETENTION", day ?: before!!)
        }
        val candidates = store.leaves(family.members.toList()).filter {
            val date = it.start.atZone(family.zone).toLocalDate()
            if (day != null) day == date else date < before!!
        }
        for (leaf in candidates) protected(family, leaf, at)?.let { deny(it, leaf.start.atZone(family.zone).toLocalDate()) }
        val removed = mutableListOf<Map<String, Any>>()
        val days = candidates.groupBy { it.start.atZone(family.zone).toLocalDate() }
        try {
            for ((date, group) in days) removed += replaceDay(family, date, group)
        } catch (e: DataAccessException) {
            val busy = (e.mostSpecificCause as? SQLException)?.sqlState in setOf("55P03", "40P01")
            val error = if (busy) ControlProblem(HttpStatus.CONFLICT, "STORAGE_PARTITION_BUSY", "day", uiText("storage.busy"), e)
                else ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_CLEANUP_INTERRUPTED", "day", uiText("storage.interrupted"), e)
            for ((key, value) in result(removed)) error.body.setProperty(key, value)
            throw error
        }
        return result(removed)
    }

    private fun deny(code: String, day: LocalDate): Nothing = throw ControlProblem(HttpStatus.CONFLICT, code, "day",
        if (code == "BILLING_EVIDENCE_IN_RETENTION") uiText("storage.retention", day) else uiText("storage.active", day))

    private fun result(objects: List<Map<String, Any>>) = mapOf("objects" to objects,
        "releasedBytes" to objects.sumOf { it.getValue("releasedBytes") as Long })

    private fun replaceDay(family: DayFamily, date: LocalDate, group: List<DayLeaf>): List<Map<String, Any>> =
        tx.execute {
            // Automatic retirement and manual cleanup serialize only on the same parent. Both archive tables
            // change in one commit. Recreate writable bounds in this transaction so late inserts see no gap.
            family.members.forEach { store.lockParent(it) }
            val current = store.now()
            val existing = store.leaves(family.members.toList(), group.map { it.name }).filter { row -> group.any { it.oid == row.oid } }
            for (row in existing) protected(family, row, current)?.let { reason -> deny(reason, date) }
            if (existing.isEmpty()) return@execute emptyList()
            for (row in existing) {
                if (family == DayFamily.REQUESTS) store.preserveKeyActivity(row.name, DeploymentTime.startOfDay(current, 2).epochSecond / 10)
                else store.lockLeaf(row.name)
            }
            // Existing request counters have already been preserved. Fail immediately if today's traffic
            // holds the parent, instead of queueing new inserts behind a long aggregation or lock upgrade.
            store.lockParents(family.members)
            existing.map { row ->
                val old = store.bytes(row.name)
                store.drop(row.name)
                val reopen = when (family) {
                    DayFamily.EVIDENCE -> false
                    DayFamily.REQUESTS -> row.end > current.minus(history.requestHistoryRetention)
                    DayFamily.INFERENCE, DayFamily.ARCHIVE -> row.end > current.minus(history.retention)
                    DayFamily.AUDIT -> row.end > DeploymentTime.startOfDay(current, 29)
                    DayFamily.NODES -> row.end > DeploymentTime.startOfDay(current, 3)
                }
                // Bounds come from this parent's pg_catalog row, never from the API body.
                if (reopen) store.reopen(row)
                val replacement = if (reopen) store.bytes(row.name) else 0
                mapOf("name" to row.name, "day" to date, "bytesBefore" to old, "bytesAfter" to replacement,
                    "releasedBytes" to maxOf(0L, old - replacement))
            }
        }.orEmpty()
}
