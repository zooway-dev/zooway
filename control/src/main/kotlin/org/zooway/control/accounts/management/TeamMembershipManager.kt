package org.zooway.control.accounts.management

import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.stereotype.Component

internal fun directorySourceKey(id: String): String = "dir:" + credentialDigest(id)

internal fun isDirectorySourceKey(value: String): Boolean = value.length == 68 && value.startsWith("dir:") &&
    value.asSequence().drop(4).all { it in '0'..'9' || it in 'a'..'f' }

internal data class MembershipRemoval(val changed: Boolean, val lostAccess: Boolean = false, val revokedKeys: Int = 0)

/** Called inside the membership transaction. User SHARE excludes disable; the member row then
 * serializes source changes across Control replicas and conflicts with key issuance's FOR SHARE.
 * A missing row is created as a tombstone so two initial grants also use the same row lock. */
@Component
internal class TeamMembershipManager(
    private val teams: TeamRepo,
    private val accounts: AccountRepo,
    private val keys: PortalKeyRepo,
) {
    data class Grant(val changed: Boolean, val admin: Boolean)

    fun changeSource(team: UUID, user: UUID, source: String, withdraw: Boolean): Boolean =
        if (withdraw) remove(team, user, source).changed else grant(team, user, source).changed

    fun grant(team: UUID, user: UUID, source: String, role: Boolean? = null): Grant {
        if (!accounts.lockMemberOwner(team, user, adding = true)) missing()
        teams.ensureMemberRow(user, team)
        val current = teams.lockMember(user, team) ?: missing()
        if (!current.deleted && !current.portal) conflict("A diagnostic-only membership cannot grant portal access")
        if (current.visible) teams.adoptLegacy(user, team)
        // Editing the role of an externally assigned member does not give it permanent manual ownership.
        val addSource = source != "manual" || role == null || !current.visible
        val changed = addSource && teams.grantSource(user, team, source)
        val admin = role ?: (current.visible && current.admin)
        if (!current.visible || current.admin != admin) teams.restoreMember(user, team, admin)
        return Grant(changed, admin)
    }

    fun remove(team: UUID, user: UUID, source: String): MembershipRemoval {
        if (!accounts.lockMemberOwner(team, user, adding = false)) {
            if (source != "manual") missing()
            return MembershipRemoval(false)
        }
        val current = teams.lockMember(user, team) ?: return MembershipRemoval(false)
        if (!current.visible) return MembershipRemoval(false)
        teams.adoptLegacy(user, team)
        when (teams.withdrawSource(user, team, source)) {
            TeamRepo.Withdrawal.UNCHANGED -> return MembershipRemoval(false)
            TeamRepo.Withdrawal.OTHER_SOURCES -> return MembershipRemoval(true)
            TeamRepo.Withdrawal.LAST_SOURCE -> teams.endPortalMembership(user, team)
        }
        val revoked = keys.revokeTeamKeys(user, team)
        accounts.revokeTeamAffinity(user, team)
        return MembershipRemoval(true, lostAccess = true, revokedKeys = revoked)
    }
}
