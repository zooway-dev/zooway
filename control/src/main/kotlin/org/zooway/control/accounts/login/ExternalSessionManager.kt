package org.zooway.control.accounts.login

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityProviderRepo
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.http.forbidden
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

private val SOURCE_UNAVAILABLE: String get() = uiText("auth.sourceUnavailable")
internal val BINDING_UNAVAILABLE: String get() = uiText("auth.binding")

internal data class PortalRegistration(val id: UUID, val name: String, val email: String, val display: String)

@Service
internal class ExternalSessionManager(
    private val tx: TransactionTemplate,
    private val providers: IdentityProviderRepo,
    private val accounts: AccountRepo,
    private val operators: OperatorAccountRepo
) {
    fun <T : Any> issue(provider: LoginProvider, audience: String, principal: ExternalPrincipal,
                        issue: (LoginProvider, (PortalRegistration) -> Boolean) -> T): T =
        checkNotNull(tx.execute { status ->
            val source = providers.lockProvider(provider.id) ?: forbidden(SOURCE_UNAVAILABLE)
            if (source.version != provider.version || !source.allows(audience)) forbidden(SOURCE_UNAVAILABLE)
            issue(source) { user ->
                // Competing callbacks may provision different profiles for one external subject.
                // Undo only the provisional user if the subject's unique index elected another owner.
                val save = status.createSavepoint()
                val bound = accounts.createExternal(user.id, user.name, user.email, user.display) &&
                    providers.claim(source.id, principal.subject, principal.username, user.id)
                if (!bound) status.rollbackToSavepoint(save)
                status.releaseSavepoint(save)
                bound
            }
        })

    fun lockOwner(user: UUID, provider: String, subject: String): Pair<String, Boolean> {
        // Keep the user -> binding order used by imports. Disable takes this same user FOR UPDATE,
        // so either it revokes the committed session or the callback sees the disabled account.
        val (login, status) = accounts.lockExternalProfile(user) ?: forbidden(BINDING_UNAVAILABLE)
        val approved = providers.lockApproval(provider, subject, user) ?: forbidden(BINDING_UNAVAILABLE)
        // A concurrent unbind must not disclose the former owner's status to this subject.
        if (status != "active") forbidden(uiText("auth.accountDisabled"))
        return login to approved
    }

    fun lockOperator(user: UUID): OperatorIdentity = operators.lockExternalOperator(user)
}
