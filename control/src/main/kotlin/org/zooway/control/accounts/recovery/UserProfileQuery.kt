package org.zooway.control.accounts.recovery

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

@Component
internal class UserProfileQuery(private val db: JdbcTemplate) {
    fun authorizedProfile(actor: OperatorIdentity, user: UUID): Map<String, Any?> {
        if (!actor.accounts) forbidden()
        val row = db.queryForList("""SELECT u.id,u.login,u.status,u.display_name AS "displayName",
            u.external_id AS "externalId",u.local_password_enabled AS "localPasswordEnabled",
            nullif(u.email,'') AS email,nullif(u.phone,'') AS phone,u.disabled_reason AS "disabledReason",
            nullif(u.disabled_at,'epoch'::timestamptz) AS "disabledAt",o.user_id IS NOT NULL AS "operatorLinked",
            EXISTS(SELECT FROM operator_account a JOIN account_user au ON au.id=a.user_id
                WHERE a.user_id=? AND a.session_epoch=? AND a.enabled AND NOT a.deleted AND NOT a.must_change_password
                AND au.status='active' AND NOT au.deleted AND 'accounts'=ANY(a.permissions)
                AND (o.user_id IS NULL OR 'security'=ANY(a.permissions))) AS allowed
            FROM account_user u LEFT JOIN operator_account o ON o.user_id=u.id AND NOT o.deleted
            WHERE u.id=? AND NOT u.deleted""", actor.userId, actor.epoch, user).singleOrNull() ?: missing()
        if (row.remove("allowed") != true || (row["operatorLinked"] == true && "security" !in actor.permissions)) forbidden()
        return row
    }
}
