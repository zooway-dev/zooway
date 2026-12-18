package org.zooway.protocol.provider.bailian

import org.zooway.common.media.validMediaId
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.lifecycle.TaskCreationWindow
import org.zooway.protocol.media.ListedTask
import org.zooway.protocol.media.MediaTaskList
import org.zooway.protocol.media.MediaTaskPage
import java.net.URI
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal object BailianMediaTasks : MediaTaskList {
    override val path = "/api/v1/tasks"
    override val createHeader = DASHSCOPE_ASYNC_HEADER to "enable"
    override val tracesRequestIds = true
    override fun supports(endpoint: UpstreamEndpoint) = endpoint.isBailian

    private val beijingTime = DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withZone(ZoneId.of("Asia/Shanghai"))

    override fun page(base: UriComponentsBuilder, model: String, window: TaskCreationWindow, page: Int,
                      expectedRequestId: String?, fetch: (URI) -> Mono<ObjectNode>): Mono<MediaTaskPage> {
        val uri = base.queryParam("model_name", "{model}").queryParam("start_time", beijingTime.format(window.from))
            .queryParam("end_time", beijingTime.format(window.until)).queryParam("page_no", page)
            .queryParam("page_size", MediaTaskPage.SIZE).encode().buildAndExpand(model).toUri()
        return fetch(uri).map { reply ->
            val rows = reply.path("data")
            val current = reply.path("page_no")
            val pages = reply.path("total_page")
            require(rows.isArray && current.isIntegralNumber && current.asInt() == page && pages.isIntegralNumber &&
                pages.canConvertToInt() && (pages.intValue() >= page || (page == 1 && pages.intValue() == 0 && rows.isEmpty)))
            require(page >= pages.intValue() || !rows.isEmpty)
            val candidates = rows.mapNotNull { row ->
                if (row.path("model_name").asString("") != model) return@mapNotNull null
                val requestId = row.get("request_id")?.takeIf { it.isString }?.stringValue()
                val created = row.path("gmt_create")
                if (!created.isIntegralNumber || !created.canConvertToLong()) {
                    require(requestId == null || requestId != expectedRequestId) { "Missing creation time on a matching task" }
                    return@mapNotNull null
                }
                if (!window.includesMillis(created.longValue())) return@mapNotNull null
                val id = row.path("task_id")
                require(id.isString && validMediaId(id.stringValue()))
                ListedTask(id.stringValue(), requestId)
            }
            MediaTaskPage(candidates, page < pages.intValue())
        }
    }
}
