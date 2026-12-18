package org.zooway.control.accounts.recovery

import org.zooway.control.http.forbidden
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal data class RecoveryAccount(val id: UUID, val epoch: Long)

@Component
internal class AccountRecoveryQuery(private val db: JdbcTemplate) {
    fun forRecovery(email: String): RecoveryAccount? = db.query("""SELECT id,session_epoch FROM account_user
        WHERE email<>'' AND email=? AND status='active' AND local_password_enabled AND NOT deleted""",
        { r, _ -> RecoveryAccount(r.getObject(1, UUID::class.java), r.getLong(2)) }, email).singleOrNull()

    fun epoch(id: UUID): Long = db.queryForList("""SELECT session_epoch FROM account_user
        WHERE id=? AND status='active' AND NOT deleted""", Long::class.java, id).singleOrNull() ?: forbidden()
}
