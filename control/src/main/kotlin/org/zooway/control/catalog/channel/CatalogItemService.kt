package org.zooway.control.catalog.channel

import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.CatalogParty
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.catalogId
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import org.zooway.control.http.validationMessage
import org.springframework.stereotype.Service

@Service
internal class CatalogItemService(
    private val revisions: CatalogRevisionManager,
    private val channels: CatalogChannelManager,
    private val repo: ModelCatalogRepo,
    private val listings: CatalogAdminQuery,
) {
    fun vendor(id: String, body: CatalogParty, createOnly: Boolean = false) = revisions.change {
        if (createOnly) listings.requireUnused("vendors", id)
        channels.vendor(id, body)
    }

    fun model(id: String, body: CatalogModel, createOnly: Boolean = false,
              expectedRevision: Long? = null, canEditReference: Boolean = false) = revisions.change(expectedRevision) {
        if (!canEditReference && body.purchaseReference?.isNull == false) forbidden()
        if (createOnly) listings.requireUnused("models", id)
        listings.requirePublishedSpecs(id, body)
        channels.model(id, body)
    }

    fun provider(id: String, body: CatalogParty, createOnly: Boolean = false, onlyIfUnconfigured: Boolean = false,
                 expectedRevision: Long? = null) = revisions.change(expectedRevision) {
        if (onlyIfUnconfigured) {
            if (createOnly || expectedRevision == null || body.managedApiKey == null || body != CatalogParty(managedApiKey = body.managedApiKey))
                badInput(validationMessage("400.catalog.initialCredential"))
            listings.requireUnconfigured(id)
        }
        if (createOnly) listings.requireUnused("providers", id)
        val change = channels.provider(id, body)
        val summary = change?.summary().orEmpty() + body.providerAuth?.let { mapOf("authMode" to it.mode()) }.orEmpty()
        repo.audit("catalog.provider_updated", "provider", catalogId(id), summary)
    }

    fun endpoint(id: String, body: CatalogEndpoint, createOnly: Boolean = false): Boolean = revisions.tryChange {
        if (createOnly) listings.requireUnused("endpoints", id)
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
