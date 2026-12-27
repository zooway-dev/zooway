package org.zooway.control

import com.zaxxer.hikari.HikariDataSource
import org.zooway.control.config.DeploymentTime
import org.postgresql.PGConnection
import org.springframework.jdbc.core.JdbcTemplate
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

/** Opt-in for data-only scenarios. Each fork owns at most one idle schema; nested callers get distinct schemas. */
internal class DmlSchema(val pool: HikariDataSource, val name: String) {
    private val db = JdbcTemplate(pool)
    private val dates = partitionDates()
    private val layout = relations()

    // Discover FK order from this V1, including the rows inserted by the Flyway catalog callback.
    // Parent scans also see all partitions. Never copy the same rows a second time through a leaf.
    private val tables = db.queryForList("""
        WITH RECURSIVE tree(id, depth) AS (
            SELECT oid, 0 FROM pg_class WHERE relnamespace=current_schema()::regnamespace
                AND relkind IN ('r','p') AND NOT relispartition
            UNION
            SELECT fk.conrelid, tree.depth+1 FROM tree JOIN pg_constraint fk ON fk.confrelid=tree.id
                WHERE fk.contype='f' AND fk.conparentid=0 AND fk.connamespace=current_schema()::regnamespace
        ) CYCLE id SET cyclic USING path
        SELECT quote_ident(c.relname) FROM tree JOIN pg_class c ON c.oid=tree.id
        WHERE NOT c.relispartition GROUP BY c.relname ORDER BY max(tree.depth), c.relname
    """, String::class.java).requireNoNulls()

    // PostgreSQL binary COPY keeps timestamps, arrays, JSON and credentials in memory with their exact types.
    private val rows = pool.connection.use { connection ->
        val copy = connection.unwrap(PGConnection::class.java).copyAPI
        val result = linkedMapOf<String, ByteArray>()
        for (table in tables) {
            val bytes = ByteArrayOutputStream()
            if (copy.copyOut("COPY (SELECT * FROM $table) TO STDOUT (FORMAT BINARY)", bytes) > 0) {
                result[table] = bytes.toByteArray()
            }
        }
        result
    }

    // Include the standalone provider_concurrency_version as well as identity sequences.
    private val reset = buildList {
        for (table in tables.asReversed()) add("DELETE FROM $table")
        val sequences = db.queryForList("""
            SELECT quote_ident(relname) FROM pg_class
            WHERE relnamespace=current_schema()::regnamespace AND relkind='S'
        """, String::class.java).requireNoNulls()
        for (sequence in sequences) {
            val sql = "SELECT format('SELECT setval(%L,%s,%L)', ?,last_value,is_called) FROM $sequence"
            add(db.queryForObject(sql, String::class.java, sequence)!!)
        }
    }.joinToString(";")

    private fun partitionDates() = LocalDate.now(ZoneOffset.UTC) to LocalDate.now(DeploymentTime.zone)

    private fun relations() = db.queryForList("""
        SELECT c.oid, c.relname, i.inhparent FROM pg_class c LEFT JOIN pg_inherits i ON i.inhrelid=c.oid
        WHERE c.relnamespace=current_schema()::regnamespace ORDER BY c.oid
    """)

    private fun restore(): Boolean {
        if (dates != partitionDates() || layout != relations()) return false
        pool.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.execute(reset) }
            val copy = connection.unwrap(PGConnection::class.java).copyAPI
            for ((table, data) in rows) {
                copy.copyIn("COPY $table FROM STDIN (FORMAT BINARY)", data.inputStream())
            }
            connection.commit()
        }
        return true
    }

    fun release() {
        if (pool.hikariPoolMXBean.activeConnections != 0) {
            pool.close()
            error("Connections still in use for retained schema $name")
        }
        // Keep the pool and the schema, but retire any session-local settings, locks and prepared statements.
        pool.hikariPoolMXBean.softEvictConnections()
        if (!idle.compareAndSet(null, this)) discard()
    }

    private fun discard() = pgPhase("drop") { dropTestSchema(pool, name) }

    companion object {
        private val idle = AtomicReference<DmlSchema?>()

        init {
            Runtime.getRuntime().addShutdownHook(Thread({ idle.getAndSet(null)?.discard() }, "drop-idle-control-test-schema"))
        }

        fun acquire(): DmlSchema? {
            val schema = idle.getAndSet(null) ?: return null
            try {
                if (pgPhase("reset") { schema.restore() }) return schema
            } catch (error: Throwable) {
                schema.pool.close()
                System.err.println("Retained PostgreSQL reset schema: ${schema.name}")
                throw error
            }
            schema.discard()
            return null
        }
    }
}
