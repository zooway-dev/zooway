package org.zooway.control.accounts.state

import org.zooway.common.access.ModelKeyIdentity
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.http.forbidden
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

internal fun JdbcTemplate.requireSecurityActor(actor: OperatorIdentity) {
    if ("security" !in actor.permissions) forbidden()
    val current = queryForObject("""SELECT EXISTS(SELECT FROM operator_account o JOIN account_user u ON u.id=o.user_id
        WHERE o.user_id=? AND o.session_epoch=? AND o.enabled AND NOT o.must_change_password AND NOT o.deleted
        AND u.status='active' AND NOT u.deleted AND 'security'=ANY(o.permissions))""", Boolean::class.java, actor.userId, actor.epoch)
    if (current != true) forbidden()
}

@Component
internal class OperatorSystemQuery(private val db: JdbcTemplate) {
    fun requireSecurityActor(actor: OperatorIdentity) = db.requireSecurityActor(actor)

    fun diagnosticIdentity(user: UUID): ModelKeyIdentity? =
        db.query("""SELECT k.team_id,k.id,k.digest FROM account_api_key k
            JOIN operator_system_state b ON b.diagnostic_team_id=k.team_id
            WHERE k.user_id=? AND k.diagnostic AND NOT k.deleted AND k.expires_at>now()""",
            { r, _ -> ModelKeyIdentity(user, r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java), r.getString(3)) },
            user).singleOrNull()

    fun organizationImportAccess(user: UUID, epoch: Long): Pair<UUID, Boolean>? =
        db.query("""SELECT b.diagnostic_team_id,'finance'=ANY(o.permissions)
            FROM operator_system_state b CROSS JOIN operator_account o JOIN account_user u ON u.id=o.user_id
            WHERE b.singleton AND NOT b.deleted AND o.user_id=? AND o.session_epoch=? AND o.enabled
            AND NOT o.must_change_password AND NOT o.deleted AND 'accounts'=ANY(o.permissions)
            AND u.status='active' AND NOT u.deleted""",
            { r, _ -> r.getObject(1, UUID::class.java) to r.getBoolean(2) }, user, epoch).singleOrNull()

    fun usesDiagnosticTeam(team: UUID, parent: UUID) = db.usesDiagnosticTeam(team, parent)

    fun operatorInitializationPending(): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM operator_system_state WHERE singleton AND NOT initialized AND NOT deleted)",
            Boolean::class.java) == true
}

internal fun JdbcTemplate.usesDiagnosticTeam(team: UUID, parent: UUID): Boolean =
    queryForObject("""SELECT EXISTS(SELECT FROM operator_system_state WHERE singleton
        AND diagnostic_team_id IN (?,?) AND diagnostic_team_id<>'00000000-0000-0000-0000-000000000000')""",
        Boolean::class.java, team, parent) == true

internal fun JdbcTemplate.operatorDiagnosticTeam(): UUID =
    queryForObject("SELECT diagnostic_team_id FROM operator_system_state WHERE singleton", UUID::class.java)!!
