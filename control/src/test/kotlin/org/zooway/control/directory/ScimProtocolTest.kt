package org.zooway.control.directory

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.zooway.common.access.AuditOrigin
import org.zooway.common.access.SCIM_BASE
import org.zooway.common.access.SCIM_USER
import org.zooway.common.access.WebAudience
import org.zooway.common.access.scimRouteStatus
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.control.api.internal.observability.ControlErrorController
import org.zooway.control.directory.scim.ScimFailures
import org.zooway.control.directory.scim.scimBearer
import org.zooway.control.directory.scim.scimBearerMatches
import org.zooway.control.directory.scim.scimChanges
import org.zooway.control.directory.scim.scimDiscovery
import org.zooway.control.directory.scim.scimFilter
import org.zooway.control.directory.scim.scimUserName
import org.zooway.control.http.REQUEST_ID_HEADER
import org.zooway.control.http.ScimProblem
import org.zooway.control.http.scimFailure
import org.zooway.control.observability.RequestTraceFilter
import jakarta.servlet.RequestDispatcher
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.autoconfigure.web.WebProperties
import org.springframework.boot.webmvc.autoconfigure.error.ErrorViewResolver
import org.springframework.boot.webmvc.error.DefaultErrorAttributes
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class ScimProtocolTest {
    private val json = JsonMapper.shared()

    @Test fun `misconfigured operator portal and model credentials remain outside the SCIM audience`() {
        val ordinary = "source-only-credential"
        assertEquals(ordinary, scimBearer("Bearer $ordinary"))
        assertTrue(scimBearerMatches(ordinary,ordinary))
        assertFalse(scimBearerMatches(ordinary,"another-source-value"))
        for (prefix in listOf("lgo_", "lgs_", "sk-")) {
            val credential = prefix + "a".repeat(43)
            assertNull(scimBearer("Bearer $credential"))
        }
    }

    @Test fun `only failed SCIM checks consume an IP budget and the next minute restores it`() {
        var minute = 12L
        val failures = ScimFailures(2) { minute }
        val secret = "fixture-origin-key"
        val id = "scim-throttle-test"
        fun request(peer: String, originKey: String, source: String): MockHttpServletRequest {
            val req = MockHttpServletRequest("GET", "$SCIM_BASE/$source/Users").apply {
                remoteAddr = peer
                addHeader(REQUEST_ID_HEADER, id)
                addHeader(AuditOrigin.HEADER, AuditOrigin.sign("192.0.2.9", id, originKey).header)
                addHeader("X-Forwarded-For", "192.0.2.200")
                addHeader("Authorization", "Bearer do-not-log-this")
            }
            RequestTraceFilter(secret).doFilter(req, MockHttpServletResponse()) { _, _ -> }
            return req
        }
        val a = request("192.0.2.101", secret, "one")
        val b = request("192.0.2.102", secret, "two")
        val other = request("192.0.2.101", "untrusted", "one")
        val events = capture(ScimFailures::class.java.name) {
            repeat(7) { assertEquals("ok", failures.authenticate(a) { "ok" }) }
            for (req in listOf(a, b)) assertEquals(401, assertThrows(ResponseStatusException::class.java) {
                failures.authenticate<String>(req) { null }
            }.statusCode.value())
            assertEquals(429, assertThrows(ResponseStatusException::class.java) {
                failures.authenticate<String>(b) { null }
            }.statusCode.value())
            assertValidBurst(failures, b)
            assertTrue(failures.authenticate(other) { true })
            val logins = PublicLoginAttempts(MockEnvironment()) { minute }
            assertTrue(logins.authenticate(a, WebAudience.ADMIN) { true })
            minute++
            assertTrue(failures.authenticate(b) { true })
            assertEquals(401, assertThrows(ResponseStatusException::class.java) {
                failures.authenticate<String>(other) { null }
            }.statusCode.value())
        }.filter { it.level == Level.WARN }
        assertEquals(2, events.size)
        assertTrue(events[0].formattedMessage.contains("sourceIp=192.0.2.9"))
        assertTrue(events[1].formattedMessage.contains("sourceIp=192.0.2.101"))
        assertTrue(events.all { id in it.formattedMessage && "do-not-log-this" !in it.formattedMessage })
    }

    private fun assertValidBurst(failures: ScimFailures, request: MockHttpServletRequest) {
        val arrived = CountDownLatch(8)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val calls = List(8) {
                pool.submit<Boolean> {
                    failures.authenticate(request) {
                        arrived.countDown()
                        arrived.await(5, TimeUnit.SECONDS)
                    }
                }
            }
            assertTrue(calls.all { it.get(10, TimeUnit.SECONDS) })
        }
    }

    @Test fun `unexpected SCIM errors retain the request ID and exception types without logging data`() {
        val request = MockHttpServletRequest("GET", "$SCIM_BASE/hr/Users")
        request.addHeader(REQUEST_ID_HEADER, "scim-500-test")
        val error = IllegalStateException("private-outer-message", SQLException("private-sql-parameter"))
        val events = capture("org.zooway.control.http.ScimResponse") {
            val response = scimFailure(request, error)
            assertEquals(500, response.statusCode.value())
            assertEquals("scim-500-test", response.headers.getFirst(REQUEST_ID_HEADER))
            assertEquals("Internal Server Error", response.body!!["detail"])
        }.filter { it.level == Level.ERROR }
        val event = events.single()
        assertTrue("scim-500-test" in event.formattedMessage && "java.sql.SQLException" in event.formattedMessage)
        assertFalse("private" in event.formattedMessage)
        assertNull(event.throwableProxy)
    }

    private fun capture(loggerName: String, block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(loggerName) as Logger
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        try { block() } finally { logger.detachAppender(capture); capture.stop() }
        return capture.list
    }

    @Test fun `servlet error dispatch preserves machine retry and request ID headers for HTML clients`() {
        val controller = ControlErrorController(DefaultErrorAttributes(), WebProperties(),
            DefaultListableBeanFactory().getBeanProvider(ErrorViewResolver::class.java), json)
        val request = MockHttpServletRequest("GET","/error").apply {
            addHeader("Accept","text/html")
            addHeader(REQUEST_ID_HEADER,"scim-dispatch-test")
            setAttribute(RequestDispatcher.ERROR_REQUEST_URI,"$SCIM_BASE/hr/Users")
        }
        fun dispatch(status: Int): MockHttpServletResponse {
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE,status)
            val response = MockHttpServletResponse()
            controller.errorHtml(request,response).view!!.render(emptyMap<String,Any>(),request,response)
            assertEquals(status,response.status)
            assertEquals(status.toString(),json.readTree(response.contentAsByteArray).path("status").asString())
            return response
        }
        assertEquals("60",dispatch(429).getHeader("Retry-After"))
        assertEquals("scim-dispatch-test",dispatch(500).getHeader(REQUEST_ID_HEADER))
    }

    @Test fun `immutable userName is advertised and case-equivalent replays preserve the stored spelling`() {
        val schema = scimDiscovery("Schemas", SCIM_USER).path("attributes").values().first { it.path("name").asString() == "userName" }
        assertEquals("immutable", schema.path("mutability").asString())
        val previous = "Directory.User"
        val user = json.createObjectNode().put("userName", previous)
        val equivalent: JsonNode = json.valueToTree("directory.user")
        assertEquals(previous, scimUserName(equivalent, previous))
        val ops = json.createObjectNode()
        ops.putArray("schemas").add("urn:ietf:params:scim:api:messages:2.0:PatchOp")
        val entries = ops.putArray("Operations")
        entries.addObject().put("op", "replace").put("path", "userName").set("value", equivalent)
        assertEquals(previous, scimChanges(user, ops, "user").path("userName").asString())
        val changed: JsonNode = json.valueToTree("new-user")
        assertEquals("mutability", assertThrows(ScimProblem::class.java) { scimUserName(changed, previous) }.type)
        entries.addObject().put("op", "replace").putObject("value").set("userName", changed)
        entries.addObject().put("op", "replace").put("path", "userName").put("value", previous)
        val failure = assertThrows(ScimProblem::class.java) { scimChanges(user, ops, "user") }
        assertEquals(400, failure.statusCode.value())
        assertEquals("mutability", failure.type)
    }

    @Test fun `only explicitly patched user profile fields reach directory reconciliation`() {
        val previous = json.createObjectNode().put("userName", "hr-user").put("displayName", "Stored")
        val patch = json.createObjectNode()
        patch.putArray("schemas").add("urn:ietf:params:scim:api:messages:2.0:PatchOp")
        val ops = patch.putArray("Operations")
        ops.addObject().put("op", "replace").put("path", "active").put("value", true)
        val fields = mutableSetOf<String>()
        scimChanges(previous, patch, "user", fields)
        assertTrue(fields.isEmpty())
        ops.addObject().put("op", "replace").putObject("value").put("displayName", "Updated")
        ops.addObject().put("op", "remove").put("path", "emails[primary eq true].value")
        scimChanges(previous, patch, "user", fields)
        assertEquals(setOf("displayName", "email"), fields)
        fields.clear()
        ops.addObject().put("op", "remove").put("path", "roles")
        assertThrows(ScimProblem::class.java) { scimChanges(previous, patch, "user", fields) }
        assertTrue(fields.isEmpty())
    }

    @Test fun `only exact machine paths and methods reach the source bearer boundary`() {
        val base = "$SCIM_BASE/hr/"
        val id = "05d53e09-9cc2-40ad-9b10-69394be49cd7"
        assertEquals(200,scimRouteStatus("GET",base+"Schemas"))
        assertEquals(200,scimRouteStatus("PUT",base+"Users/"+id))
        assertEquals(405,scimRouteStatus("POST",base+"Users/"+id))
        for (bad in listOf("Users/", "users", "Users/%2f", "Users/"+id+";param", "../auth/session","Users/"+id+"/extra"))
            assertEquals(404,scimRouteStatus("GET",base+bad))
        assertEquals(404,scimRouteStatus("GET","/admin/scim/v2/hr/Users"))
    }

    @Test fun `filter and PatchOp parse SCIM quoted operands without treating input as database expressions`() {
        assertEquals("userName" to "A B",scimFilter("""userName eq "A B"""".trim()))
        assertThrows(ScimProblem::class.java) { scimFilter("""userName eq "one" or active eq true""") }
        val id = "05d53e09-9cc2-40ad-9b10-69394be49cd7"
        val other = "c619f15d-68f8-4bbc-9293-14857be5ddfd"
        val before = json.createObjectNode().apply { putArray("members").addObject().put("value",id) }
        val patch = json.createObjectNode()
        patch.putArray("schemas").add("urn:ietf:params:scim:api:messages:2.0:PatchOp")
        val ops = patch.putArray("Operations")
        ops.addObject().put("op","add").put("path","members").putArray("value").addObject().put("value",other)
        ops.addObject().put("op","Remove").put("path","members[value eq \"$id\"]")
        assertEquals(listOf(other),scimChanges(before,patch,"group").path("members").values().map { it.path("value").asString() })
        assertEquals(id,before.path("members").first().path("value").asString())
        ops.addObject().put("op","replace").put("path","roles").put("value","security")
        assertThrows(ScimProblem::class.java) { scimChanges(before,patch,"group") }
    }
}
