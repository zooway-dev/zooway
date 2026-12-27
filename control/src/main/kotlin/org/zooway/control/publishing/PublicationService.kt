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
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.label
import org.zooway.control.http.validationMessage
import org.zooway.common.i18n.uiText
import org.springframework.stereotype.Service
import java.util.UUID

@Service
internal class PublicationService(private val revisions: CatalogRevisionManager, private val repo: PublicationRepo,
                                  private val query: PublicationQuery) {
    private data class Draft(val key: String, val model: String, val active: Boolean, val mixed: Boolean,
                             val routes: PublicationRoutes, val fields: Map<String, Any?>, val replaceLinks: Boolean,
                             val wasOpen: Boolean, val confirmMixed: Boolean, val display: Map<String, Any?>)

    fun preview(id: String, body: CatalogPublication, canManageScope: Boolean): Map<String, Any> = query.snapshot {
        val draft = prepare(id, body, false, canManageScope, preview = true)
        val candidates = draft.routes.links.map { link ->
            mapOf("endpointId" to link.endpointId, "modelId" to link.modelId, "publicQuote" to link.publicQuote,
                "providerId" to draft.routes.providers.getValue(link.endpointId))
        }
        mapOf("catalogRevision" to query.revision(), "modelId" to draft.model, "allowMixedModels" to draft.mixed,
            "endpoints" to candidates, "mixedRoutes" to draft.routes.mixedRoutes)
    }

    fun save(id: String, body: CatalogPublication, createOnly: Boolean = false, expectedRevision: Long? = null,
             canManageScope: Boolean = false) = revisions.change(expectedRevision) {
        val draft = prepare(id, body, createOnly, canManageScope, preview = false)
        if (draft.confirmMixed && (expectedRevision == null || body.allowMixedModels != true))
            conflict(uiText("catalog.mixedConfirm"))
        repo.save(draft.key, draft.model, draft.active, draft.fields, body.active == true, draft.routes.links,
            draft.replaceLinks, draft.wasOpen, draft.display)
    }

    private fun prepare(id: String, body: CatalogPublication, createOnly: Boolean, canManageScope: Boolean, preview: Boolean): Draft {
        val key = catalogId(id)
        val old = repo.current(key)
        if (createOnly && old != null) catalogIdTaken()
        val wasOpen = old?.openToAllTeams == true
        val open = body.openToAllTeams ?: wasOpen
        // Changing an already-open audience can also widen access.
        if (!canManageScope) {
            if (open != wasOpen) forbidden()
            if (wasOpen && (body.groupIds?.let { it != old.groups } == true ||
                    body.contractTags?.let { it != old.tags } == true)) forbidden()
        }
        val model = body.modelId?.let { label(it, 256) } ?: old?.model ?: badInput("Missing modelId")
        val previous = repo.links(key)
        val quotes = previous.associate { it.endpointId to it.publicQuote }
        val links = body.endpoints?.map { link ->
            val endpoint = label(link.endpointId, 256)
            link.copy(endpointId = endpoint, publicQuote = link.publicQuote ?: quotes[endpoint] ?: false)
        } ?: previous
        val active = body.active ?: old?.active ?: true
        if (links.isEmpty() && active || links.distinctBy { it.endpointId }.size != links.size)
            badInput("An active publication needs endpoints and each endpoint may occur once")
        val mixed = body.allowMixedModels ?: old?.allowMixedModels ?: false
        val routes = body.apiEndpoints ?: old?.routes.orEmpty()
        val replaceLinks = body.endpoints != null || model != old?.model
        val check = preview || replaceLinks || body.apiEndpoints != null || body.active == true || body.allowMixedModels != null
        val checked = if (check) query.validateRoutes(model, routes, links, mixed, old?.takeIf { active && it.active }, previous)
            else PublicationRoutes(links)
        val confirm = checked.mixedRoutes.isNotEmpty() && (old == null || !old.allowMixedModels || old.model != model ||
            routes != old.routes || active && !old.active || links.map { it.endpointId } != previous.map { it.endpointId })
        return Draft(key, model, active, mixed, checked, fields(model, active, body, open, mixed), replaceLinks, wasOpen,
            confirm, displayPatch(body))
    }

    // Absence preserves a setting, null in this internal patch removes it, and an empty value hides it.
    private fun displayPatch(body: CatalogPublication) = buildMap<String, Any?> {
        if (body.inheritBadges == true) put("badges", null)
        if (body.inheritLifecycle == true) put("lifecycle", null)
        body.badges?.let { badges ->
            if (body.inheritBadges == true || badges.size > 3 || badges.distinct().size != badges.size ||
                badges.any { it != "recommended" && it != "hot" && it != "new" })
                badInput(validationMessage("400.catalog.badges"))
            put("badges", badges)
        }
        body.lifecycle?.let { value ->
            if (body.inheritLifecycle == true || value !in setOf("", "active", "preview", "deprecated"))
                badInput(validationMessage("400.catalog.lifecycle"))
            put("lifecycle", value)
        }
    }

    private fun fields(model: String, active: Boolean, body: CatalogPublication, open: Boolean, mixed: Boolean) = buildMap<String, Any?> {
        put("model_id", model)
        put("allow_mixed_models", mixed)
        put("active", active)
        put("open_to_all_teams", open)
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
