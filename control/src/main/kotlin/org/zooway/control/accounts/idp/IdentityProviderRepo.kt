package org.zooway.control.accounts.idp

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.requireSecurityActor
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class IdentityProviderRepo(private val db: JdbcTemplate) {
    // Login and synchronization keep the provider stable through identity binding.
    fun lockProvider(id: String): LoginProvider? =
        db.query("SELECT $LOGIN_PROVIDER_FIELDS FROM external_identity_provider WHERE id=? AND NOT deleted FOR SHARE",
            loginProviderRow, id).singleOrNull()

    // A concurrent edit cannot replace the authority during registration or login. The security
    // operation keeps the operator lock before this row, and releases both at transaction end.
    fun lockProviderMetadata(actor: OperatorIdentity, id: String): Map<String, Any?>? {
        db.requireSecurityActor(actor)
        return db.queryForList("SELECT kind,preset FROM external_identity_provider WHERE id=? AND NOT deleted FOR UPDATE", id).singleOrNull()
    }

    fun lockConfiguration(actor: OperatorIdentity, id: String): LoginProvider? {
        db.requireSecurityActor(actor)
        return lockProvider(id)
    }

    fun registerProvider(id: String, name: String, kind: String, preset: String, enabled: Boolean,
                         portalEnabled: Boolean, adminEnabled: Boolean): Int =
        db.update("""INSERT INTO external_identity_provider(id,name,kind,preset,enabled,portal_enabled,admin_enabled)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING""", id, name, kind, preset, enabled, portalEnabled, adminEnabled)

    fun updateProviderMetadata(id: String, name: String?, enabled: Boolean?,
                               portalEnabled: Boolean?, adminEnabled: Boolean?) {
        db.update("""UPDATE external_identity_provider SET name=coalesce(?,name),enabled=coalesce(?,enabled),
            portal_enabled=coalesce(?,portal_enabled),admin_enabled=coalesce(?,admin_enabled),last_update_time=clock_timestamp() WHERE id=?""",
            name, enabled, portalEnabled, adminEnabled, id)
    }

    fun saveProviderLogin(id: String, secret: String, stored: StoredCredential?, jit: Boolean,
                          team: UUID, config: String) {
        db.update("""UPDATE external_identity_provider SET secret_env=?,credential_version=?,credential_ciphertext=?,credential_mask=?,
            credential_key_check=?,jit_provision=?,default_team_id=?,config=?::jsonb,last_update_time=clock_timestamp()
            WHERE id=?""",secret,stored?.version.orEmpty(),stored?.ciphertext.orEmpty(),stored?.mask.orEmpty(),
            stored?.keyCheck.orEmpty(),jit,team,config,id)
    }

    fun checkPortalSource(id: String, directoryProvisioning: Boolean) {
        if (directoryProvisioning) {
            if (!db.enabledDirectoryProvider(id)) badInput("Enable the directory's identity provider before provisioning.")
        } else db.checkIdentitySource(id, false)
    }

    fun linkedOperator(user: UUID): Boolean = db.linkedOperator(user)

    fun binding(provider: String, subject: String): IdentityBinding? = db.identityBinding(provider, subject)

    fun bind(provider: String, subject: String, username: String, user: UUID, admin: Boolean): Int {
        // The unique subject serializes two concurrent first claims. Neither writer can change the original owner.
        return db.update("""INSERT INTO external_identity(id,provider_id,external_subject,external_username,user_id,admin_login_approved)
            VALUES (?,?,?,?,?,?) ON CONFLICT(provider_id,external_subject) WHERE NOT deleted DO UPDATE
            SET external_username=EXCLUDED.external_username,admin_login_approved=external_identity.admin_login_approved OR EXCLUDED.admin_login_approved,
                last_update_time=clock_timestamp()
            WHERE external_identity.user_id=EXCLUDED.user_id AND (EXCLUDED.admin_login_approved OR NOT external_identity.admin_login_approved)
            AND (external_identity.external_username<>EXCLUDED.external_username OR (EXCLUDED.admin_login_approved AND NOT external_identity.admin_login_approved))""",
            UuidV7.create(),provider,subject,username,user,admin)
    }

    fun lockApproval(provider: String, subject: String, user: UUID): Boolean? =
        db.queryForList("""SELECT admin_login_approved FROM external_identity
            WHERE provider_id=? AND external_subject=? AND user_id=? AND NOT deleted FOR SHARE""",
            Boolean::class.java, provider, subject, user).singleOrNull()

    fun claim(provider: String, subject: String, username: String, user: UUID): Boolean =
        db.update("""INSERT INTO external_identity(provider_id,external_subject,external_username,user_id)
            VALUES (?,?,?,?) ON CONFLICT(provider_id,external_subject) WHERE NOT deleted DO NOTHING""",
            provider, subject, username, user) == 1
}
