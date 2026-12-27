package org.zooway.common.access

import org.zooway.common.delegation.TrialTarget
import java.time.Instant
import java.util.UUID

enum class WebAudience(val prefix: String) { PORTAL("lgs_"), ADMIN("lgo_") }

/** Private Control/Gateway contract. Only the SHA-256 digest travels in the projection. */
@JvmRecord
data class WebSession(val audience: WebAudience, val digest: String, val userId: UUID, val expiresAt: Instant,
                      val login: String = "", val operatorEpoch: Long = 0, val permissions: Set<String> = emptySet()) {
    companion object {
        const val HEADER = "X-Gateway-Web-Session"
        const val PLAYGROUND = "/internal/accounts/teams/{team}/playground"
        const val LOOKUP = "/internal/accounts/web-sessions"
        const val OPERATOR_GRANTS = "/internal/accounts/operator-grants"
        const val DENIAL = "/internal/accounts/operator-denials"
    }
}

/** Private Control response for a single loopback call. Only the model credential digest leaves Control. */
class ModelKeyIdentity(val userId: UUID, val teamId: UUID, val keyId: UUID, val digest: String)

/** Kept between Control and Gateway. The diagnostic identity is never sent to the browser or supplier. */
class TrialAuthorization(val identity: ModelKeyIdentity, val target: TrialTarget, val authorizedAt: Instant)

data class WebSessionLookup(val audience: WebAudience, val digest: String)
data class OperatorGrantLookup(val userId: UUID, val epoch: Long)
data class OperatorDenial(val userId: UUID, val login: String, val method: String, val path: String, val sourceIp: String = "")
