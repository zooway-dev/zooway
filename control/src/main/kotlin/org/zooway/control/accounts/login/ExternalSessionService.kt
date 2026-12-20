package org.zooway.control.accounts.login

import org.zooway.common.i18n.uiText
import org.zooway.common.access.WebAudience
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.auth.SessionManager
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.management.TeamMembershipManager
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.http.label
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.referral.ReferralRepo
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

private val ADMIN_APPROVAL_REQUIRED: String get() = uiText("auth.adminApproval")
private val DEFAULT_TEAM_UNAVAILABLE: String get() = uiText("auth.defaultTeam")

@Service
internal class ExternalSessionService(
    private val manager: ExternalSessionManager,
    private val accounts: SessionManager,
    private val providers: IdentityProviderQuery,
    private val personals: PersonalSignupManager,
    private val referrals: ReferralRepo,
    private val teams: TeamRepo,
    private val memberships: TeamMembershipManager
) {
    private data class Owner(val id: UUID, val created: Boolean = false)

    /** The caller has finished the IdP/LDAP network exchange before entering the transaction. */
    fun issue(provider: LoginProvider, audience: String, principal: ExternalPrincipal, request: HttpServletRequest): Map<String,Any?> {
        if (audience != "portal" && audience != "admin") badInput("Unsupported login audience")
        providers.validateIdentity(principal.subject,principal.username)
        accounts.expireSessions(if (audience == "portal") WebAudience.PORTAL else WebAudience.ADMIN)
        return manager.issue(provider, audience, principal) { source, claim ->
            val known = providers.owner(source.id, principal.subject)
            val user = when {
                known != null -> Owner(known)
                audience == "portal" && source.jitProvision -> createPortal(source, principal, claim)
                audience == "admin" -> forbidden(ADMIN_APPROVAL_REQUIRED)
                else -> forbidden(uiText("auth.unlinked"))
            }
            val (login, binding) = manager.lockOwner(user.id, source.id, principal.subject)
            when (audience) {
                "portal" -> mapOf("sessionToken" to accounts.issuePortal(user.id,login,null,source.id,request,user.created))
                else -> {
                    if (!binding) forbidden(ADMIN_APPROVAL_REQUIRED)
                    adminSession(user.id,source.id,request)
                }
            }
        }
    }

    private fun adminSession(user: UUID, provider: String, request: HttpServletRequest): Map<String,Any> {
        val operator = manager.lockOperator(user)
        val token = accounts.issueOperator(user,operator.login,operator.epoch,provider,request)
        return operator.sessionDetails() + mapOf("sessionToken" to token,"passwordChangeRequired" to false)
    }

    private fun createPortal(source: LoginProvider, principal: ExternalPrincipal, claim: (PortalRegistration) -> Boolean): Owner {
        val email = Contacts(principal.email).emailValue().orEmpty()
        val id = UuidV7.create()
        val hint = principal.username.ifBlank { email }
        val name = if (hint.isEmpty()) "sso-$id" else label(hint.lowercase(),254)
        val display = if (principal.displayName.isBlank()) "" else label(principal.displayName,120)
        val bound = claim(PortalRegistration(id, name, email, display))
        if (!bound) providers.owner(source.id, principal.subject)?.let { return Owner(it) }
        // A simultaneous unbind can release the partial unique index while our INSERT waits. Check its
        // committed tombstone after the unique claim; only explicit administrative rebinding restores access.
        if (providers.revoked(source.id, principal.subject)) forbidden(BINDING_UNAVAILABLE)
        if (!bound) throw ControlProblem(HttpStatus.CONFLICT,
            "EXTERNAL_IDENTITY_CONFLICT","providerId",uiText("auth.bindingConflict"))
        if (source.defaultTeamId.isNotEmpty()) {
            grantDefaultTeam(source,id)
            if (source.social) referrals.bindNew(id,principal.inviteCode)
        } else if (source.social) {
            personals.create(id,name,principal.inviteCode)
        }
        return Owner(id,true)
    }

    private fun grantDefaultTeam(source: LoginProvider, user: UUID) {
        val team = UUID.fromString(source.defaultTeamId)
        if (source.id == "manual") forbidden(DEFAULT_TEAM_UNAVAILABLE)
        if (!teams.externalDefaultTeamAvailable(team)) forbidden(DEFAULT_TEAM_UNAVAILABLE)
        memberships.grant(team,user,source.id)
    }
}
