package org.zooway.gateway.diagnostics

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.id.UuidV7
import org.zooway.gateway.access.DiagnosticDispatch
import org.springframework.web.server.ResponseStatusException
import org.zooway.common.media.MediaApi
import org.zooway.common.tasks.BatchResource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

internal class MediaProbeTest {
    private val mapper = JsonMapper.builder().build()
    private fun result(status: Int, body: String) =
        mediaResult(mapper.createObjectNode().put("httpStatus",status),MediaApi.VIDEO,mapper.readTree(body))

    @Test fun onlyPublicTaskIdsAreExposedAndTimeoutIsNeverARejection() {
        val task = BatchResource.publicId("team", "media", "endpoint", "original")
        val pending = result(200,"""{"output":{"task_id":"$task"}}""")
        assertEquals("processing",pending.path("state").asString())
        assertEquals(task,pending.path("taskId").asString())
        assertEquals("unknown",result(200,"""{"output":{"task_id":"original"}}""").path("state").asString())
        assertEquals("unknown",result(504,"{}").path("state").asString())
    }

    @Test fun diagnosticCanOnlyNarrowTheCurrentPublicationWithoutChangingOtherCalls() {
        val actor = ModelKeyIdentity(UuidV7.create(), UuidV7.create(), UuidV7.create(), "test")
        val api = MediaApi.VIDEO.id
        val published = mapOf("movie" to mapOf(api to setOf("primary", "backup")))
        val access = AccessSnapshot(emptyMap(), mapOf(actor.teamId to setOf("movie")), published, emptyList(), emptyList())
        fun ticket(id: String) = DiagnosticDispatch(actor, "/test", DiagnosticCall(id, api, "movie", false, false), "parent", 0L)
        val narrowed = ticket("backup").mediaPublication(access)
        assertEquals(setOf("backup"), narrowed.publicationEndpoints()["movie"]?.get(api))
        assertEquals(access.teamModels(), narrowed.teamModels())
        assertThrows(ResponseStatusException::class.java) { ticket("unpublished").mediaPublication(access) }
        assertEquals(setOf("primary", "backup"), access.publicationEndpoints()["movie"]?.get(api))
    }

    @Test fun failuresOnlyRetainSanitizedActionableAdvice() {
        for ((code,expected) in mapOf("ServiceNotActivated" to "地域", "ModelNotFound" to "型号", "InvalidParameter" to "参数")) {
            val failure = result(400,"""{"error":{"code":"$code","message":"signed-private-reference"}}""")
            assertTrue(failure.path("detail").asString().contains(expected))
            assertFalse(failure.toString().contains("signed-private-reference"))
        }
    }
}
