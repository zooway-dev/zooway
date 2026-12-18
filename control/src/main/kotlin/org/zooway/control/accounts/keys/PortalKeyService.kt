package org.zooway.control.accounts.keys

import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.auth.SessionQuery
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class PortalKeyService(
    private val manager: PortalKeyManager,
    private val keys: PortalKeyQuery,
    private val sessions: SessionQuery,
) {
    fun list(user: UUID, teamId: UUID?, scope: String) = keys.list(user, teamId, scope)

    // Resolve the session, owner and model grants inside the mutation's transaction.
    fun issue(owner: UUID, input: KeyRequest) = manager.issue(owner, input, keys::modelsGranted)

    fun playground(sessionDigest: String, team: UUID) =
        manager.playground(team, { sessions.lookup(WebAudience.PORTAL, sessionDigest).userId }, keys::playground)

    fun guardrails(owner: UUID, key: UUID, input: KeyGuardrails) =
        manager.guardrails(owner, key, input, { keys.team(key, owner) }, keys::modelsGranted)

    fun conversion(user: UUID, key: UUID, allowProtocolConversion: Boolean?) =
        manager.conversion(user, key, allowProtocolConversion)

    fun policy(owner: UUID, key: UUID, policy: KeyRetryPolicy) = manager.policy(owner, key, policy)

    fun revoke(owner: UUID, key: UUID) = manager.revoke(owner, key)
}
