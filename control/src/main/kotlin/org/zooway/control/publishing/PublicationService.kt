package org.zooway.control.publishing

import org.zooway.control.catalog.CatalogPublication
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.catalogIdTaken
import org.zooway.control.catalog.catalogJson
import org.zooway.control.catalog.names
import org.zooway.control.catalog.profileJson
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.springframework.stereotype.Service
import java.util.UUID

@Service
internal class PublicationService(private val revisions: CatalogRevisionManager, private val repo: PublicationRepo,
                                  private val query: PublicationQuery) {
    fun save(id: String, body: CatalogPublication, createOnly: Boolean = false) = revisions.change {
        val key = catalogId(id)
        val old = repo.current(key)
        if (createOnly && old != null) catalogIdTaken()
        val model = body.modelId?.let { label(it, 256) } ?: old?.model ?: badInput("Missing modelId")
        val previous = repo.links(key)
        val links = body.endpoints?.map { link ->
            val endpoint = label(link.endpointId, 256)
            PublishedEndpoint(endpoint, link.publicQuote ?: previous[endpoint] ?: false)
        } ?: previous.map { (endpoint, quote) -> PublishedEndpoint(endpoint, quote) }
        val active = body.active ?: old?.active ?: true
        if (links.isEmpty() && active || links.distinctBy { it.endpointId }.size != links.size)
            badInput("An active publication needs endpoints and each endpoint may occur once")
        if (old == null || body.endpoints != null || body.apiEndpoints != null || body.modelId != null || body.active == true)
            query.validateRoutes(model, body.apiEndpoints ?: old?.routes.orEmpty(), links)
        repo.save(key, model, active, fields(model, active, body), body.active == true, links, body.endpoints != null || model != old?.model)
    }

    private fun fields(model: String, active: Boolean, body: CatalogPublication) = buildMap<String, Any?> {
        put("model_id", model)
        put("active", active)
        body.guestVisible?.let { put("guest_visible", it) }
        body.guestPriceMode?.uppercase()?.let {
            if (it !in setOf("NONE", "MIN", "AVG", "MAX")) badInput("Invalid guestPriceMode")
            put("guest_price_mode", it)
        }
        body.groupIds?.let {
            val groups = names(it, maxLength = 256)
            if (groups.isNotEmpty() && query.audienceCount(groups) != groups.size) badInput("Unknown audience group")
            put("group_ids", groups)
        }
        body.contractTags?.let { put("contract_tags", names(it, maxLength = 256)) }
        body.requestProfiles?.let { put("request_profiles", profileJson(it)) }
        body.apiEndpoints?.let { put("api_endpoints", catalogJson.writeValueAsString(it)) }
    }

    fun retire(id: String) {
        val key = catalogId(id)
        revisions.change { repo.retire(key) }
    }

    fun openBatch(team: UUID, model: String, endpoint: String, checkEligibility: () -> Unit) {
        revisions.tryChange {
            checkEligibility()
            repo.grant(team, model, endpoint)
        }
    }

    fun closeBatch(team: UUID, model: String, endpoint: String) {
        revisions.tryChange { repo.revoke(team, model, endpoint) }
    }
}
