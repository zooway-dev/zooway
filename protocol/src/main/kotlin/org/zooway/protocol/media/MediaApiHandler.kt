package org.zooway.protocol.media

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.observability.RuntimeEvent
import java.util.EnumMap
import tools.jackson.databind.node.ObjectNode

/** One wire format per API. Only protocol-specific work belongs here, not dispatch or receipt ownership. */
internal interface MediaApiHandler {
    val api: MediaApi
    val createPath: String
    val tasks: MediaTaskList? get() = null
    val taskFields: MediaTaskFields get() = OutputTaskFields

    fun validateInput(request: ObjectNode, model: String)
    fun preparePrepaid(body: ObjectNode, model: String, limits: MediaPrepaidLimits)
    fun probe(plan: MediaProbe): String? = null

    fun inputVideo(payload: ObjectNode?, submission: MediaSubmission?): Boolean? = null
    fun webSearch(payload: ObjectNode?, submission: MediaSubmission?): Boolean? = null
    fun recordFacts(event: RuntimeEvent, result: ObjectNode?, inputVideo: Boolean?, webSearch: Boolean?) {}
    fun usage(request: ObjectNode?, result: ObjectNode?, inputVideo: Boolean?): ObjectNode?
    fun resultCount(result: ObjectNode): Int?
    fun hasExpectedCount(request: ObjectNode?, model: String, result: ObjectNode, count: Int?): Boolean = true
}

/** No upstream call is made while determining the smallest safe sample and its billable units. */
internal class MediaProbe(val model: String, val limits: MediaPrepaidLimits?, val body: ObjectNode,
                          val estimate: ObjectNode, val usage: ObjectNode, val language: UiLanguage = UiLanguage.ZH_CN) {
    // This is the fixed upstream test input. Localizing it would change the request and estimate.
    val prompt get() = "蓝色背景上一颗缓慢旋转的白色小球。"
}

internal fun MediaApiHandler.validate(request: ObjectNode, model: String) {
    validateInput(request, model)
    validateReferences(request)
}

internal fun indexMediaHandlers(handlers: List<MediaApiHandler>): Map<MediaApi, MediaApiHandler> {
    val index = EnumMap<MediaApi, MediaApiHandler>(MediaApi::class.java)
    for (handler in handlers) {
        val api = handler.api
        require(index.put(api, handler) == null) { "Duplicate media handler for ${api.id}" }
        require(api.async == (handler.tasks != null)) { "Inconsistent media task support for ${api.id}" }
    }
    for (api in MediaApi.entries) require(api in index) { "Missing media handler for ${api.id}" }
    return index
}
