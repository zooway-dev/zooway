package org.zooway.control.accounts.portal

import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class AccountProfileService(private val manager: AccountProfileManager, private val profiles: AccountProfileQuery) {
    fun me(sessionDigest: String) = profiles.me(sessionDigest)

    fun visibility(user: UUID, visible: Boolean?) =
        manager.visibility(user, visible ?: badInput("Missing visibility"))

    fun teamConversion(user: UUID, team: UUID, allowProtocolConversion: Boolean?) =
        manager.teamConversion(user, team, allowProtocolConversion ?: badInput("Missing allowProtocolConversion"))
}
