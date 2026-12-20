package org.zooway.control.accounts.recovery

import org.zooway.control.http.validationMessage
import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.keys.UserKeyImpactQuery
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class UserLifecycleService(
    private val manager: UserLifecycleManager,
    private val profiles: UserProfileQuery,
    private val operators: OperatorQuery,
    private val impact: UserKeyImpactQuery,
) {
    class Profile(val displayName: String? = null, val externalId: String? = null, val email: String? = null, val phone: String? = null) {
        @JsonAnySetter
        fun unsupported(name: String, @Suppress("UNUSED_PARAMETER") value: tools.jackson.databind.JsonNode?) {
            badInput(validationMessage("field.profileField", name))
        }
    }
    class Status(val status: String, val reason: String? = null)

    fun detail(actor: OperatorIdentity, user: UUID): Map<String, Any?> =
        manager.detail(user) { profiles.authorizedProfile(actor, user) }

    fun keyImpact(actor: OperatorIdentity, user: UUID, team: UUID?) =
        manager.keyImpact(user, team) { impact.inspect(actor, user, team) }

    fun patch(actor: OperatorIdentity, user: UUID, input: Profile) {
        manager.change(user) {
            profiles.authorizedProfile(actor, user)
            val contacts = Contacts(input.email, input.phone)
            val fields = listOfNotNull(input.displayName?.let { "displayName" }, input.externalId?.let { "externalId" },
                input.email?.let { "email" }, input.phone?.let { "phone" })
            val display = optionalLabel(input.displayName, 120)
            val external = optionalLabel(input.externalId, 256)
            manager.patch(user, display, external, contacts.emailValue(), contacts.phoneValue(), fields)
        }
    }

    fun status(actor: OperatorIdentity, user: UUID, input: Status) {
        if (input.status != "active" && input.status != "disabled") badInput("Use active or disabled.")
        val reason = optionalLabel(input.reason, 500).orEmpty()
        manager.change(user) { old ->
            profiles.authorizedProfile(actor, user)
            manager.status(user, old, input.status, reason, operators::retainLocalSecurity)
        }
    }

    private fun optionalLabel(value: String?, max: Int): String? =
        value?.let { if (it.isEmpty()) "" else label(it, max) }
}
