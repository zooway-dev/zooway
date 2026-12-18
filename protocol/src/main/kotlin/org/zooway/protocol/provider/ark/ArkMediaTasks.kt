package org.zooway.protocol.provider.ark

import org.zooway.common.media.validMediaId
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.lifecycle.TaskCreationWindow
import org.zooway.protocol.media.ListedTask
import org.zooway.protocol.media.MediaTaskList
import org.zooway.protocol.media.MediaTaskPage
import java.net.URI
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal object ArkMediaTasks : MediaTaskList {
    override val path = "/api/v3/contents/generations/tasks"
    override val canDelete = true
    override fun supports(endpoint: UpstreamEndpoint) = endpoint.providerId == ArkSettings.PROVIDER

    override fun page(base: UriComponentsBuilder, model: String, window: TaskCreationWindow, page: Int,
                      expectedRequestId: String?, fetch: (URI) -> Mono<ObjectNode>): Mono<MediaTaskPage> {
        val uri = base.queryParam("filter.model", "{model}").queryParam("page_num", page)
            .queryParam("page_size", MediaTaskPage.SIZE).encode().buildAndExpand(model).toUri()
        return fetch(uri).map { reply ->
            val rows = reply.path("items")
            val total = reply.path("total")
            require(rows.isArray && total.isIntegralNumber && total.canConvertToLong() && total.longValue() >= 0)
            val candidates = rows.mapNotNull { row ->
                val created = row.path("created_at")
                if (!created.isIntegralNumber || !created.canConvertToLong() || !window.includesSeconds(created.longValue())) return@mapNotNull null
                val id = row.path("id").asString("")
                require(validMediaId(id))
                // safety_identifier identifies an end user and may be identical across many creations.
                ListedTask(id, null)
            }
            MediaTaskPage(candidates, page.toLong() * MediaTaskPage.SIZE < total.longValue())
        }
    }
}
