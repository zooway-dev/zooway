package org.zooway.control.catalog.channel

import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.CatalogParty
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.catalogId
import org.zooway.control.http.missing
import org.springframework.stereotype.Service

@Service
internal class CatalogItemService(
    private val revisions: CatalogRevisionManager,
    private val channels: CatalogChannelManager,
    private val repo: ModelCatalogRepo,
) {
    fun vendor(id: String, body: CatalogParty) = revisions.change { channels.vendor(id, body) }

    fun model(id: String, body: CatalogModel) = revisions.change { channels.model(id, body) }

    fun provider(id: String, body: CatalogParty) = revisions.change {
        val change = channels.provider(id, body)
        repo.audit("catalog.provider_updated", "provider", catalogId(id), change?.summary().orEmpty())
    }

    fun endpoint(id: String, body: CatalogEndpoint): Boolean = revisions.tryChange {
        var summary = emptyMap<String, String>()
        val saved = channels.endpoint(id, body) { summary = it.summary() }
        if (saved) repo.audit("catalog.endpoint_updated", "endpoint", catalogId(id), summary)
        saved
    }

    fun retire(kind: String, id: String) {
        if (kind !in setOf("vendors", "providers", "models", "endpoints")) missing()
        val target = catalogId(id)
        revisions.change {
            if (!repo.retire(kind, target)) missing()
            repo.audit("catalog.retired", kind, target)
        }
    }
}
