package org.zooway.control.directory

import com.sun.net.httpserver.HttpExchange
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.readFeishu
import java.net.URLDecoder
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal class FeishuDirectoryTest {
    @Test fun `tenant credential and opaque cursors read every direct department with multi-department membership`(@TempDir dir: Path) {
        val shared = user("ou_shared", "od-first", "od-second")
        val token = "next+/=页"
        val api = FeishuApi()
        api.content = { path, query ->
            when (path) {
                "/departments/0/children" -> if (query["page_token"] == token) page(listOf(group("od-second", "0")))
                    else page(listOf(group("od-first", "0")), token)
                "/departments/od-first/children", "/departments/od-second/children" -> page()
                "/users/find_by_department" -> when (query["department_id"]) {
                    "0" -> page(listOf(user("ou_root","0")))
                    "od-second" -> page(listOf(shared))
                    "od-first" -> if (query["page_token"] == token) page(listOf(
                        user("ou_frozen", "od-first", status=flags(frozen=true)),
                        user("ou_resigned", "od-first", status=flags(resigned=true)),
                        user("ou_invited", "od-first", status=flags(unjoined=true)),
                        user("ou_unactivated", "od-first", status=flags(activated=false)),
                        user("ou_exited", "od-first", status=flags(exited=true))))
                    else page(listOf(shared), token)
                    else -> error("Unexpected member department")
                }
                else -> error("Unexpected department resource")
            }
        }
        VendorHttpsFixture(dir, "feishu", CloudDirectoryConfig("cli_test", "0"), api::handle).use { fixture ->
            var renewals = 0
            val result = readFeishu(fixture.call { renewals++ })
            val issued = api.issued.single()
            assertEquals("client_credentials", issued.path("grant_type").asString())
            assertEquals("cli_test", issued.path("client_id").asString())
            assertTrue(issued.path("client_secret").asString() == fixture.secret)
            assertEquals(api.queries.size + 1, renewals)
            assertTrue(api.authenticated.all { it == "Bearer " + api.token })
            assertTrue(api.queries.all { it["department_id_type"] == "open_department_id" && it["user_id_type"] == "open_id" })
            assertTrue(api.queries.all { it["page_size"] == "50" })
            assertTrue(api.queries.any { it["page_token"] == token && it["fetch_child"] == "false" })
            assertTrue(api.queries.any { it["page_token"] == token && it["department_id"] == "od-first" })
            val people = result.users.associateBy { it.subject }
            assertEquals(setOf("ou_shared", "ou_root", "ou_frozen", "ou_resigned"), people.keys)
            assertEquals(setOf("od-first","od-second"), people.getValue("ou_shared").groups)
            assertEquals("ou_shared", people.getValue("ou_shared").username)
            assertEquals("Human", people.getValue("ou_shared").displayName)
            assertTrue(people.getValue("ou_shared").email.isEmpty())
            assertTrue(people.getValue("ou_root").groups.isEmpty())
            assertEquals("default", people.getValue("ou_root").scope)
            assertFalse(people.getValue("ou_frozen").active)
            assertFalse(people.getValue("ou_resigned").active)
            assertEquals(setOf("ou_invited","ou_unactivated","ou_exited"), result.pendingSubjects)
            assertEquals(setOf("department:0"), result.scopeGrants)
            assertEquals(setOf("0","od-first","od-second"), result.verifiedMembershipScopes)
        }
    }

    @Test fun `a named subtree maps its actual root and ignores departments outside its own grant`(@TempDir dir: Path) {
        val api = FeishuApi()
        api.content = { path, query ->
            when (path) {
                "/departments/od-root" -> ok(mapOf("department" to group("od-root","od-ancestor","研发中心")))
                "/departments/od-root/children" -> page(listOf(group("od-leaf","od-root")))
                "/departments/od-leaf/children" -> page()
                "/users/find_by_department" -> if (query["department_id"] == "od-leaf")
                    page(listOf(user("ou_split","od-leaf","od-outside"))) else page()
                else -> error("Read outside the configured subtree")
            }
        }
        val config = CloudDirectoryConfig("cli_test", "od-root", setOf("od-root","od-leaf"))
        VendorHttpsFixture(dir, "feishu", config, api::handle).use { fixture ->
            val snapshot = readFeishu(fixture.call())
            val groups = snapshot.groups.associateBy { it.externalId }
            assertEquals("研发中心", groups.getValue("od-root").name)
            assertEquals("", groups.getValue("od-root").parentId)
            assertEquals("od-root", groups.getValue("od-leaf").parentId)
            assertEquals(setOf("od-leaf"), snapshot.users.single().groups)
            assertEquals(setOf("department:od-root"), snapshot.scopeGrants)
            assertFalse("od-outside" in snapshot.scopes)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["/departments/0/children", "/users/find_by_department"])
    fun `only an explicit terminal flag allows missing or null items`(endpoint: String, @TempDir dir: Path) {
        val api = FeishuApi()
        val departments = endpoint.endsWith("/children")
        val first = if (departments) group("od-first", "0") else user("ou_first", "0")
        val tail = AtomicReference<Map<String, Any?>>(emptyMap())
        api.content = { path, query ->
            when {
                path != endpoint -> page()
                query["page_token"] == "tail" -> ok(tail.get())
                "page_token" in query -> page()
                else -> page(listOf(first), "tail")
            }
        }
        VendorHttpsFixture(dir, "feishu", CloudDirectoryConfig("cli_test", "0"), api::handle).use { fixture ->
            val done = mapOf("has_more" to false)
            for (complete in listOf(done, done + ("items" to null), done + ("items" to emptyList<Any>()))) {
                tail.set(complete)
                val snapshot = readFeishu(fixture.call())
                if (departments) assertEquals("od-first", snapshot.groups.single().externalId)
                else assertEquals("ou_first", snapshot.users.single().subject)
            }
            val more = mapOf("has_more" to true, "page_token" to "extra")
            val malformed = listOf(more, more + ("items" to null), more + ("items" to emptyList<Any>()),
                more + ("items" to emptyMap<String,Any>()), done + ("items" to emptyMap<String,Any>()),
                done + ("page_token" to "extra"), mapOf("has_more" to "false"), mapOf("has_more" to null), emptyMap())
            for (invalid in malformed) {
                tail.set(invalid)
                val failure = assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
                assertEquals(503, failure.statusCode.value(), invalid.toString())
            }
            assertFalse(api.queries.any { it["page_token"] == "extra" })
        }
    }

    @Test fun `employee email falls back to the optional enterprise email`(@TempDir dir: Path) {
        val api = FeishuApi()
        val staff = listOf(user("ou_both", "0") + mapOf("email" to "first@example.org", "enterprise_email" to "work@example.org"),
            user("ou_work", "0") + ("enterprise_email" to "work@example.org"),
            user("ou_blank", "0") + mapOf("email" to "  ", "enterprise_email" to "staff@example.org"),
            user("ou_invalid", "0") + mapOf("email" to "N/A", "enterprise_email" to "corp@example.org"),
            user("ou_hidden", "0"))
        api.content = { path, _ -> if (path.endsWith("/children")) page() else page(staff) }
        VendorHttpsFixture(dir, "feishu", CloudDirectoryConfig("cli_test", "0"), api::handle).use { fixture ->
            assertEquals(mapOf("ou_both" to "first@example.org", "ou_work" to "work@example.org",
                "ou_blank" to "staff@example.org", "ou_invalid" to "corp@example.org", "ou_hidden" to ""),
                readFeishu(fixture.call()).users.associate { it.subject to it.email })
        }
    }

    @Test fun `incomplete later pages masked fields and contradictory assignments abort the entire snapshot`(@TempDir dir: Path) {
        val api = FeishuApi()
        val authorized = user("ou_first", "0")
        val cases = listOf<Any>(
            page(listOf(user("ou_other", "0") - "status")),
            page(listOf(user("ou_other", "0", status=flags() - "is_frozen"))),
            page(listOf(user("ou_other", "0") - "department_ids")),
            page(listOf(user("ou_other", "od-missing"))),
            page(listOf(authorized)),
            page(listOf(user("ou_other", "0")), "second"),
            ok(mapOf("items" to listOf(user("ou_other","0")), "has_more" to true)),
            ok(mapOf("items" to emptyList<Any>())),
            mapOf("code" to 40004, "msg" to "untrusted-sensitive-detail"))
        VendorHttpsFixture(dir, "feishu", CloudDirectoryConfig("cli_test","0"), api::handle).use { fixture ->
            for (last in cases) {
                api.content = { path, query -> when {
                    path.endsWith("/children") -> page()
                    "page_token" !in query -> page(listOf(authorized), "second")
                    else -> last
                } }
                val failure = assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
                assertEquals(503, failure.statusCode.value())
                assertFalse(failure.message.orEmpty().contains("untrusted-sensitive-detail"))
            }
            api.content = { path, query -> when {
                path == "/departments/0/children" -> page(listOf(group("od-a","0")))
                path.endsWith("/children") -> page()
                query["department_id"] == "0" -> page(listOf(user("ou_dual","0","od-a")))
                else -> page()
            } }
            assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
        }
    }

    @Test fun `retry Feishu business throttling and reject a changed or unreadable root before publishing`(@TempDir dir: Path) {
        val api = FeishuApi()
        val attempts = AtomicInteger()
        val throttle = mapOf("code" to 99991400, "msg" to "rate limit")
        api.content = { path, _ -> if (path.endsWith("/children") && attempts.incrementAndGet() == 1) throttle else page() }
        VendorHttpsFixture(dir, "feishu", CloudDirectoryConfig("cli_test","0"), api::handle).use { fixture ->
            assertTrue(readFeishu(fixture.call()).users.isEmpty())
            assertEquals(3, attempts.get())
            attempts.set(0)
            api.content = { path, _ -> if (path == "/departments/0/children" && attempts.incrementAndGet() == 1)
                page(listOf(group("od-vanished","0"))) else page() }
            assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
            api.content = { _, _ -> attempts.incrementAndGet(); throttle }
            attempts.set(0)
            assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
            assertEquals(3, attempts.get())
            api.content = { _, _ -> mapOf("code" to 40004) }
            assertThrows(ResponseStatusException::class.java) { readFeishu(fixture.call()) }
        }
    }

    private class FeishuApi {
        val token: String = UUID.randomUUID().toString()
        val issued = ConcurrentLinkedQueue<JsonNode>()
        val authenticated = ConcurrentLinkedQueue<String>()
        val queries = ConcurrentLinkedQueue<Map<String,String>>()
        @Volatile var content: (String,Map<String,String>) -> Any = { _, _ -> error("Unexpected test request") }

        fun handle(exchange: HttpExchange) {
            if (exchange.requestURI.path == "/oauth/v3/token" && exchange.requestMethod == "POST") {
                issued.add(JsonMapper.shared().readTree(exchange.requestBody))
                respond(exchange, mapOf("code" to 0, "access_token" to token, "token_type" to "Bearer", "expires_in" to 7200))
                return
            }
            val path = exchange.requestURI.path.removePrefix("/open-apis/contact/v3")
            if (exchange.requestMethod != "GET" || path == exchange.requestURI.path) {
                respond(exchange, mapOf("code" to 40004), 400)
                return
            }
            val query = exchange.requestURI.rawQuery.split('&').associate { entry ->
                entry.substringBefore('=') to URLDecoder.decode(entry.substringAfter('='),Charsets.UTF_8)
            }
            authenticated.add(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            queries.add(query)
            respond(exchange, content(path, query))
        }
    }

    private fun ok(data: Any) = mapOf("code" to 0, "data" to data)
    private fun page(items: List<Any> = emptyList(), next: String = "") =
        ok(mapOf("has_more" to next.isNotEmpty(), "items" to items, "page_token" to next))
    private fun group(id: String, parent: String, name: String = id) =
        mapOf("open_department_id" to id, "parent_department_id" to parent, "name" to name, "status" to mapOf("is_deleted" to false))
    private fun flags(frozen: Boolean = false, resigned: Boolean = false, activated: Boolean = true,
                      exited: Boolean = false, unjoined: Boolean = false) =
        mapOf("is_frozen" to frozen, "is_resigned" to resigned, "is_activated" to activated, "is_exited" to exited, "is_unjoin" to unjoined)
    private fun user(id: String, vararg departments: String, status: Map<String,Boolean> = flags()): Map<String,Any> =
        mapOf("open_id" to id, "name" to "Human", "department_ids" to departments.toList(), "status" to status)
}
