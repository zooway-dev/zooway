package org.zooway.control.accounts.operator

import org.zooway.common.access.OperatorGrantLookup
import org.zooway.control.accounts.state.operatorDiagnosticTeam
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.UNPAGED_ACCOUNT_LIMIT
import org.zooway.control.db.checkedAccountList
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.http.unauthorized
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private const val OPERATOR_ROWS = """SELECT o.user_id AS "userId",o.login,o.display_name AS "displayName",o.local_password_enabled AS "localPasswordEnabled",
    o.permissions,o.enabled,o.must_change_password AS "passwordChangeRequired",
    k.id AS "diagnosticKeyId",k.team_id AS "diagnosticTeamId" FROM operator_account o
    LEFT JOIN account_api_key k ON k.user_id=o.user_id AND k.diagnostic AND NOT k.deleted
    WHERE NOT o.deleted ORDER BY o.login"""

internal data class DiagnosticSlot(val team: UUID, val key: UUID?)
internal data class ExistingOperator(val id: UUID, val login: String, val display: String, val scopes: Set<String>,
                                     val local: Boolean, val enabled: Boolean)

@Component
internal class OperatorQuery(private val db: JdbcTemplate) {
    fun operators(): List<Map<String, Any?>> =
        db.queryForList("$OPERATOR_ROWS LIMIT ?", UNPAGED_ACCOUNT_LIMIT + 1).checkedAccountList().map(::operatorRow)

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    fun operators(pageNumber: Int, size: Int): Map<String,Any> {
        val page = ControlListPage(pageNumber,size)
        val total = db.queryForObject("SELECT count(*) FROM operator_account WHERE NOT deleted",Long::class.java)!!
        val items = if (page.offset >= total) emptyList() else
            db.queryForList("$OPERATOR_ROWS LIMIT ? OFFSET ?",page.size,page.offset).map(::operatorRow)
        return page.result(items,total)
    }

    private fun operatorRow(row: Map<String,Any?>): Map<String,Any?> {
        val roles = (row["permissions"] as java.sql.Array).array as Array<*>
        return row + mapOf("permissions" to roles,"catalog" to ("catalog" in roles),"accounts" to ("accounts" in roles))
    }

    fun owner(keyId: UUID): Map<String, Any?> =
        db.queryForList("""SELECT k.id AS "keyId",k.user_id AS "userId",u.login,k.team_id AS "teamId",t.name AS "teamName",
            k.deleted AS revoked,k.diagnostic,k.allow_protocol_conversion AS "allowProtocolConversion",
            t.allow_protocol_conversion AS "teamAllowsProtocolConversion",
            (t.allow_protocol_conversion AND k.allow_protocol_conversion AND NOT k.deleted) AS "protocolConversionEffective"
            FROM account_api_key k JOIN account_user u ON u.id=k.user_id
            JOIN account_team t ON t.id=k.team_id WHERE k.id=? AND NOT k.playground""", keyId).singleOrNull() ?: missing()

    fun diagnosticSlot(id: UUID): DiagnosticSlot {
        val team = db.operatorDiagnosticTeam()
        val existing = db.queryForList("SELECT id FROM account_api_key WHERE user_id=? AND team_id=? AND diagnostic AND NOT deleted",
            UUID::class.java, id, team).singleOrNull()
        return DiagnosticSlot(team, existing)
    }

    // A concurrent import creates both accounts in one commit. Read them in one snapshot even during preflight.
    fun importMatches(login: String, user: UUID?): List<ExistingOperator> =
        db.query("""SELECT o.user_id,o.login,o.display_name,o.permissions,o.local_password_enabled,o.enabled AND NOT o.deleted
            FROM (VALUES (?::varchar,?::uuid)) AS target(login,user_id)
            LEFT JOIN operator_account o ON o.login=target.login OR o.user_id=target.user_id
            WHERE o.user_id IS NOT NULL OR (target.user_id IS NULL AND EXISTS (
                SELECT FROM account_user u WHERE u.login=target.login))""", { r,_ ->
            val id = r.getObject(1,UUID::class.java) ?: conflict("Link the existing portal account by explicit userId")
            ExistingOperator(id,r.getString(2),r.getString(3),
                (r.getArray(4).array as Array<*>).filterIsInstance<String>().toSet(),r.getBoolean(5),r.getBoolean(6))
        }, login, user)

    fun retainLocalSecurity(id: UUID) {
        val last = db.queryForObject("""WITH local_admin AS (
            SELECT o.user_id,o.must_change_password FROM operator_account o JOIN account_user u ON u.id=o.user_id
            WHERE o.enabled AND NOT o.deleted AND o.local_password_enabled AND o.password_hash<>''
            AND 'security'=ANY(o.permissions) AND u.status='active' AND NOT u.deleted)
            SELECT EXISTS(SELECT FROM local_admin WHERE user_id=?) AND NOT EXISTS(
                SELECT FROM local_admin WHERE user_id<>? AND NOT must_change_password)""",
            Boolean::class.java, id, id)
        if (last == true) throw ControlProblem(HttpStatus.CONFLICT, "LAST_SECURITY_OPERATOR", "enabled",
            "Keep at least one active security operator with a usable local password.")
    }

    fun grants(query: OperatorGrantLookup): Set<String> {
        return db.query("""SELECT o.permissions FROM operator_account o JOIN account_user u ON u.id=o.user_id
            WHERE o.user_id=? AND o.session_epoch=? AND o.enabled AND NOT o.deleted AND NOT o.must_change_password
            AND cardinality(o.permissions)>0 AND u.status='active' AND NOT u.deleted""",
            { row, _ -> (row.getArray(1).array as Array<*>).filterIsInstance<String>().toSet() },
            query.userId, query.epoch).singleOrNull() ?: unauthorized()
    }
}
