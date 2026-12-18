package org.zooway.control.accounts.keys

import org.zooway.common.access.ModelKeyIdentity
import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.accounts.store.ACTIVE_KEY
import org.zooway.control.billing.wallet.KEY_BUDGET_TOTALS
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Repository
internal class PortalKeyQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(user: UUID, teamId: UUID?, scope: String): List<Map<String, Any?>> {
        val owner = when (scope) {
            "own" -> user
            "team" -> {
                if (teamId == null) badInput("Team scope requires teamId")
                val admin = db.queryForObject("""SELECT EXISTS (SELECT FROM $PORTAL_MEMBERS m JOIN account_team t ON t.id=m.team_id
                    JOIN account_user u ON u.id=m.user_id AND u.status='active' AND NOT u.deleted
                    WHERE m.user_id=? AND m.team_id=? AND m.team_admin AND NOT m.deleted AND NOT t.deleted)""",
                    Boolean::class.java, user, teamId)
                if (admin != true) throw ResponseStatusException(HttpStatus.FORBIDDEN)
                null
            }
            else -> badInput("Invalid key scope")
        }
        return db.queryForList("""WITH visible_keys AS (
                SELECT k.*,t.allow_protocol_conversion AS team_allows_conversion
                FROM account_api_key k JOIN $PORTAL_MEMBERS m USING(user_id,team_id)
                JOIN account_team t ON t.id=k.team_id JOIN account_user u ON u.id=k.user_id
                WHERE NOT k.diagnostic AND NOT k.playground AND NOT k.deleted AND NOT m.deleted AND NOT t.deleted AND NOT u.deleted AND u.status='active'
                    AND (?::uuid IS NULL OR k.user_id=?) AND (?::uuid IS NULL OR k.team_id=?)
            ), budget_scope(key_id,period,currency,at_time) AS (
                SELECT id,budget_period,budget_currency,statement_timestamp() FROM visible_keys WHERE budget_limit>0
            ), $KEY_BUDGET_TOTALS
            SELECT k.id, k.name, k.user_id AS "userId", k.team_id AS "teamId",
                k.retry_enabled AS "retryEnabled", k.affinity_enabled AS "affinityEnabled",
                k.allow_protocol_conversion AS "allowProtocolConversion",
                (k.allow_protocol_conversion AND k.team_allows_conversion) AS "protocolConversionEffective",
                k.key_prefix AS "keyPrefix", k.create_time AS "createTime",nullif(k.expires_at,'infinity') AS "expiresAt",k.allowed_models AS "allowedModels",
                k.rpm_limit AS "rpmLimit",k.tpm_limit AS "tpmLimit",k.allowed_ips AS "allowedIps",k.budget_limit AS "budgetLimit",k.budget_period AS "budgetPeriod",k.budget_currency AS "budgetCurrency",
                CASE WHEN k.budget_limit>0 THEN coalesce(b.used,0) END AS "budgetUsed",
                $KEY_ACTIVITY
            FROM visible_keys k LEFT JOIN key_budget_totals b ON b.key_id=k.id ORDER BY k.name,k.id""",
            owner, owner, teamId, teamId, DeploymentTime.postgresZone).map { row -> row + listOf("allowedModels","allowedIps").associateWith { (row[it] as java.sql.Array).array } }
    }

    fun playground(user: UUID, team: UUID): ModelKeyIdentity? =
        db.query("""SELECT k.id,k.digest FROM account_api_key k
            WHERE k.user_id=? AND k.team_id=? AND k.playground AND k.expires_at>now() AND $ACTIVE_KEY""",
            { r, _ -> ModelKeyIdentity(user, team, r.getObject(1, UUID::class.java), r.getString(2)) },
            user, team).singleOrNull()

    fun team(key: UUID, owner: UUID): UUID? =
        db.queryForList("SELECT team_id FROM account_api_key WHERE id=? AND user_id=? AND NOT diagnostic AND NOT playground AND NOT deleted",
            UUID::class.java, key, owner).singleOrNull()

    fun modelsGranted(team: UUID, models: Set<String>): Boolean =
        db.queryForObject("SELECT count(*) FROM $EFFECTIVE_TEAM_MODELS m WHERE m.team_id=? AND m.model=ANY(?::text[])",
            Long::class.java, team, models.toTypedArray()) == models.size.toLong()
}
