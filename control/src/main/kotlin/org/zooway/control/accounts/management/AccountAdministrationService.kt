package org.zooway.control.accounts.management

import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.state.OperatorSystemQuery
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class AccountAdministrationService(
    private val passwords: PasswordHashClient,
    private val manager: AccountAdministrationManager,
    private val memberships: TeamMembershipManager,
    private val teamQuery: TeamAdminQuery,
    private val system: OperatorSystemQuery,
) {
    class NewUser(val login: String, val password: String, val email: String? = null, val phone: String? = null)

    data class NewTeam(val name: String, val billingMode: String? = null, val currency: String? = null,
                       val creditLimit: java.math.BigDecimal? = null, val expiresAt: Instant? = null, val neverExpires: Boolean? = null)

    data class TeamExpiry(val expiresAt: Instant? = null, val neverExpires: Boolean? = null) {
        fun validate() {
            if (expiresAt == null) return
            if (neverExpires == true) badInput(uiText("team.expiryChoice"))
            if (expiresAt < Instant.parse("0001-01-01T00:00:00Z") || expiresAt > Instant.parse("9999-12-31T23:59:59.999999Z"))
                badInput(uiText("team.expiryYear"))
        }
    }

    data class CreatedTeam(val id: UUID, val billingMode: String)

    data class Models(val models: Set<String>)

    data class MemberRole(val teamAdmin: Boolean?)

    data class KeyOptions(val page: Int = 1, val size: Int = 50, val q: String? = null)

    fun createUser(user: NewUser): Map<String, UUID> {
        val id = UuidV7.create()
        val contacts = Contacts(user.email, user.phone)
        manager.createUser(id, user.login, passwords.hashPassword(user.password), contacts)
        return mapOf("id" to id)
    }

    fun users(): List<Map<String, Any?>> = teamQuery.users()

    fun usersPage(page: Int, size: Int, q: String? = null, availableForTeam: UUID? = null): Map<String, Any> =
        teamQuery.usersPage(page, size, q, availableForTeam)

    fun createTeam(team: NewTeam, mayGrantCredit: Boolean): CreatedTeam {
        val mode = team.billingMode ?: "PREPAID"
        if (mode == "POSTPAID" && !mayGrantCredit) forbidden()
        TeamExpiry(team.expiresAt, team.neverExpires).validate()
        val id = UuidV7.create()
        manager.createTeam(id, team.name, mode, team.currency, team.creditLimit, team.expiresAt)
        return CreatedTeam(id, mode)
    }

    fun updateTeam(id: UUID, change: TeamExpiry) {
        change.validate()
        manager.updateTeam(id, change.expiresAt, change.neverExpires == true) { requested ->
            if (!requested && !teamQuery.exists(id)) missing()
            if (requested && system.usesDiagnosticTeam(id, id)) forbidden(uiText("team.diagnosticExpiry"))
        }
    }

    fun teams(): List<Map<String, Any?>> = teamQuery.teams()

    fun teamsPage(page: Int, size: Int, q: String? = null): Map<String, Any> = teamQuery.page(page, size, q)

    fun team(team: UUID): Map<String, Any?> = teamQuery.team(team)

    fun keyOptions(team: UUID, options: KeyOptions): Map<String, Any> =
        teamQuery.keyOptions(team, options.page, options.size, options.q)

    fun addMember(team: UUID, user: UUID, role: MemberRole? = null) {
        val teamAdmin = role?.let { it.teamAdmin ?: badInput("Missing teamAdmin") }
        manager.addMember(team, user, teamAdmin) { memberships.grant(team, user, "manual", teamAdmin).admin }
    }

    fun removeMember(team: UUID, user: UUID) {
        manager.removeMember(team, user) { memberships.remove(team, user, "manual") }
    }

    fun importMember(team: UUID, user: UUID, sourceId: String, remove: Boolean): Boolean =
        manager.importMember(sourceId) { memberships.changeSource(team, user, sourceId, remove) }

    fun models(team: UUID, grant: Models) = manager.models(team, grant.models)
}
