package org.zooway.control.accounts

import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.access.operatorAllows
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import java.util.Base64
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*

internal class OperatorNavigationTest {
    private val mine = "/admin/me/navigation-preferences"
    private val site = "/admin/settings/site/navigation"
    private val session = "/admin/auth/session"

    @Test fun `only exact personal navigation methods are available to a pricing operator`() {
        val pricing = setOf("pricing")
        for (method in listOf("GET", "PUT")) {
            assertTrue(operatorAllows(pricing, mine, method))
            assertFalse(operatorAllows(pricing, "$mine/another", method))
            assertFalse(operatorAllows(pricing, site, method))
            assertTrue(operatorAllows(setOf("operations"), site, method))
        }
        for (method in listOf("POST", "HEAD", "DELETE", "PATCH")) {
            assertFalse(operatorAllows(pricing, mine, method))
            assertFalse(operatorAllows(setOf("operations"), site, method))
        }
    }

    @Test fun `defaults never overwrite explicit empties and stale revisions cannot overwrite either scope`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val id = UUID.fromString(http.user("nav-pricing"))
            http.provision(id.toString(), "nav-pricing", "pricing")
            val initial = http.login("nav-pricing")
            val token = initial["sessionToken"].asString()
            val otherDevice = http.login("nav-pricing")["sessionToken"].asString()
            val empty = pg.mapper.readTree("""{"revision":"0"}""")
            assertEquals(empty, initial["navigationPreferences"])
            assertEquals(empty, http.call(get(mine), token))
            assertEquals(http.call(get(site), http.root), initial["navigationDefaults"])
            http.call(get(mine), expected = 401)
            http.call(get(mine), http.accountsKey, expected = 401)
            http.call(get(site), token, expected = 403)
            http.call(put(site), token, """{"revision":"0"}""", 403)
            http.call(get(mine).param("userId", id.toString()), token, expected = 400)
            pg.db.update("""UPDATE operator_account SET preferences='{"another":"private"}' WHERE user_id=?""", id)
            pg.db.update("""UPDATE system_config SET value=value-'navigationDefaults' WHERE config_key='site'""")
            assertEquals(initial["navigationDefaults"], http.call(get(site), http.root))
            val publicBefore = http.call(get("/settings/site"))
            val siteBefore = pg.db.queryForMap("SELECT value-'navigationDefaults' AS other FROM system_config WHERE config_key='site'")
            val defaults = """{"revision":"0","pins":["pricing.cards","pricing.cards","pricing.teams"],
                "hidden":["pricing.teams"],"folds":{"pricing":true}}"""
            val saved = http.call(put(site), http.root, defaults)
            assertEquals("pricing.cards", saved["pins"].single().asString())
            assertEquals(saved, http.call(get(session), token)["navigationDefaults"])
            assertEquals(empty, http.call(get(session), token)["navigationPreferences"])
            http.call(put(site), http.root, defaults, 409)
            assertEquals(publicBefore, http.call(get("/settings/site")))
            assertEquals(siteBefore, pg.db.queryForMap("SELECT value-'navigationDefaults' AS other FROM system_config WHERE config_key='site'"))
            val custom = """{"revision":"0","pins":[],"hidden":[],"folds":{"pricing":false}}"""
            val edited = http.call(put(mine).header("X-Request-Id", "navigation-edit"), token, custom)
            assertTrue(edited["pins"].isEmpty)
            assertTrue(edited["hidden"].isEmpty)
            assertFalse(edited["folds"]["pricing"].booleanValue())
            assertEquals(edited, http.call(get(session), otherDevice)["navigationPreferences"])
            assertEquals(empty, http.call(get(mine), http.root))
            val conflict = http.call(put(mine).header(ACCEPT_LANGUAGE, "en"), otherDevice, defaults, 409)
            assertTrue(conflict["message"].asString().contains("another device"))
            val current = http.call(get(mine).header("X-Request-Id", "navigation-read"), otherDevice)
            assertEquals(edited, current)
            val rev = current["revision"].asString()
            val reset = http.call(put(mine), otherDevice,
                """{"revision":"$rev","pins":null,"resetFields":["hidden","folds"]}""")
            assertEquals(edited["pins"], reset["pins"])
            assertFalse(reset.has("hidden"))
            assertFalse(reset.has("folds"))
            assertNotEquals("0", reset["revision"].asString())
            assertEquals("private", pg.db.queryForObject("SELECT preferences->>'another' FROM operator_account WHERE user_id=?",
                String::class.java, id))
            assertEquals(2, pg.db.queryForObject("""SELECT count(*) FROM operator_audit WHERE user_id=? AND http_status=200
                AND route=? AND ((request_id='navigation-edit' AND action='operator.navigation_updated' AND target_id=?
                    AND summary->>'revision'=? AND NOT jsonb_exists(summary,'pins')) OR request_id='navigation-read')""",
                Int::class.java, id, mine, id.toString(), rev))
        }
    }

    @Test fun `invalid edits and a revoked forwarded identity leave preferences intact`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val token = http.root
            val original = http.call(get(mine), token)
            val invalid = listOf("""{"revision":"0","userId":"other"}""", """{"pins":[]}""",
                """{"revision":"0","hidden":["settings.site"]}""", """{"revision":"0","hidden":["dashboard"]}""",
                """{"revision":"0","folds":{"monitor":"false"}}""", """{"revision":"0","pins":["unknown"]}""",
                """{"revision":"0","pins":[],"resetFields":["pins"]}""")
            for (body in invalid) http.call(put(mine), token, body, 400)
            assertEquals(original, http.call(get(mine), token))
            val actor = http.credentials.lookup(WebAudience.ADMIN, credentialDigest(token))
            val forwarded = Base64.getUrlEncoder().withoutPadding().encodeToString(pg.mapper.writeValueAsBytes(actor))
            http.call(delete(session), token, expected = 204)
            http.call(get(mine).header(WebSession.HEADER, forwarded), http.service, expected = 401)
            http.call(get(session).header(WebSession.HEADER, forwarded), http.service, expected = 401)
            http.call(put(mine).header(WebSession.HEADER, forwarded), http.service, """{"revision":"0","pins":[]}""", 401)
        }
    }
}
