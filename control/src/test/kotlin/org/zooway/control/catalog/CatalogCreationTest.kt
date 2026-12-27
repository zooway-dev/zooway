package org.zooway.control.catalog

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders

internal class CatalogCreationTest {
    private class Admin(private val pg: PostgresFixture, login: String, scopes: Set<String> = setOf("catalog")) {
        private val operator = OperatorIdentity(UUID.randomUUID(), login, scopes)
        private val mvc = MockMvcBuilders.standaloneSetup(CatalogFixture(pg.db, pg.tx).admin(CatalogTokens(null, null)))
            .pageApi(pg.mapper).build()

        fun send(request: MockHttpServletRequestBuilder, body: String, code: Int = 200): String =
            mvc.perform(request.requestAttr(OperatorIdentity::class.java.name, operator)
                .contentType(APPLICATION_JSON).content(body)).andReturn().response.pageResult(pg.mapper, code)["message"].asString()
    }

    @Test
    fun `catalog HTTP bodies preserve omitted references and overrides and reject unauthorized prices`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val editor = Admin(pg, "catalog")
            val manager = Admin(pg, "manager", setOf("catalog", "pricing"))
            val model = "/admin/catalog/models/sample"
            val publication = "/admin/catalog/publications/sample"
            val price = """{"currency":"USD","cacheMiss":"0.200000000000000001","cacheHit":"0","output":"1"}"""
            manager.send(post(model), """{"vendorId":"moonshot","displayName":"Sample","category":"chat","purchaseReference":$price}""")
            editor.send(put(model), """{"purchaseReference":null,"version":"v2"}""")
            editor.send(put(model), """{"purchaseReference":{"cacheMiss":""}}""", 403)
            val invalid = manager.send(put(model).header(ACCEPT_LANGUAGE, "en"), """{"purchaseReference":{"currency":"XYZ"}}""", 400)
            assertTrue(invalid.contains("CNY or USD"))
            assertTrue(pg.db.queryForObject("""SELECT metadata->'purchaseReference'=?::jsonb AND version='v2'
                FROM catalog_model WHERE id='sample'""", Boolean::class.java, price)!!)
            editor.send(post(publication), """{"modelId":"sample","active":false,"badges":[],"lifecycle":"preview"}""")
            editor.send(put(publication), """{"badges":null,"lifecycle":null}""")
            assertTrue(pg.db.queryForObject("""SELECT metadata='{"badges":[],"lifecycle":"preview"}'::jsonb AND NOT active
                FROM catalog_publication WHERE public_model='sample'""", Boolean::class.java)!!)
        }
    }

    @Test
    fun `concurrent creates keep the first provider and advance the revision exactly once`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val first = Admin(pg, "first")
            val second = Admin(pg, "second")
            val path = "/admin/catalog/providers/shared"
            fun revision() = pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1", Long::class.java)!!
            fun provider() = pg.db.queryForMap("SELECT name,description FROM catalog_provider WHERE id='shared'")
            val before = revision()
            Executors.newSingleThreadExecutor().use { worker ->
                val pending = pg.tx.execute {
                    first.send(post(path), """{"name":"First","description":"Keep"}""")
                    val attempt = worker.submit<String> { second.send(post(path), """{"name":"Second"}""", 409) }
                    // Keep the winner uncommitted until the other connection is actually waiting on it.
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (pg.db.queryForObject("""SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted
                        AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))""", Boolean::class.java) != true) {
                        assertFalse(attempt.isDone || System.nanoTime() >= until, "Second create never waited for the first")
                        Thread.sleep(10)
                    }
                    attempt
                }!!
                assertTrue(pending.get(10, TimeUnit.SECONDS).contains("ID 已存在"))
            }
            assertEquals(mapOf("name" to "First", "description" to "Keep"), provider())
            assertEquals(before + 1, revision())
            second.send(put(path), """{"name":"Edited"}""")
            assertEquals(mapOf("name" to "Edited", "description" to "Keep"), provider())
            assertEquals(before + 2, revision())
        }
    }

    @Test
    fun `every editor reserves its own IDs including retired records and paths with slashes`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val admin = Admin(pg, "catalog")
            val rows = linkedMapOf(
                "vendors" to """{"name":"Vendor"}""",
                "providers" to """{"name":"Provider"}""",
                "models" to """{"vendorId":"a/b","category":"chat","displayName":"Model"}""",
                "endpoints" to """{"modelId":"a/b","providerId":"a/b","protocols":["openai-chat"]}""",
                "publications" to """{"modelId":"a/b","active":false}""",
            )
            for ((kind, body) in rows) {
                val path = "/admin/catalog/$kind/a/b"
                admin.send(post(path), body)
                val duplicate = post(path).header(ACCEPT_LANGUAGE, "en")
                assertTrue(admin.send(duplicate, body, 409).contains("ID already exists"))
            }
            // A valid create payload must not turn a probe or transform URL into a new endpoint.
            for (suffix in listOf("probe", "probe/receipt", "compat-transform")) {
                val id = "physical/$suffix"
                admin.send(post("/admin/catalog/endpoints/$id"), rows.getValue("endpoints"), 405)
                assertEquals(false, pg.db.queryForObject("SELECT EXISTS(SELECT FROM catalog_endpoint WHERE id=?)", Boolean::class.java, id))
            }
            val path = "/admin/catalog/vendors/a/b"
            admin.send(delete(path), "")
            admin.send(post(path), """{"name":"Duplicate","restore":true}""", 409)
            assertEquals(true, pg.db.queryForObject("SELECT deleted FROM catalog_vendor WHERE id='a/b'", Boolean::class.java))
            admin.send(put(path), """{"restore":true}""")
            assertEquals("Vendor", pg.db.queryForObject("SELECT name FROM catalog_vendor WHERE id='a/b' AND NOT deleted", String::class.java))
        }
    }
}
