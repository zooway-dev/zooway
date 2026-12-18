package org.zooway.control.directory.store

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.requireSecurityActor
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.directory.DirectorySource
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

private const val DIRECTORY_SOURCE = """SELECT s.*,p.last_update_time AS provider_version FROM directory_sync_source s
    JOIN external_identity_provider p ON p.id=s.identity_provider_id WHERE NOT s.deleted AND s.id=?"""

internal const val DUE_DIRECTORIES = """SELECT id FROM directory_sync_source WHERE enabled AND NOT deleted AND kind<>'scim'
    AND next_run_at<=statement_timestamp() AND lease_until<=statement_timestamp() ORDER BY next_run_at,id LIMIT ?"""

@Service
internal class DirectorySourceQuery(private val db: JdbcTemplate) {
    // A token cannot identify its directory if two enabled sources use the same secret under different names.
    // Keep only the aliased variable names; the normal (unique-secret) path needs no second query.
    private val credentialAliases = System.getenv().entries.filter {
        it.key.startsWith("ZOOWAY_IDP_SECRET_SCIM_") && it.value.isNotBlank()
    }.groupBy({ it.value }, { it.key }).values.filter { it.size > 1 }
        .flatMap { names -> names.map { name -> name to names.filter { it != name } } }.toMap()

    fun scim(id: String): DirectorySource? {
        val source = db.query("$DIRECTORY_SOURCE AND s.enabled AND s.kind='scim' AND p.enabled AND NOT p.deleted",
            DirectorySourceRow, id).singleOrNull() ?: return null
        val aliases = credentialAliases[source.secretEnv] ?: return source
        val shared = db.queryForObject("""SELECT EXISTS(SELECT FROM directory_sync_source WHERE kind='scim'
            AND enabled AND NOT deleted AND secret_env<>'' AND secret_env=ANY(?))""", Boolean::class.java, aliases.toTypedArray())
        return source.takeUnless { shared == true }
    }

    @Transactional(readOnly=true)
    fun describe(actor: OperatorIdentity, id: String): Map<String,Any> {
        db.requireSecurityActor(actor)
        val s = db.query(DIRECTORY_SOURCE, DirectorySourceRow, id).singleOrNull() ?: missing()
        return mapOf("id" to id, "name" to s.name, "kind" to s.kind, "identityProviderId" to s.providerId,
            "enabled" to s.enabled, "authoritativeForDisable" to s.authoritative,
            "scheduleIntervalMinutes" to s.intervalMinutes, "configVersion" to s.version, "config" to s.config,
            "maxDisableRatio" to s.maxDisableRatio, "maxDisableMinCount" to s.maxDisableMinCount, "secretEnv" to s.secretEnv)
    }

    @Transactional(readOnly=true)
    fun list(actor: OperatorIdentity, page: Int, size: Int): Map<String,Any> {
        db.requireSecurityActor(actor)
        val p = ControlListPage(page, size)
        if (p.offset > 10000) badInput("Narrow the directory source page.")
        return db.listPage(p, "SELECT count(*) FROM directory_sync_source WHERE NOT deleted",
            """SELECT id,name,kind,identity_provider_id,enabled,authoritative_for_disable,config_version
                FROM directory_sync_source WHERE NOT deleted ORDER BY id""")
    }

    fun requireSecurityActor(actor: OperatorIdentity) = db.requireSecurityActor(actor)

    fun due(): List<String> = db.query(DUE_DIRECTORIES,{ row, _ -> row.getString("id") },16)

    fun cloudAuthorityTaken(s: DirectorySource, appId: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM directory_sync_source WHERE identity_provider_id=? AND id<>?
            AND kind IN ('feishu','dingtalk','wecom') AND (kind<>? OR coalesce(config->>'corpId',config->>'appId') IS DISTINCT FROM ?))
            """,Boolean::class.java,s.providerId,s.id,s.kind,appId) == true
}
