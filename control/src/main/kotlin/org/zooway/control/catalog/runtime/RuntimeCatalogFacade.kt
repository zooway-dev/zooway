package org.zooway.control.catalog.runtime

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.catalog.channel.CatalogCredentialService
import org.zooway.control.catalog.channel.EndpointDiagnosticService
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class RuntimeCatalogFacade(
    private val query: RuntimeCatalogQuery,
    private val credentials: CatalogCredentialService,
    private val diagnostics: EndpointDiagnosticService,
) {
    val credentialProblem: String? get() = credentials.problem

    @EventListener(ApplicationReadyEvent::class)
    fun checkCredentialKeys() {
        try {
            snapshot { true }
        } catch (invalid: ResponseStatusException) {
            if (invalid.statusCode != HttpStatus.SERVICE_UNAVAILABLE) throw invalid
            LoggerFactory.getLogger(javaClass).warn("Catalog credentials unavailable on this Control: {}", invalid.reason)
        }
    }

    fun validation(revision: Long, checks: List<RuntimeCatalog.EndpointCheck>) = diagnostics.validation(revision, checks)

    fun snapshot(matches: (Long) -> Boolean): Pair<Long, RuntimeCatalog?> = query.consistent {
        val revision = revision()
        val checks = credentials.verifiedChecks(revision)
        revision to if (matches(revision)) null else snapshot(revision, checks)
    }
}
