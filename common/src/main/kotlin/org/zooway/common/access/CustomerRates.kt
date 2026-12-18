package org.zooway.common.access

import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Each 10-second window is issued once per Gateway boot. -1 is unlimited, zero is no share. */
object CustomerRates {
    const val WINDOW_MS = 10_000L
    const val PRIVATE_TOKEN_PATH = "/internal/customer-rates/realtime"
    const val TURN_RECEIPT = "X-Realtime-Rate-Receipt"
    fun team(team: UUID) = "team/$team"
    fun member(team: UUID, user: UUID) = "member/$team/$user"
    fun key(key: UUID) = "key/$key"

    data class Limits(val rpm: Long = -1, val tpm: Long = -1)
    data class Bound(val input: Long = -1, val output: Long = -1, val video: Long = -1)
    data class Snapshot(val bucket: Long, val nowMs: Long, val quotas: Map<String,Limits>, val bounds: Map<String,Bound>,
                        val realtimeCallbackAvailable: Boolean = true)
    data class Heartbeat(val boot: UUID, val callbackUrl: String, val listenerPort: Int = 0, val tls: Boolean = false)
    data class Turn(val boot: UUID, val session: String, val attempt: String, val first: Int, val last: Int) {
        fun authorization(secret: String) = "Bearer " + proof(secret, "authorize")
        fun receipt(secret: String) = proof(secret, "accepted")

        // The registered address only receives a credential for this exact turn on this Gateway boot.
        private fun proof(secret: String, purpose: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val message = "customer-rates/v1/$purpose/$boot/${session.length}:$session/${attempt.length}:$attempt/$first/$last"
            return HexFormat.of().formatHex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
        }
    }

    fun proofMatches(expected: String, received: String?) = received != null && received.length == expected.length &&
        MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), received.toByteArray(Charsets.UTF_8))
}
