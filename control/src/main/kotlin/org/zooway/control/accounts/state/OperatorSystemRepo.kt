package org.zooway.control.accounts.state

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class OperatorSystemRepo(private val db: JdbcTemplate) {
    fun enableFactoryDiagnosticAccess() {
        check(db.update("""UPDATE operator_system_state SET diagnostic_auto_grant=true,
            last_update_time=clock_timestamp() WHERE singleton AND NOT deleted""") == 1)
    }

    fun lockChanges() = db.lockOperatorChanges()

    // Environment and HTTP initialization can finish hashing concurrently. Recheck under the same row
    // lock before installing credentials, then mark completion in that transaction with the audit entry.
    fun lockPendingOperator(): UUID? =
        db.query("""SELECT user_id FROM operator_system_state WHERE singleton AND NOT initialized AND NOT deleted FOR UPDATE""",
            { r, _ -> r.getObject(1, UUID::class.java) }).singleOrNull()

    fun markOperatorInitialized() {
        db.update("UPDATE operator_system_state SET initialized=true,last_update_time=clock_timestamp() WHERE singleton")
    }
}

// Operator and local security administrator changes take this row before the owner. Two Controls
// could otherwise each see the other administrator survive. The caller's transaction holds both.
internal fun JdbcTemplate.lockOperatorChanges() {
    queryForObject("SELECT singleton FROM operator_system_state WHERE singleton AND NOT deleted FOR UPDATE", Boolean::class.java)
}
