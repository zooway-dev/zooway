package org.zooway.control.accounts.idp

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.requireSecurityActor
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper

@Repository
internal class IdentityProviderQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(actor: OperatorIdentity, page: Int, size: Int, q: String = ""): Map<String, Any> {
        db.requireSecurityActor(actor)
        val needle = q.trim()
        val from = """FROM external_identity_provider WHERE NOT deleted
            AND (? = '' OR strpos(lower(id),lower(?)) > 0 OR strpos(lower(name),lower(?)) > 0)"""
        return db.listPage(ControlListPage(page, size), "SELECT count(*) $from",
            "SELECT id,name,kind,preset,enabled,portal_enabled,admin_enabled $from ORDER BY id", listOf(needle, needle, needle))
    }

    @Transactional(readOnly = true)
    fun <T> forSecurity(actor: OperatorIdentity, id: String, read: (LoginProvider) -> T): T {
        db.requireSecurityActor(actor)
        return read(provider(id) ?: missing())
    }

    fun provider(id: String): LoginProvider? = db.loginProvider(id)

    fun discoverProviders(admin: Boolean): List<Map<String, Any?>> {
        val flag = if (admin) "admin_enabled" else "portal_enabled"
        val presets = if (admin) corporateIdentityFields.keys else oauthPresets
        val redirects = if (admin) "adminRedirectUris" else "portalRedirectUris"
        return db.queryForList("""SELECT id,name,kind,preset FROM external_identity_provider WHERE NOT deleted AND enabled AND $flag
            AND config <> '{}'::jsonb AND (kind='ldap' OR ((kind='oidc' OR
            (kind='oauth2' AND preset=ANY(?) AND (secret_env<>'' OR credential_version<>''))) AND jsonb_typeof(config->'$redirects')='array'
            AND config->'$redirects'->>0 IS NOT NULL)) ORDER BY name,id""",presets.toTypedArray())
    }

    fun validateIdentity(subject: String, username: String) = validateExternalIdentity(subject, username)

    fun checkSource(id: String, admin: Boolean) = db.checkIdentitySource(id, admin)

    fun binding(provider: String, subject: String): IdentityBinding? = db.identityBinding(provider, subject)

    fun hasDifferentApproval(provider: String, user: UUID, subject: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM external_identity WHERE provider_id=? AND user_id=?
            AND external_subject<>? AND admin_login_approved AND NOT deleted)""", Boolean::class.java, provider, user, subject) == true

    fun owner(provider: String, subject: String): UUID? =
        db.queryForList("""SELECT user_id FROM external_identity
            WHERE provider_id=? AND external_subject=? AND NOT deleted""", UUID::class.java, provider, subject).singleOrNull()

    fun revoked(provider: String, subject: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM external_identity
            WHERE provider_id=? AND external_subject=? AND deleted)""", Boolean::class.java, provider, subject) == true
}

// The admission check, storefront and locking read must all see the same provider fields.
internal const val LOGIN_PROVIDER_FIELDS = """id,name,kind,enabled,portal_enabled,admin_enabled,jit_provision,
    nullif(default_team_id,'00000000-0000-0000-0000-000000000000') AS team,secret_env,config,last_update_time,preset,
    credential_version,credential_ciphertext,credential_mask,credential_key_check"""

internal val loginProviderRow = RowMapper<LoginProvider> { r, _ ->
    LoginProvider(r.getString("id"),r.getString("name"),r.getString("kind"),r.getBoolean("enabled"),
        r.getBoolean("portal_enabled"),r.getBoolean("admin_enabled"),r.getBoolean("jit_provision"),
        r.getString("team").orEmpty(),r.getString("secret_env"),JsonMapper.shared().readTree(r.getString("config")),
        r.getTimestamp("last_update_time").toInstant(),r.getString("preset"), r.getString("credential_version").takeIf(String::isNotEmpty)?.let {
            StoredCredential(it,r.getString("credential_ciphertext"),r.getString("credential_mask"),r.getString("credential_key_check"))
        })
}

internal fun JdbcTemplate.loginProvider(id: String): LoginProvider? =
    query("SELECT $LOGIN_PROVIDER_FIELDS FROM external_identity_provider WHERE id=? AND NOT deleted",
        loginProviderRow, id).singleOrNull()

/** A source may be registered and provisioned before interactive login is enabled. */
internal fun JdbcTemplate.checkIdentitySource(id: String, admin: Boolean) {
    providerId(id)
    if (!providerSupportsAudience(id, admin))
        badInput("Unknown provider or audience is disabled for this provider.")
}

private fun JdbcTemplate.providerSupportsAudience(id: String, admin: Boolean): Boolean {
    val supported = if (admin) "admin_enabled" else "portal_enabled"
    return queryForList("SELECT id FROM external_identity_provider WHERE id=? AND NOT deleted AND $supported",
        String::class.java, id).isNotEmpty()
}

internal fun JdbcTemplate.enabledDirectoryProvider(id: String): Boolean =
    queryForObject("SELECT EXISTS(SELECT FROM external_identity_provider WHERE id=? AND enabled AND NOT deleted)",
        Boolean::class.java, id) == true

internal fun JdbcTemplate.identityBinding(provider: String, subject: String): IdentityBinding? =
    query("""SELECT user_id,external_username,admin_login_approved FROM external_identity
        WHERE provider_id=? AND external_subject=? AND NOT deleted""",
        { r,_ -> IdentityBinding(r.getObject(1,UUID::class.java), r.getString(2), r.getBoolean(3)) }, provider, subject).singleOrNull()

internal fun JdbcTemplate.linkedOperator(user: UUID): Boolean =
    queryForObject("SELECT EXISTS(SELECT FROM operator_account WHERE user_id=? AND NOT deleted)",
        Boolean::class.java, user) == true
