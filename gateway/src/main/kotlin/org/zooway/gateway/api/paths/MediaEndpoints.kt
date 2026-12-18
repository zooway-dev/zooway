package org.zooway.gateway.api.paths

import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaTaskCollection

internal object MediaEndpoints {
    const val IMAGES = "$MODEL_API_PREFIX/v1/images/generations"
    const val IMAGES_V3 = "$MODEL_API_PREFIX/api/v3/images/generations"
    const val MULTIMODAL = "$MODEL_API_PREFIX/api/v1/services/aigc/multimodal-generation/generation"
    const val IMAGE_TASK = "$MODEL_API_PREFIX/api/v1/services/aigc/image-generation/generation"
    const val VIDEO_TASK = "$MODEL_API_PREFIX/api/v1/services/aigc/video-generation/video-synthesis"
    const val TASKS = "$MODEL_API_PREFIX/api/v1/tasks"
    const val VIDEO_TASKS = "$MODEL_API_PREFIX/api/v3/contents/generations/tasks"

    val create = MediaApi.entries.associateBy { api ->
        when (api) {
            MediaApi.OPENAI_IMAGE -> IMAGES
            MediaApi.ARK_IMAGE -> IMAGES_V3
            MediaApi.IMAGE_SYNC -> MULTIMODAL
            MediaApi.IMAGE_ASYNC -> IMAGE_TASK
            MediaApi.VIDEO -> VIDEO_TASK
            MediaApi.ARK_VIDEO -> VIDEO_TASKS
        }
    }

    fun identify(path: String): String? = create[path]?.id ?: when {
        path == TASKS || path.startsWith("$TASKS/") -> "media-task"
        path.startsWith("$VIDEO_TASKS/") -> MediaApi.ARK_VIDEO.id
        else -> null
    }
}

internal val MediaApi.taskPath: String? get() = when (collection) {
    MediaTaskCollection.CURSOR -> MediaEndpoints.TASKS
    MediaTaskCollection.NUMBERED -> MediaEndpoints.VIDEO_TASKS
    null -> null
}
