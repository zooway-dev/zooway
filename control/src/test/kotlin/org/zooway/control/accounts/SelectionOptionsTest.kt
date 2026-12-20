package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogFixture
import org.zooway.control.catalog.CatalogPublication
import org.zooway.control.catalog.PublishedEndpoint
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*

internal class SelectionOptionsTest {
    private fun AdminHttp.team(name: String) = UUID.fromString(call(post("/admin/accounts/teams"), root,
        """{"name":"$name"}""", 201)["id"].asString())

    @Test fun `current contract and group restrict explicit grants without granting extra publications`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val team = http.team("Studio")
            val route = "/admin/accounts/teams/$team"
            val catalog = CatalogFixture(pg.db, pg.tx)
            val publication = CatalogPublication("kimi-k3", listOf(PublishedEndpoint("kimi-k3")))
            pg.db.update("INSERT INTO pricing_group(id) VALUES ('enterprise')")
            catalog.publications.save("group", publication.copy(groupIds = setOf("enterprise")))
            catalog.publications.save("not-granted", publication.copy(groupIds = setOf("enterprise")))
            catalog.publications.save("contract", publication.copy(contractTags = setOf("signed")))
            catalog.publications.save("other", publication.copy(contractTags = setOf("other")))
            catalog.publications.save("inactive", publication.copy(active = false))
            val grants = """{"models":["group","contract","other","inactive","legacy","deepseek-flash"]}"""
            http.call(put("$route/models"), http.root, grants, 204)
            fun detail() = http.call(get(route), http.root)
            val original = detail()
            assertEquals(setOf("group", "contract", "other", "inactive", "legacy", "deepseek-flash"),
                original["models"].values().map { it.asString() }.toSet())
            assertEquals(listOf("deepseek-flash", "legacy"), original["effectiveModels"].values().map { it.asString() })
            pg.db.update("""INSERT INTO pricing_team_terms(version_id,team_id,effective_at,group_id,tags)
                VALUES (?,?,now(),'enterprise',ARRAY['signed'])""", UUID.randomUUID(), team)
            val current = detail()
            assertEquals(original["models"], current["models"])
            assertEquals(listOf("contract", "deepseek-flash", "group", "legacy"),
                current["effectiveModels"].values().map { it.asString() })
            http.call(put("$route/models"), http.root, """{"models":[]}""", 204)
            assertTrue(detail()["effectiveModels"].isEmpty)
        }
    }

    @Test fun `member choices page active nonmembers without filtering the regular user directory`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val team = http.team("Studio")
            val other = http.team("Other")
            val admin = http.user("choice-admin")
            val disabled = http.user("choice-disabled")
            val former = http.user("choice-former")
            val peer = http.user("choice-peer")
            val route = "/admin/accounts/teams/$team/members"
            http.call(put("$route/$admin"), http.root, """{"teamAdmin":true}""", 204)
            http.call(put("$route/$former"), http.root, expected = 204)
            http.call(delete("$route/$former"), http.root, expected = 204)
            http.call(put("/admin/accounts/teams/$other/members/$peer"), http.root, expected = 204)
            pg.db.update("UPDATE account_user SET status='disabled',last_update_time=clock_timestamp() WHERE id=?",
                UUID.fromString(disabled))
            fun users(page: Int) = get("/admin/accounts/users").param("q", "CHOICE-")
                .param("page", page.toString()).param("size", "1")
            fun options(page: Int) = http.call(users(page).param("availableForTeam", team.toString()), http.root)
            assertEquals(4, http.call(users(1), http.root)["total"].asInt())
            val first = options(1)
            assertEquals(2, first["total"].asInt())
            assertEquals(former, first["items"].single()["id"].asString())
            assertEquals(peer, options(2)["items"].single()["id"].asString())
            val missing = get("/admin/accounts/users").param("page", "1").param("availableForTeam", UUID.randomUUID().toString())
            assertTrue(http.call(missing, http.root)["items"].isEmpty)
        }
    }

    @Test fun `key options restrict the team and owner before searching and paging masked names`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val team = http.team("Studio")
            val route = "/admin/accounts/teams/$team/key-options"
            val first = pg.apiKey(team)
            val last = pg.apiKey(team)
            val foreign = pg.apiKey(http.team("Other"))
            pg.db.update("UPDATE account_api_key SET name='Alpha',last_update_time=clock_timestamp() WHERE id=?", first)
            pg.db.update("UPDATE account_api_key SET name='Beta',key_prefix='Mask_%',last_update_time=clock_timestamp() WHERE id=?", last)
            pg.db.update("UPDATE account_api_key SET diagnostic=true,last_update_time=clock_timestamp() WHERE id=?", pg.apiKey(team))
            pg.db.update("UPDATE account_api_key SET playground=true,last_update_time=clock_timestamp() WHERE id=?", pg.apiKey(team))
            pg.db.update("UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp() WHERE id=?", pg.apiKey(team))
            pg.db.update("UPDATE account_api_key SET expires_at=now(),last_update_time=clock_timestamp() WHERE id=?", pg.apiKey(team))
            pg.db.update("""UPDATE account_user SET status='disabled',last_update_time=clock_timestamp()
                WHERE id=(SELECT user_id FROM account_api_key WHERE id=?)""", pg.apiKey(team))
            pg.db.update("""UPDATE account_member SET deleted=true,last_update_time=clock_timestamp()
                WHERE user_id=(SELECT user_id FROM account_api_key WHERE id=?)""", pg.apiKey(team))
            val editor = http.user("key-editor")
            http.provision(editor, "key-editor", "catalog")
            val token = http.login("key-editor")["sessionToken"].asString()
            http.call(post(route), token, "{}", 403)
            http.grant(editor, "accounts", true, http.root)
            fun options(body: String) = http.call(post(route), token, body)
            val page = options("""{"page":2,"size":1}""")
            assertEquals(2, page["total"].asInt())
            assertEquals(pg.mapper.readTree("""{"id":"$last","name":"Beta","prefix":"Mask_%"}"""), page["items"].single())
            assertEquals(first.toString(), options("""{"q":"ALPH"}""")["items"].single()["id"].asString())
            assertEquals(page["items"], options("""{"q":"mask_%"}""")["items"])
            assertEquals(page["items"], options("""{"q":"%"}""")["items"])
            assertEquals(page["items"], options("""{"q":"${last.toString().uppercase()}"}""")["items"])
            assertTrue(options("""{"q":"$foreign"}""")["items"].isEmpty)
            http.call(post(route), token, """{"page":0}""", 400)
            http.call(post(route), token, """{"size":201}""", 400)
            pg.db.update("UPDATE account_team SET expires_at=now(),last_update_time=clock_timestamp() WHERE id=?", team)
            assertTrue(options("{}")["items"].isEmpty)
        }
    }

    @Test fun `catalog filters apply before paging and batch preflight keeps disabled and pending native channels`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val catalog = CatalogFixture(pg.db, pg.tx)
            val source = CatalogPublication("kimi-k3", listOf(PublishedEndpoint("kimi-k3")))
            catalog.publications.save("pick-a", source)
            catalog.publications.save("pick-b", source)
            catalog.publications.save("pick-0", CatalogPublication("deepseek-flash", listOf(PublishedEndpoint("ds-flash"))))
            val batch = CatalogEndpoint("kimi-official", "kimi-k3", setOf("openai-batch"))
            catalog.items.endpoint("pick-a", batch)
            catalog.items.endpoint("pick-b", batch.copy(enabled = false))
            catalog.items.endpoint("pick-0", batch.copy(providerId = "openrouter"))
            catalog.items.endpoint("pick-1", batch.copy(modelId = "kimi-k3.1-pro"))
            catalog.items.endpoint("pick-2", batch.copy(protocols = setOf("openai-chat")))
            val publications = "/admin/catalog/publications"
            val endpoints = "/admin/catalog/endpoints"
            fun page(path: String, filter: String, value: String, number: Int) = http.call(get(path)
                .param("q", "PICK-").param(filter, value).param("page", number.toString()).param("size", "1"), http.root)
            val models = page(publications, "vendorId", "moonshot", 2)
            assertEquals(2, models["total"].asInt())
            assertEquals("pick-b", models["items"].single()["publicModel"].asString())
            val first = page(endpoints, "kimiBatchModelId", "kimi-k3", 1)
            assertEquals(2, first["total"].asInt())
            assertEquals("pick-a", first["items"].single()["id"].asString())
            assertEquals("pending", first["items"].single()["validationStatus"].asString())
            val second = page(endpoints, "kimiBatchModelId", "kimi-k3", 2)["items"].single()
            assertEquals("pick-b", second["id"].asString())
            assertFalse(second["enabled"].booleanValue())
            http.call(get(endpoints).param("vendorId", "moonshot"), http.root, expected = 400)
            http.call(get(publications).param("kimiBatchModelId", "kimi-k3"), http.root, expected = 400)
        }
    }

    @Test fun `pool endpoint choices follow the published protocol and save rejects a hidden candidate`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val catalog = CatalogFixture(pg.db, pg.tx)
            val chat = "openai-chat"
            val responses = "openai-responses"
            val ids = listOf("kimi-k3", "bl-kimi-k3", "unchecked")
            catalog.items.endpoint("unchecked", CatalogEndpoint("kimi-official", "kimi-k3", setOf(chat)))
            catalog.publications.save("pool-chat", CatalogPublication("kimi-k3", ids.map { PublishedEndpoint(it) },
                apiEndpoints = mapOf(chat to ids, responses to listOf("bl-kimi-k3"))))
            val route = "/admin/accounts/business-pools"
            fun choices(api: String) = get("$route/endpoints").param("publicModel", "pool-chat").param("api", api)
            val editor = http.user("pool-editor")
            http.provision(editor, "pool-editor", "accounts")
            val token = http.login("pool-editor")["sessionToken"].asString()
            http.call(choices(chat), token, expected = 403)
            http.grant(editor, "catalog", true, http.root)
            assertEquals(listOf("kimi-k3", "bl-kimi-k3"), http.call(choices(chat), token).values().map { it.asString() })
            assertEquals("bl-kimi-k3", http.call(choices(responses), token).single().asString())
            assertTrue(http.call(choices("openai-batch"), token).isEmpty)
            val id = UUID.randomUUID()
            val invalid = """{"publicModel":"pool-chat","api":"$responses","endpoints":["kimi-k3"]}"""
            http.call(put("$route/$id"), token, invalid, 400)
            val reverse = """{"publicModel":"pool-chat","api":"$chat","endpoints":["bl-kimi-k3","kimi-k3"]}"""
            http.call(put("$route/$id"), token, reverse, 204)
            assertEquals(listOf("bl-kimi-k3", "kimi-k3"), http.call(get(route), token).single()["endpoints"].values().map { it.asString() })
            catalog.items.endpoint("bl-kimi-k3", CatalogEndpoint(enabled = false))
            assertTrue(http.call(choices(responses), token).isEmpty)
            assertEquals("kimi-k3", http.call(choices(chat), token).single().asString())
        }
    }
}
