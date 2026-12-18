package org.zooway.control.accounts.idp

import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
internal class IdentityBindingManager(private val providers: IdentityProviderRepo, private val accounts: AccountRepo) {
    /** Both writers protect approved admin bindings. A directory may provision users before portal SSO is opened. */
    @Transactional
    fun bindPortal(providerId: String, subject: String, username: String, user: UUID, directoryProvisioning: Boolean = false) {
        validateExternalIdentity(subject, username)
        providers.checkPortalSource(providerId, directoryProvisioning)
        if (!accounts.lockActiveForBinding(user)) badInput("An active portal user is required.")
        val linked = providers.linkedOperator(user)
        val old = providers.binding(providerId, subject)
        if (old != null && old.user != user) conflict("External subject already belongs to a different user.")
        if (old != null && (old.approved || old.username == username)) return
        if (linked) forbidden()
        bind(providerId,subject,username,user,false)
    }

    /** The security importer already holds the bootstrap and owner locks and has checked the source and approval. */
    fun bindAdmin(provider: String, subject: String, username: String, user: UUID) = bind(provider,subject,username,user,true)

    private fun bind(provider: String, subject: String, username: String, user: UUID, admin: Boolean) {
        val changed = providers.bind(provider, subject, username, user, admin)
        if (changed == 0 && providers.binding(provider, subject)?.user != user)
            conflict("External subject already belongs to a different user.")
    }
}
