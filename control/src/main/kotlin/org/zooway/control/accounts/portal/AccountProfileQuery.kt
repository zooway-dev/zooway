package org.zooway.control.accounts.portal

import org.zooway.control.accounts.auth.ACTIVE_CATALOG_OPERATOR
import org.zooway.control.accounts.auth.ACTIVE_PORTAL_SESSION
import org.zooway.control.accounts.teams.portalTeams
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.unauthorized
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class AccountProfileQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun me(sessionDigest: String): Map<String, Any?> {
        val user = db.queryForList("""SELECT u.id,u.login,nullif(u.email,'') AS email,nullif(u.phone,'') AS phone,
            u.show_inference_logs AS "showInferenceLogs",
            u.local_password_enabled AND u.password_hash<>'' AS "canChangePassword",
            EXISTS ($ACTIVE_CATALOG_OPERATOR AND o.user_id=u.id) AS "catalogOperator"
            $ACTIVE_PORTAL_SESSION""", sessionDigest).singleOrNull() ?: unauthorized()
        return user + ("timeZone" to DeploymentTime.zone.id) + ("teams" to db.portalTeams(user.getValue("id") as UUID))
    }
}
