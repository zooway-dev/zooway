package org.zooway.control.directory

import com.sun.net.httpserver.HttpExchange
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.readWeCom
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class WeComDirectoryTest {
    private val config = CloudDirectoryConfig("fixture-corp", "10", setOf("11", "12"), agentId = "1024")
    private lateinit var fixture: VendorHttpsFixture
    private val token = "fixture+token&="
    private val paths = ConcurrentLinkedQueue<String>()
    private val tokenCalls = AtomicInteger()
    private val agentCalls = AtomicInteger()
    @Volatile private var alternateReply: (String, Map<String,String>) -> Map<String,Any>? = { _, _ -> null }
    private fun currentToken() = if (tokenCalls.get() == 1) token else "$token-rotated"

    @BeforeAll fun start(@TempDir dir: Path) {
        fixture = VendorHttpsFixture(dir, "wecom", config, ::serve)
    }

    @AfterAll fun stop() = fixture.close()
    @BeforeEach fun reset() {
        alternateReply = { _, _ -> null }
        tokenCalls.set(0)
        agentCalls.set(0)
        paths.clear()
    }

    private fun ok(vararg fields: Pair<String,Any>) = mapOf("errcode" to 0) + fields
    private fun grants(vararg departments: Int) = ok("agentid" to 1024, "close" to 0,
        "allow_partys" to mapOf("partyid" to departments.toList()),
        "allow_userinfos" to mapOf("user" to listOf(mapOf("userid" to "MemberOnly"))),
        "allow_tags" to mapOf("tagid" to listOf(7)))

    private fun member(id: String, status: Any, vararg departments: Int) = mapOf("userid" to id, "status" to status,
        "department" to departments.toList(), "name" to id.lowercase())

    private fun detail(id: Int, parent: Int) =
        ok("department" to mapOf("id" to id, "parentid" to parent, "name" to "Department $id"))

    // 1 → 40 → 30 → 20 → 10 is above the managed subtree. A root-scoped simplelist only exposes 10's immediate parent.
    private fun nestedRoot(vararg allowed: Int, reply: (String, Map<String,String>) -> Map<String,Any>? = { _, _ -> null }) {
        alternateReply = { path, query -> reply(path, query) ?: when (path) {
            "agent/get" -> grants(*allowed)
            "department/simplelist" -> ok("department_id" to listOf(mapOf("id" to 10, "parentid" to 20),
                mapOf("id" to 11, "parentid" to 10), mapOf("id" to 12, "parentid" to 10)))
            "department/get" -> when (query["id"]) {
                "10" -> detail(10, 20)
                "20" -> detail(20, 30)
                "30" -> detail(30, 40)
                "40" -> detail(40, 1)
                else -> null
            }
            else -> null
        } }
    }

    private fun serve(exchange: HttpExchange) {
        val path = exchange.requestURI.path.removePrefix("/cgi-bin/")
        paths.add(path)
        val query = exchange.requestURI.rawQuery.orEmpty().split("&").filter(String::isNotEmpty).associate {
            URLDecoder.decode(it.substringBefore('='), UTF_8) to URLDecoder.decode(it.substringAfter('='), UTF_8)
        }
        val valid = when (path) {
            "gettoken" -> {
                tokenCalls.incrementAndGet()
                query == mapOf("corpid" to config.appId, "corpsecret" to fixture.secret)
            }
            "agent/get" -> {
                agentCalls.incrementAndGet()
                query == mapOf("access_token" to currentToken(), "agentid" to config.agentId)
            }
            "department/simplelist", "department/get" -> query.keys == setOf("access_token", "id") && query["access_token"] == currentToken()
            "user/list" -> query.keys == setOf("access_token", "department_id") && query["access_token"] == currentToken()
            else -> false
        }
        if (!valid || exchange.requestMethod != "GET") {
            respond(exchange, mapOf("errcode" to 48002))
            return
        }
        respond(exchange, alternateReply(path, query) ?: normal(path, query))
    }

    private fun normal(path: String, query: Map<String,String>): Map<String,Any> = when (path) {
        "gettoken" -> ok("access_token" to currentToken(), "expires_in" to 7200)
        "agent/get" -> grants(10)
        "department/simplelist" -> ok("department_id" to listOf(mapOf("id" to 10, "parentid" to 1),
            mapOf("id" to 11, "parentid" to 10), mapOf("id" to 12, "parentid" to 10)))
        "department/get" -> {
            val id = query.getValue("id").toInt()
            detail(id, if (id == 10) 1 else 10)
        }
        else -> ok("userlist" to when (query.getValue("department_id")) {
            "11" -> listOf(member("Jane.Doe", 1, 11, 12, 99), member("Disabled", 2, 11), member("Invited", 4, 11))
            "12" -> listOf(member("JANE.DOE", 1, 12, 11, 99), member("Exited", 5, 12))
            else -> emptyList()
        })
    }

    @Test fun `internal app reads direct rosters with four distinct activation outcomes`() {
        val pages = AtomicInteger()
        val view = readWeCom(fixture.call { pages.incrementAndGet() })
        assertEquals(paths.size, pages.get())
        assertEquals(1, tokenCalls.get())
        assertEquals(2, agentCalls.get())
        assertEquals(3, paths.count { it == "user/list" })
        assertEquals(setOf("11", "12"), view.groups.map { it.externalId }.toSet())
        assertTrue(view.groups.all { it.parentId.isEmpty() })
        val people = view.users.associateBy { it.subject }
        assertEquals(setOf("jane.doe", "disabled", "exited"), people.keys)
        assertEquals(setOf("11", "12"), people.getValue("jane.doe").groups)
        assertTrue(people.getValue("jane.doe").active)
        assertTrue(people.getValue("jane.doe").email.isEmpty())
        assertFalse(people.getValue("disabled").active)
        assertFalse(people.getValue("exited").active)
        assertEquals(setOf("invited"), view.pendingSubjects)
        assertEquals(setOf("10", "11", "12"), view.verifiedMembershipScopes)
        assertTrue("department:10" in view.scopeGrants.orEmpty())
        assertFalse(view.scopeGrants.orEmpty().any { "memberonly" in it })
    }

    @Test fun `individual or tag visibility cannot certify the whole department roster`() {
        alternateReply = { path, _ -> if (path == "agent/get") grants(11) else null }
        val view = readWeCom(fixture.call())
        assertEquals(setOf("11"), view.verifiedMembershipScopes)
        assertEquals(setOf("11", "12"), view.users.single { it.subject == "jane.doe" }.groups)
        assertTrue("department:11" in view.scopeGrants.orEmpty())
        assertFalse("department:12" in view.scopeGrants.orEmpty())
    }

    @Test fun `a verified corporate ancestor certifies the configured subtree and only the proven grant is carried forward`() {
        for (grant in listOf(30, 40)) {
            val visits = ConcurrentLinkedQueue<String>()
            nestedRoot(grant, 999) { path, query ->
                if (path == "department/get" && query["id"] in setOf("20","30","40","999")) visits.add(query.getValue("id"))
                null
            }
            val view = readWeCom(fixture.call())
            assertEquals(setOf("10","11","12"), view.verifiedMembershipScopes)
            assertEquals(setOf("department:$grant"), view.scopeGrants.orEmpty().filter { it.startsWith("department:") }.toSet())
            val chain = if (grant == 30) listOf("20") else listOf("20","30")
            assertEquals(chain + chain, visits.toList())
        }
        for (grant in listOf(1, 10, 20, 11)) {
            val outside = AtomicInteger()
            val allowed = if (grant == 11) intArrayOf(11) else intArrayOf(grant,999)
            nestedRoot(*allowed) { path, query ->
                if (path == "department/get" && query["id"] in setOf("20","30","40","999")) outside.incrementAndGet()
                null
            }
            val scopes = readWeCom(fixture.call()).verifiedMembershipScopes
            assertEquals(if (grant == 11) setOf("11") else setOf("10","11","12"), scopes)
            assertEquals(0, outside.get())
        }
    }

    @Test fun `only an optional ancestor permission denial leaves membership unknown and required reads still fail`() {
        val denial = mapOf("errcode" to 60011)
        nestedRoot(40, 11) { path, query -> if (path == "department/get" && query["id"] == "20") denial else null }
        val view = readWeCom(fixture.call())
        assertEquals(setOf("11"), view.verifiedMembershipScopes)
        assertFalse("department:40" in view.scopeGrants.orEmpty())
        assertTrue("department:11" in view.scopeGrants.orEmpty())
        assertEquals(3, view.users.size)
        for ((id, code) in listOf("20" to 60111, "20" to 60003, "11" to 60011)) {
            nestedRoot(40) { path, query -> if (path == "department/get" && query["id"] == id) mapOf("errcode" to code) else null }
            val failure = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
            assertEquals(503, failure.statusCode.value())
        }
    }

    @Test fun `changing ancestry or losing its proof while reading direct rosters aborts the entire snapshot`() {
        for (accessLost in listOf(false, true)) {
            val visits = AtomicInteger()
            nestedRoot(40) { path, query -> when {
                path != "department/get" -> null
                query["id"] == "20" && visits.incrementAndGet() == 2 ->
                    if (accessLost) mapOf("errcode" to 60011) else detail(20,31)
                query["id"] == "31" -> detail(31,40)
                else -> null
            } }
            val failure = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
            assertTrue(failure.reason.orEmpty().contains("tree changed"))
            assertEquals(2, visits.get())
        }
    }

    @Test fun `ancestor replies must match the requested identity and parent paths must be acyclic and bounded`() {
        for (parent in listOf(detail(99,30), detail(20,20), detail(20,11), detail(20,0))) {
            nestedRoot(40) { path, query -> if (path == "department/get" && query["id"] == "20") parent else null }
            assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        }
        val visits = AtomicInteger()
        nestedRoot(999) { path, query ->
            val id = query["id"]?.toIntOrNull() ?: 0
            if (path == "department/get" && id >= 20) {
                visits.incrementAndGet()
                detail(id, id + 1)
            } else null
        }
        val tooDeep = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        assertTrue(tooDeep.reason.orEmpty().contains("read limit"))
        assertEquals(32, visits.get())
    }

    @Test fun `prefer a usable permitted email and fall back to enterprise mail without requiring either`() {
        alternateReply = { path, query -> when {
            path != "user/list" -> null
            query["department_id"] != "11" -> ok("userlist" to emptyList<Any>())
            else -> ok("userlist" to listOf(
                member("primary",1,11) + mapOf("email" to "Primary@Example.org", "biz_mail" to "other@example.org"),
                member("fallback",1,11) + mapOf("email" to "N/A", "biz_mail" to "Work@Example.org"),
                member("hidden",1,11) + mapOf("biz_mail" to "HIDDEN@example.org"),
                member("unknown",1,11) + mapOf("email" to 17, "biz_mail" to "bad address")))
        } }
        val mail = readWeCom(fixture.call()).users.associate { it.subject to it.email }
        assertEquals(mapOf("primary" to "primary@example.org", "fallback" to "work@example.org",
            "hidden" to "hidden@example.org", "unknown" to ""), mail)
    }

    @Test fun `an unchanged application grant cannot mask a department moving after its roster was read`() {
        val trees = AtomicInteger()
        alternateReply = { path, _ -> if (path == "department/simplelist" && trees.incrementAndGet() == 2)
            ok("department_id" to listOf(mapOf("id" to 10, "parentid" to 1), mapOf("id" to 11, "parentid" to 10),
                mapOf("id" to 12, "parentid" to 11))) else null }
        val failure = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        assertTrue(failure.reason.orEmpty().contains("department tree changed"))
        assertEquals(3, paths.count { it == "user/list" })
        assertEquals(2, trees.get())
    }

    @Test fun `lost application or roster access aborts without promoting missing members to departures`() {
        alternateReply = { path, _ -> if (path == "agent/get" && agentCalls.get() == 2) grants(11) else null }
        val changed = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        assertTrue(changed.reason.orEmpty().contains("visibility changed"))
        for (code in listOf(60011, 60111)) {
            alternateReply = { path, query -> if (path == "user/list" && query["department_id"] == "12")
                mapOf("errcode" to code, "errmsg" to "private-user ${fixture.secret} $token") else null }
            val denied = assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
            assertEquals(503, denied.statusCode.value())
            for (credential in listOf("private-user", fixture.secret, token)) assertFalse(credential in denied.message.orEmpty())
        }
    }

    @Test fun `mismatched direct memberships and unknown status cannot produce a complete snapshot`() {
        val invalid = listOf(ok("userlist" to emptyList<Any>()), ok("userlist" to listOf(member("jane.doe", 1, 12))),
            ok("userlist" to listOf(member("jane.doe", 4, 11, 12))), ok("userlist" to listOf(member("jane.doe", 8, 11, 12))),
            ok("userlist" to listOf(member("jane.doe", "1", 11, 12))), ok("userlist" to listOf(member("jane.doe", 1, 11))))
        for (payload in invalid) {
            alternateReply = { path, query -> if (path == "user/list" && query["department_id"] == "12") payload else null }
            assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        }
    }

    @Test fun `rotates expired app token once and retries the vendors rate limit before accepting its roster`() {
        val attempts = AtomicInteger()
        alternateReply = { path, _ -> if (path != "department/simplelist") null else when (attempts.incrementAndGet()) {
            1 -> mapOf("errcode" to 42001)
            2 -> mapOf("errcode" to 45009)
            else -> null
        } }
        assertEquals(3, readWeCom(fixture.call()).users.size)
        assertEquals(2, tokenCalls.get())
        assertEquals(4, attempts.get())
        reset()
        alternateReply = { path, _ -> if (path == "agent/get") mapOf("errcode" to 40014) else null }
        assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        assertEquals(2, tokenCalls.get())
        reset()
        alternateReply = { path, _ -> if (path == "agent/get") mapOf("errcode" to 45009) else null }
        assertThrows(ResponseStatusException::class.java) { readWeCom(fixture.call()) }
        assertEquals(3, agentCalls.get())
    }
}
