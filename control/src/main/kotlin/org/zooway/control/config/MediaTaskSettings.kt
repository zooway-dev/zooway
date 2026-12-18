package org.zooway.control.config

import org.zooway.common.media.MediaApi
import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.media")
internal data class MediaTaskSettings(
    val imageExecutionTimeout: Duration = Duration.ofHours(24),
    val videoExecutionTimeout: Duration = Duration.ofHours(48),
    val batchQueueTimeout: Duration = Duration.ofHours(1),
) {
    init {
        require(listOf(imageExecutionTimeout, videoExecutionTimeout, batchQueueTimeout).all { it.toMillis() > 0 }) {
            "Media execution and queue timeouts must be at least 1 ms"
        }
    }

    fun executionTimeout(api: String) = when (MediaApi.taskApi(api)) {
        MediaApi.IMAGE_ASYNC -> imageExecutionTimeout
        MediaApi.VIDEO, MediaApi.ARK_VIDEO -> videoExecutionTimeout
        else -> error("Unsupported asynchronous media API")
    }
}
