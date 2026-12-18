package org.zooway.control.directory.sync

import org.zooway.control.accounts.idp.IdentityProviderRepo
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.state.OperatorSystemRepo
import org.zooway.control.directory.DirectoryLease
import org.zooway.control.directory.DirectoryRunKey
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.store.DirectorySourceRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

internal fun DirectorySource.verifyAuthority(provider: LoginProvider?) {
    if (provider == null || !provider.enabled || provider.version != providerVersion)
        conflict("The identity provider changed or is disabled. Start a new directory run.")
}

/** All changes take the source first. A full pull holds only its lease across network calls.
 * Applying a snapshot and SCIM writes also serialize with operator edits before locking the provider. */
@Service
internal class DirectorySourceManager(
    private val tx: TransactionTemplate,
    private val sources: DirectorySourceRepo,
    private val operators: OperatorSystemRepo,
    private val providers: IdentityProviderRepo,
) {
    private val preview = TransactionTemplate(requireNotNull(tx.transactionManager)).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    @Transactional
    fun edit(id: String, save: (DirectorySource?) -> Unit) {
        if (id.length !in 1..128 || id == "." || id == ".." || id.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "-_." })
            badInput("Invalid directory source ID.")
        val old = sources.locked(id)
        operators.lockChanges()
        save(old)
    }

    fun claim(id: String, owner: String, begin: (DirectorySource) -> DirectoryRunKey): DirectoryLease =
        requireNotNull(tx.execute {
            val source = sources.locked(id) ?: missing()
            val key = begin(source)
            DirectoryLease(source, key, owner, sources.claim(id, owner, key.id))
        })

    fun preview(plan: () -> DirectoryDiff): DirectoryDiff? = preview.execute { plan() }

    fun publish(run: DirectoryLease, dryRun: Boolean, write: () -> Unit) = tx.executeWithoutResult {
        sources.renew(run)
        // A preview publishes only its audit and digest. It needs the provider version, but no operator lock.
        if (!dryRun) operators.lockChanges()
        run.source.verifyAuthority(providers.lockProvider(run.source.providerId))
        write()
        sources.release(run)
    }

    fun cleanup(run: DirectoryLease, failed: () -> Unit) = tx.executeWithoutResult {
        // Keep the source before the run/audit rows even when a replacement worker already owns the lease.
        sources.locked(run.source.id)
        failed()
        sources.release(run)
    }

    fun <T> scim(expected: DirectorySource, mutation: () -> T, failed: (Exception) -> Unit): T {
        try {
            return tx.execute {
                val source = sources.locked(expected.id)
                if (source == null || !source.enabled || source.kind != "scim" || source.version != expected.version ||
                    source.providerVersion != expected.providerVersion) conflict("The SCIM source changed. Authenticate again.")
                operators.lockChanges()
                source.verifyAuthority(providers.lockProvider(source.providerId))
                mutation()
            } ?: error("SCIM mutation returned no result")
        } catch (failure: Exception) {
            // Only after rollback can a separate transaction record a completed failure without leaving a running row.
            tx.executeWithoutResult { failed(failure) }
            throw failure
        }
    }
}
