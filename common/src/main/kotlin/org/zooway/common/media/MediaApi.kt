package org.zooway.common.media

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Task collection used by this media operation. */
enum class MediaTaskCollection {
    CURSOR, NUMBERED;

    val apis: Set<String> get() = MediaApi.entries.filter { it.collection == this }.map { it.id }.toSet()
}

/** Operation identifiers shared by Gateway and Protocol. */
enum class MediaApi(val id: String, val collection: MediaTaskCollection? = null) {
    ARK_IMAGE("ark-images"),
    OPENAI_IMAGE("openai-images"),
    IMAGE_SYNC("dashscope-image-sync"),
    IMAGE_ASYNC("dashscope-image-async", MediaTaskCollection.CURSOR),
    ARK_VIDEO("ark-video", MediaTaskCollection.NUMBERED),
    VIDEO("dashscope-video", MediaTaskCollection.CURSOR);

    val async get() = collection != null

    companion object {
        const val ASYNC_HEADER = "X-DashScope-Async"
        fun taskApi(id: String?): MediaApi = entries.firstOrNull { it.async && it.id == id }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Media task protocol unavailable")
    }
}
