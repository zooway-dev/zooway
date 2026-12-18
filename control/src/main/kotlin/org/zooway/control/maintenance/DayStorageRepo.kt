package org.zooway.control.maintenance

import org.zooway.control.customerrate.retainKeyActivity
import org.zooway.control.maintenance.partition.DailyPartitions
import org.zooway.control.maintenance.partition.dropSnapshotDay
import org.zooway.control.maintenance.partition.lockDayLeaf
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class DayStorageRepo(private val db: JdbcTemplate) {
    fun now() = db.databaseNow()
    fun leaves(members: List<DailyPartitions>, names: List<String>? = null) = db.dailyLeaves(members, names)

    fun lockParent(member: DailyPartitions) = member.lockParentMaintenance(db)
    fun preserveKeyActivity(name: String, oldestWindow: Long) = retainKeyActivity(db, name, oldestWindow)
    fun lockLeaf(name: String) = db.lockDayLeaf(name)

    fun lockParents(members: Array<out DailyPartitions>) {
        val parents = members.joinToString(",") { "ONLY ${it.parent}" }
        db.execute("LOCK TABLE $parents IN ACCESS EXCLUSIVE MODE NOWAIT")
    }

    fun bytes(name: String) = db.dayTableBytes(name)
    fun drop(name: String) = db.dropSnapshotDay(name)

    // Only a pg_catalog row obtained after locking the parent supplies identifiers and bounds.
    fun reopen(row: DayLeaf) = db.execute("CREATE TABLE ${row.name} PARTITION OF ${row.member.parent} ${row.bounds}")
}
