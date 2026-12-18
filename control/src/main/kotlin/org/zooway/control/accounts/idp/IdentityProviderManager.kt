package org.zooway.control.accounts.idp

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.http.missing
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
internal class IdentityProviderManager(
    private val system: OperatorSystemRepo,
    private val providers: IdentityProviderRepo,
    private val audit: OperatorAuditRepo
) {
    // The actor may lose security privileges while waiting for the operator lock.
    // Recheck after acquiring it and before reading or changing the provider row.
    @Transactional
    fun register(actor: OperatorIdentity, id: String, change: (Map<String, Any?>?) -> Unit) {
        providerId(id)
        system.lockChanges()
        change(providers.lockProviderMetadata(actor, id))
        audit.auditChange("identity_provider.registered", "identity_provider", id)
    }

    @Transactional
    fun configure(actor: OperatorIdentity, id: String, change: (LoginProvider) -> Unit) {
        system.lockChanges()
        change(providers.lockConfiguration(actor, id) ?: missing())
        audit.auditChange("identity_provider.configured", "identity_provider", id)
    }
}
