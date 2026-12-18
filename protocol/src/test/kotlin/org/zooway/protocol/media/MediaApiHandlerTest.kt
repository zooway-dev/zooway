package org.zooway.protocol.media

import org.zooway.common.media.MediaApi
import org.zooway.protocol.TestProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal val testMediaHandlers = indexMediaHandlers(TestProviders.media)

internal class MediaApiHandlerTest {
    @Test fun everyApiMustHaveExactlyOneHandlerAtStartup() {
        val handlers = testMediaHandlers.values.toList()
        assertEquals(MediaApi.entries.toSet(), testMediaHandlers.keys)
        assertThrows(IllegalArgumentException::class.java) { indexMediaHandlers(handlers.drop(1)) }
        assertThrows(IllegalArgumentException::class.java) { indexMediaHandlers(handlers + handlers.first()) }
        assertNull(testMediaHandlers.getValue(MediaApi.IMAGE_SYNC).tasks)
        val async = requireNotNull(testMediaHandlers.getValue(MediaApi.IMAGE_ASYNC).tasks)
        assertEquals("X-DashScope-Async" to "enable", async.createHeader)
        assertEquals("/api/v1/tasks", async.path)
        assertEquals(false, async.canDelete)
        val video = requireNotNull(testMediaHandlers.getValue(MediaApi.ARK_VIDEO).tasks)
        assertNull(video.createHeader)
        assertEquals("/api/v3/contents/generations/tasks", video.path)
        assertEquals(true, video.canDelete)
    }
}
