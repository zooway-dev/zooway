package org.zooway.control.catalog.channel

import org.zooway.common.credentials.CredentialKeyring
import org.zooway.common.credentials.SealedCredential
import org.zooway.control.catalog.ModelCatalogRepo
import java.util.concurrent.atomic.AtomicReference
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class ManagedKeyChange(
    val envelope: SealedCredential?, val action: String, val mask: String, val fingerprint: String,
) {
    val columns get() = mapOf("credential_version" to envelope?.version().orEmpty(),
        "credential_ciphertext" to envelope?.ciphertext().orEmpty(), "credential_mask" to if (envelope == null) "" else mask,
        "credential_fingerprint" to if (envelope == null) "" else fingerprint)

    fun summary() = mapOf("action" to action, "mask" to mask, "fingerprint" to fingerprint)
}

internal class CatalogCredentialService(private val repo: ModelCatalogRepo, private val keys: CredentialKeyring) {
    private class Checked(val revision: Long, val checks: Map<String, String>, val problem: String?)
    private val checked = AtomicReference<Checked?>()

    val problem: String? get() = checked.get()?.problem

    /** A replica checks every referenced version, even for a conditional GET that would return 304. */
    fun verifiedChecks(revision: Long): Map<String, String> {
        val result = checked.get()?.takeIf { it.revision == revision } ?: inspect(revision)
        result.problem?.let { throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, it) }
        return result.checks
    }

    private fun inspect(revision: Long): Checked {
        val checks = repo.requiredKeyChecks()
        val failure = try {
            checks.forEach { (version, check) -> keys.verify(version, check) }
            null
        } catch (invalid: IllegalArgumentException) {
            invalid.message ?: "Check ZOOWAY_CREDENTIAL_KEY on this Control"
        }
        val result = Checked(revision, checks, failure)
        // An older repeatable-read snapshot may finish after a newer revision. Keep readiness on the newer result.
        checked.updateAndGet { previous -> if (previous != null && previous.revision > revision) previous else result }
        return result
    }
}
