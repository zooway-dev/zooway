package org.zooway.control.directory

import com.sun.net.httpserver.HttpExchange
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.readDingTalk
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class DingTalkDirectoryTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `department and user cursors, active users, and explicit HR departures are distinct`() {
        val api = DingApi()
        api.override = { key, count, normal ->
            if (key == "users:1:0" && count == 1) mapOf("errcode" to 90018) else normal
        }
        fixture(api, readDismissions = true).use {
            var callbacks = 0
            val snapshot = readDingTalk(it.call { callbacks++ })
            assertEquals(setOf("Case-A", "second", "restricted"), snapshot.users.map { person -> person.subject }.toSet())
            val person = snapshot.users.single { user -> user.subject == "Case-A" }
            assertEquals("Case-A", person.username)
            assertEquals(setOf("1", "10"), person.groups)
            assertEquals("a@example.org", person.email)
            assertFalse(snapshot.users.single { user -> user.subject == "restricted" }.active)
            assertEquals(setOf("invited"), snapshot.pendingSubjects)
            assertEquals(setOf("former-1", "former-2"), snapshot.departedSubjects)
            assertEquals(setOf("1", "10"), snapshot.verifiedMembershipScopes)
            assertEquals(setOf("department:1"), snapshot.scopeGrants)
            assertEquals(listOf("1" to "", "10" to "1"), snapshot.groups.map { group -> group.externalId to group.parentId })
            assertEquals(2, api.counts["scope"])
            assertEquals(1, api.counts["token"])
            assertEquals(2, api.counts["users:1:0"])
            assertEquals(1, api.counts["users:1:19"])
            assertEquals(1, api.counts["hr:9"])
            assertTrue(callbacks >= api.counts.values.sum())
        }
    }

    @Test
    fun `configured subtree may use an ancestor grant but unrelated user grants never authorize it`() {
        val api = DingApi()
        api.override = { key, count, normal ->
            if (key == "scope" && count <= 2) api.scope(listOf(5, 70 + count)) else
                if (key == "scope") api.scope(emptyList()) else normal
        }
        fixture(api, root = "10").use {
            val snapshot = readDingTalk(it.call())
            assertEquals(setOf("department:10"), snapshot.scopeGrants)
            assertEquals(setOf("10"), snapshot.verifiedMembershipScopes)
            assertTrue(snapshot.users.all { person -> person.groups == setOf("10") })
            assertEquals(2, api.counts["parents:10"])
            assertFalse(api.counts.keys.any { key -> key.startsWith("hr:") })
            assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            assertEquals(1, api.counts["detail:10"])
        }
    }

    @Test
    fun `scope loss mid-run, contradictory states and incomplete membership cannot enter the database`() {
        val api = DingApi()
        fixture(api, readDismissions = true).use {
            api.override = { key, count, normal -> if (key == "scope" && count == 2) api.scope(listOf(42)) else normal }
            val lost = assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            assertTrue(lost.reason.orEmpty().contains("grant"))
            api.override = { key, _, normal -> if (key == "hr:0") api.hr(listOf("Case-A")) else normal }
            assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            api.override = { key, _, normal -> if (key == "users:10:0") api.page(emptyList()) else normal }
            assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            api.override = { key, _, normal -> if (key == "users:1:0")
                api.page(listOf(api.first + ("dept_id_list" to listOf(1, 10, 99)))) else normal }
            assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
        }
    }

    @Test
    fun `HR dismissions permits an omitted or null list only on an explicit final page`() {
        val api = DingApi()
        val tail = AtomicReference<Map<String, Any?>>(emptyMap())
        api.override = { key, _, normal -> when (key) {
            "hr:9" -> tail.get()
            "hr:99" -> api.hr(emptyList())
            else -> normal
        } }
        fixture(api, root = "10", readDismissions = true).use { fixture ->
            val done = mapOf("hasMore" to false)
            for (complete in listOf(done, done + ("userIdList" to null), done + ("userIdList" to emptyList<String>()))) {
                tail.set(complete)
                assertEquals(setOf("former-1"), readDingTalk(fixture.call()).departedSubjects)
            }
            val more = mapOf("hasMore" to true, "nextToken" to 99)
            val malformed = listOf(more, more + ("userIdList" to null), more + ("userIdList" to emptyList<String>()),
                more + ("userIdList" to emptyMap<String,Any>()), done + ("userIdList" to emptyMap<String,Any>()),
                mapOf("hasMore" to "false"), mapOf("hasMore" to null), emptyMap())
            for (invalid in malformed) {
                tail.set(invalid)
                val failure = assertThrows(ResponseStatusException::class.java) { readDingTalk(fixture.call()) }
                assertEquals(503, failure.statusCode.value(), invalid.toString())
            }
            assertFalse("hr:99" in api.counts.keys)
        }
    }

    @Test
    fun `repeated or malformed cursors, conditional grants, and persistent rate limits fail closed`() {
        val api = DingApi()
        fixture(api, readDismissions = true).use {
            val cases = listOf("token" to mapOf("accessToken" to "ding-token", "expireIn" to 0),
                "hr:0" to api.hr(listOf("former"), 0L),
                "users:1:0" to api.page(listOf(api.first), 0L),
                "users:1:0" to mapOf("errcode" to 0, "result" to mapOf("list" to listOf(api.first))),
                "scope" to (api.scope(listOf(1)) + ("condition_field" to listOf("filtered"))))
            for ((endpoint, invalid) in cases) {
                api.override = { key, _, normal -> if (key == endpoint) invalid else normal }
                assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            }
            val before = api.counts["scope"] ?: 0
            api.override = { key, _, normal -> if (key == "scope") mapOf("errcode" to 90002) else normal }
            val error = assertThrows(ResponseStatusException::class.java) { readDingTalk(it.call()) }
            assertEquals(3, api.counts.getValue("scope") - before)
            assertTrue(error.reason.orEmpty().contains("rate limit"))
            assertFalse(error.toString().contains(it.secret))
        }
    }

    private fun fixture(api: DingApi, root: String = "1", readDismissions: Boolean = false): VendorHttpsFixture {
        val config = CloudDirectoryConfig("ding-app", root, readDismissions = readDismissions)
        return VendorHttpsFixture(dir, "dingtalk", config, api::handle).also { api.secret = it.secret }
    }
}

private class DingApi {
    val counts = ConcurrentHashMap<String, Int>()
    lateinit var secret: String
    var override: (String, Int, Any) -> Any = { _, _, normal -> normal }
    val first = mapOf("userid" to "Case-A", "unionid" to "different-union", "name" to "First",
        "active" to "true", "email" to "fallback@example.org", "org_email" to "a@example.org", "dept_id_list" to listOf(1, 10))
    private val invited = mapOf("userid" to "invited", "active" to false, "dept_id_list" to listOf(1))
    private val restricted = mapOf("userid" to "restricted", "active" to true, "disable_status" to true, "dept_id_list" to listOf(1))
    private val second = mapOf("userid" to "second", "name" to "Second", "active" to true, "dept_id_list" to listOf(10))

    fun scope(depts: List<Int>) = mapOf("errcode" to 0, "auth_org_scopes" to mapOf("authed_dept" to depts, "authed_user" to listOf("Case-A")))
    fun hr(people: List<String>, next: Long? = null) = mapOf("userIdList" to people, "hasMore" to (next != null), "nextToken" to next)
    fun page(people: List<Any>, next: Long? = null) = ok(mapOf("list" to people, "has_more" to (next != null).toString(), "next_cursor" to next?.toString()))
    private fun ok(result: Any) = mapOf("errcode" to 0, "result" to result)

    fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val body = if (exchange.requestMethod == "POST") JsonMapper.shared().readTree(exchange.requestBody) else null
        val key = requestKey(exchange, path, query, body)
        if (key == null) { respond(exchange, mapOf("code" to "bad_test_request"), 400); return }
        val count = counts.merge(key, 1, Int::plus)!!
        val value: Any = when (key) {
            "token" -> mapOf("accessToken" to "ding-token", "expireIn" to 7200)
            "scope" -> scope(listOf(1))
            "detail:1" -> ok(mapOf("dept_id" to 1, "name" to "Root"))
            "detail:10" -> ok(mapOf("dept_id" to 10, "name" to "Child"))
            "parents:10" -> ok(mapOf("parent_id_list" to listOf(10, 5, 1)))
            "children:1" -> ok(listOf(mapOf("dept_id" to 10, "parent_id" to 1, "name" to "Child")))
            "children:10" -> ok(emptyList<Any>())
            "users:1:0" -> page(listOf(first), 19)
            "users:1:19" -> page(listOf(invited, restricted))
            "users:10:0" -> page(listOf(first, second))
            "hr:0" -> hr(listOf("former-1"), 9)
            "hr:9" -> hr(listOf("former-2", "restricted"))
            else -> mapOf("errcode" to 40001)
        }
        respond(exchange, override(key, count, value))
    }

    private fun requestKey(exchange: HttpExchange, path: String, query: Map<String,String>, body: JsonNode?): String? {
        if (path == "/v1.0/oauth2/accessToken") {
            val appKey = body?.path("appKey")
            val appSecret = body?.path("appSecret")
            return "token".takeIf { appKey?.isString == true && appKey.stringValue() == "ding-app" &&
                appSecret?.isString == true && appSecret.stringValue() == secret }
        }
        if (path == "/v1.0/hrm/employees/dismissions") return ("hr:" + query["nextToken"]).takeIf {
            body == null && query["maxResults"] == "50" && "access_token" !in query && exchange.requestHeaders.getFirst("x-acs-dingtalk-access-token") == "ding-token"
        }
        if (query["access_token"] != "ding-token") return null
        if (path == "/auth/scopes") return "scope".takeIf { body == null }
        val dept = body?.path("dept_id")?.longValue() ?: return null
        return when (path) {
            "/topapi/v2/department/get" -> "detail:$dept"
            "/topapi/v2/department/listparentbydept" -> "parents:$dept"
            "/topapi/v2/department/listsub" -> "children:$dept"
            "/topapi/v2/user/list" -> ("users:$dept:" + body.path("cursor").longValue()).takeIf {
                body.path("size").intValue() == 100 && body.path("contain_access_limit").booleanValue()
            }
            else -> null
        }
    }
}
