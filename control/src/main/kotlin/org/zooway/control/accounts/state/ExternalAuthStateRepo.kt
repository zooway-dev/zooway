package org.zooway.control.accounts.state

import java.sql.Timestamp
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/** OIDC and OAuth2 share the same browser-bound, single-use authorization state. */
@Repository
internal class ExternalAuthStateRepo(private val db: JdbcTemplate) {
    fun issue(stateDigest: String, providerId: String, version: Instant, audience: String, browserDigest: String,
              challenge: AuthorizationChallenge) {
        db.update("""INSERT INTO external_auth_state(state_digest,provider_id,provider_version,audience,browser_digest,
            nonce,code_verifier,redirect_uri,invite_code) VALUES (?,?,?,?,?,?,?,?,?)""",
            stateDigest, providerId, Timestamp.from(version), audience, browserDigest,
            challenge.nonce, challenge.verifier, challenge.redirect, challenge.inviteCode)
    }

    // Callbacks may race across Controls or arrive just after UTC midnight. Only the winner gets a challenge.
    fun consume(stateDigest: String, providerId: String, version: Instant, audience: String, browserDigest: String): AuthorizationChallenge? =
        db.query("""UPDATE external_auth_state SET consumed=true,last_update_time=clock_timestamp()
            WHERE issued_day BETWEEN (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date-1 AND (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date
            AND state_digest=CAST(? AS char(64)) AND provider_id=? AND provider_version=? AND audience=? AND browser_digest=?
            AND NOT consumed AND NOT deleted AND expires_at>clock_timestamp() RETURNING nonce,code_verifier,redirect_uri,invite_code""",
            { r, _ -> AuthorizationChallenge(r.getString(1), r.getString(2), r.getString(3), r.getString(4)) },
            stateDigest, providerId, Timestamp.from(version), audience, browserDigest).singleOrNull()
}
