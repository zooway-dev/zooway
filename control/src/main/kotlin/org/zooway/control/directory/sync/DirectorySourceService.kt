package org.zooway.control.directory.sync

import org.zooway.control.http.validationMessage
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.IdentityProviderRepo
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.checkSecretReference
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.DirectorySourceInput
import org.zooway.control.directory.connector.cloudDirectoryConfig
import org.zooway.control.directory.connector.cloudDirectoryKinds
import org.zooway.control.directory.connector.ldapBaseChanged
import org.zooway.control.directory.store.DirectoryObjectQuery
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.directory.store.DirectorySourceRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import java.math.BigDecimal
import java.time.Instant
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class DirectorySourceService(
    private val manager: DirectorySourceManager,
    private val sources: DirectorySourceRepo,
    private val query: DirectorySourceQuery,
    private val objects: DirectoryObjectQuery,
    private val providers: IdentityProviderRepo,
    private val history: DirectoryHistoryManager,
    private val audit: OperatorAuditRepo,
) {
    private val json = JsonMapper.shared()

    fun save(actor: OperatorIdentity, id: String, input: DirectorySourceInput) = manager.edit(id) { old ->
        query.requireSecurityActor(actor)
        val s = merge(id, old, input)
        val provider = providers.lockProvider(s.providerId) ?: badInput("Register the login provider first.")
        if (s.kind == "ldap" && provider.kind != "ldap") badInput("LDAP synchronization requires an LDAP identity provider.")
        if (s.kind in cloudDirectoryKinds) checkCloudAuthority(s,old,provider)
        if (s.kind == "ldap" && ldapBaseChanged(s.config, provider.config, old?.config) && objects.hasObjects(id))
            conflict("Register a new directory source for a different managed subtree.")
        if (s.enabled && !provider.enabled) badInput("Enable the identity provider before enabling the directory source.")
        if (old != null && (s.kind != old.kind || s.providerId != old.providerId))
            conflict("Use a new directory source for a different identity authority.")
        if (old == null) {
            if (!sources.insert(s)) conflict("Directory source ID or machine credential reference is already reserved.")
        } else if (s != old) {
            history.interrupt(id)
            sources.update(s)
        }
        audit.change("directory_source.configured", "directory_sync_source", id, emptyMap())
    }

    private fun merge(id: String, old: DirectorySource?, i: DirectorySourceInput): DirectorySource {
        val kind = i.kind ?: old?.kind ?: badInput("Missing directory source kind.")
        if (kind !in cloudDirectoryKinds && kind != "ldap" && kind != "scim") badInput("Unsupported directory source kind.")
        val provider = i.identityProviderId ?: old?.providerId ?: badInput("Missing identityProviderId.")
        val name = label(i.name ?: old?.name ?: id, 120)
        val interval = i.scheduleIntervalMinutes ?: old?.intervalMinutes ?: 60
        val ratio = (i.maxDisableRatio ?: old?.maxDisableRatio ?: BigDecimal("0.20")).stripTrailingZeros()
        val count = i.maxDisableMinCount ?: old?.maxDisableMinCount ?: 10
        if (interval !in 1..10080 || ratio.signum() <= 0 || ratio > BigDecimal.ONE || count < 1)
            badInput("Invalid sync interval or disable threshold.")
        val env = i.secretEnv ?: old?.secretEnv.orEmpty()
        checkSecretReference(env, scim = kind == "scim")
        if (kind == "scim" && env.isEmpty()) badInput("Configure a dedicated SCIM token environment reference.")
        if (kind in cloudDirectoryKinds && env.isEmpty()) badInput("Configure the cloud directory application secret environment reference.")
        val config = json.createObjectNode()
        (old?.config as? ObjectNode)?.let(config::setAll)
        i.config?.let { patch ->
            if (!patch.isObject) badInput("Directory config must be an object.")
            for ((key, value) in patch.properties()) if (!value.isNull) config.set(key,value)
        }
        if (kind == "scim" && !config.isEmpty) badInput("Unsupported SCIM source setting.")
        return DirectorySource(id, kind, provider, i.authoritativeForDisable ?: old?.authoritative ?: false,
            i.enabled ?: old?.enabled ?: false, old?.version ?: 1, env, config, ratio, count,
            old?.providerVersion ?: Instant.EPOCH, name, interval,old?.observedGrants.orEmpty())
    }

    // Source edits already hold the operator singleton. One login authority must resolve each
    // external_subject in exactly one corporate namespace, even when two sources manage different roots.
    private fun checkCloudAuthority(s: DirectorySource, old: DirectorySource?, provider: LoginProvider) {
        val config = cloudDirectoryConfig(s.kind,s.config)
        if (provider.kind != "oidc") {
            val field = if (s.kind == "wecom") "corpId" else "appId"
            if (provider.kind != "oauth2" || provider.preset != s.kind || provider.config.path(field).asString("") != config.appId)
                badInput(validationMessage("field.directorySettings", field))
        }
        if (old != null && (old.kind != s.kind || cloudDirectoryConfig(old.kind,old.config).appId != config.appId))
            conflict("Register a new source and login provider for a different corporate identity namespace.")
        if (query.cloudAuthorityTaken(s, config.appId))
            conflict("This login provider is already bound to another corporate identity namespace.")
    }
}
