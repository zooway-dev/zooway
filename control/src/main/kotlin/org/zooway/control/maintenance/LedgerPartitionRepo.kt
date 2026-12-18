package org.zooway.control.maintenance

import org.zooway.control.billing.ledger.LedgerWeekSql
import org.zooway.control.config.DeploymentTime
import java.time.LocalDate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class LedgerPartitionRepo(private val db: JdbcTemplate) {
    fun prepareWeekChange() {
        db.execute("SET LOCAL lock_timeout='1s'")
        db.queryForObject("SELECT set_config('TimeZone',?,true)", String::class.java, DeploymentTime.postgresZone)
    }

    fun ended(week: LocalDate) = db.queryForObject(
        "SELECT ?::date + 7 <= (clock_timestamp() AT TIME ZONE 'UTC')::date", Boolean::class.java, week) == true

    fun detach(sql: LedgerWeekSql) {
        for (step in listOf("lock_parents", "detach_request", "detach_attempt", "detach_entry", "detach_lease")) {
            db.execute(sql[step])
        }
    }

    fun lockExistingLeaf(name: String): Long? {
        val oid = db.queryForObject("SELECT to_regclass(format('%I.%I',current_schema(),?::text))::oid::bigint",
            Long::class.javaObjectType, name) ?: return null
        db.execute("LOCK TABLE ONLY $name IN ACCESS EXCLUSIVE MODE NOWAIT")
        return oid
    }

    fun dropDetachedLeaf(name: String, oid: Long): Long {
        val size = db.queryForObject("SELECT pg_total_relation_size(?::oid)", Long::class.java, oid)!!
        db.execute("DROP TABLE $name RESTRICT")
        return size
    }
}
