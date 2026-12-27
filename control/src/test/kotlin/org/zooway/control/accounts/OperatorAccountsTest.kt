package org.zooway.control.accounts

import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.delegation.DIAGNOSTIC_AUTHORIZATION_PATH
import org.zooway.common.delegation.DIAGNOSTIC_OPERATOR_HEADER
import org.zooway.common.id.UuidV7
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.observability.TaskQueryController
import org.zooway.control.api.admin.routing.TaskConcurrencyAdminController
import org.zooway.control.taskconcurrency.TaskPermitRepo
import org.zooway.control.taskconcurrency.TaskPermitReviewManager
import org.zooway.control.taskconcurrency.TaskPermitReviewService
import org.zooway.control.tasks.TaskQuery
import org.zooway.control.accounts.management.TeamMembersQuery
import org.zooway.control.accounts.operator.NavigationManager
import org.zooway.control.accounts.operator.NavigationService
import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.api.admin.accounts.AccountAdminController
import org.zooway.control.api.admin.accounts.AdminSessionController
import org.zooway.control.api.admin.accounts.NavigationController
import org.zooway.control.api.admin.accounts.OperatorAdminController
import org.zooway.control.api.admin.accounts.OperatorBootstrapController
import org.zooway.control.api.admin.accounts.PersonalModelsController
import org.zooway.control.api.admin.accounts.TeamMembersController
import org.zooway.control.api.admin.accounts.UserLifecycleController
import org.zooway.control.api.admin.billing.PricingController
import org.zooway.control.api.admin.billing.WalletController
import org.zooway.control.api.admin.catalog.CatalogAdminController
import org.zooway.control.api.admin.catalog.OutboundAdminController
import org.zooway.control.api.admin.catalog.ProviderProbeController
import org.zooway.control.api.admin.catalog.RetryPoliciesController
import org.zooway.control.api.admin.catalog.SystemPromptPrefixController
import org.zooway.control.api.admin.platform.SiteSettingsController
import org.zooway.control.api.admin.routing.BusinessPoolAdminController
import org.zooway.control.api.internal.access.DiagnosticOperationsController
import org.zooway.control.api.portal.billing.TeamBillingListsController
import org.zooway.control.api.portal.catalog.CatalogDirectoryController
import org.zooway.control.api.portal.catalog.PortalPublicationController
import org.zooway.control.api.portal.catalog.PublicSiteController
import org.zooway.control.billing.reports.PostpaidQuery
import org.zooway.control.billing.reports.TeamBillingQuery
import org.zooway.control.billing.wallet.BillingAlertQuery
import org.zooway.control.billing.wallet.WalletQuery
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.catalog.CatalogAdministration
import org.zooway.control.catalog.CatalogDatabase
import org.zooway.control.catalog.CatalogOutboundSettings
import org.zooway.control.catalog.CatalogRetryPolicies
import org.zooway.control.catalog.EndpointDiagnostics
import org.zooway.control.catalog.SystemPromptPrefixes
import org.zooway.control.catalog.directory.ModelDirectory
import org.zooway.control.config.BillingAlertSettings
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.site.PersonalModelsQuery
import org.zooway.control.config.site.SiteManager
import org.zooway.control.config.site.SiteService
import org.zooway.control.diagnostics.EndpointProbeFacade
import org.zooway.control.diagnostics.EndpointProbeQuery
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.pricing.pricingAdmin
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import org.zooway.control.publishing.PortalNoticeRepo
import org.zooway.control.publishing.PortalPublications
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.referral.ReferralRepo
import org.zooway.control.reporting.OperatorAuditHistoryQuery
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode

internal class OperatorAccountsTest {
    internal class AdminHttp(val pg: PostgresFixture) {
        val catalogKey = UUID.randomUUID().toString()
        val accountsKey = UUID.randomUUID().toString()
        val service = UUID.randomUUID().toString()
        private val fixture = AccountFixture(pg.db, pg.tx)
        val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", accountsKey)
            .withProperty("control.accounts.service-token", service))
        val catalog = CatalogTokens(catalogKey, service)
        val provisioning = fixture.operatorAccounts
        private val settings = CatalogDatabase(pg.db, pg.tx)
        private val site = SiteService(SiteManager(SystemConfigRepo(pg.db), fixture.audit), PersonalModelsQuery(pg.db))
        private val navigation = NavigationService(NavigationManager(OperatorAccountRepo(pg.db), SystemConfigRepo(pg.db), fixture.audit))
        private val wallets = fixture.wallets
        private val postpaid = PostpaidQuery(pg.db)
        private val probes = EndpointProbeQuery(pg.db, pg.tx)
        private val preview = EndpointProbeFacade(probes, WalletQuery(pg.db), PricingQuery(pg.db))
        private val app = MockMvcBuilders.standaloneSetup(
            BusinessPoolAdminController(credentials, pg.businessPoolService()),
            OutboundAdminController(catalog, CatalogOutboundSettings(settings)), RetryPoliciesController(catalog, CatalogRetryPolicies(settings)),
            SystemPromptPrefixController(catalog, SystemPromptPrefixes(settings)),
            OperatorBootstrapController(credentials,provisioning), AdminSessionController(credentials, site, navigation),
            NavigationController(credentials, navigation),
            OperatorAdminController(credentials,provisioning,fixture.operatorQuery,OperatorAuditHistoryQuery(pg.reporting)),
            AccountAdminController(credentials, fixture.administration, fixture.pricingPreview),
            TaskQueryController(credentials, TaskQuery(pg.db)),
            TaskConcurrencyAdminController(credentials, TaskPermitReviewService(TaskPermitReviewManager(TaskPermitRepo(pg.db), pg.tx))),
            PersonalModelsController(credentials, site), SiteSettingsController(credentials, site), PublicSiteController(site, credentials),
            PricingController(credentials, pricingAdmin(pg.db,pg.tx), EndpointCostsQuery(pg.db)),
            WalletController(credentials, wallets.funding, wallets.admission, wallets.history,
                BillingAlertQuery(pg.db,BillingAlertSettings(Duration.ofHours(1),Duration.ofMinutes(1))), postpaid),
            TeamBillingListsController(credentials, TeamBillingQuery(pg.db, pg.mapper)),
            TeamMembersController(credentials, TeamMembersQuery(pg.db)),
            UserLifecycleController(fixture.lifecycle),
            CatalogAdminController(catalog, CatalogAdministration(CatalogDatabase(pg.db, pg.tx))), pg.portalAccount(credentials),
            CatalogDirectoryController(credentials, ModelDirectory(pg.db, pg.tx, PricingQuery(pg.db))),
            PortalPublicationController(credentials, PortalPublications(PortalNoticeRepo(pg.db))),
            ProviderProbeController(catalog, EndpointDiagnostics(settings), probes, preview),
            DiagnosticOperationsController(catalog, provisioning, EndpointDiagnostics(settings), preview),
        ).addMappedInterceptors(arrayOf("/admin/**", DIAGNOSTIC_AUTHORIZATION_PATH), OperatorAudit(credentials, catalog, fixture.audit)).pageApi(pg.mapper).build()
        val password = UUID.randomUUID().toString()
        private val initial = UUID.randomUUID().toString()
        val portalPassword = UUID.randomUUID().toString()

        fun call(request: MockHttpServletRequestBuilder, token: String? = null, body: String? = null, expected: Int = 200): JsonNode {
            if (token != null) request.header("Authorization", "Bearer $token")
            if (body != null) request.contentType("application/json").content(body)
            val result = app.perform(request).andReturn()
            val response = result.response
            if (!result.request.requestURI.orEmpty().startsWith("/internal/")) {
                val page = response.pageResult(pg.mapper, if (expected in 200..299) 200 else expected)
                return if (expected in 200..299) page["data"] else page
            }
            assertEquals(expected, response.status)
            return if (response.contentAsByteArray.isEmpty()) pg.mapper.nullNode() else pg.mapper.readTree(response.contentAsByteArray)
        }

        val root: String by lazy {
            call(post("/admin/auth/bootstrap"),accountsKey,"""{"login":"root","password":"$initial","portalPassword":"$portalPassword"}""",201)
            change("root")
            login("root")["sessionToken"].asString()
        }

        fun user(login: String) = call(post("/admin/accounts/users"), root,
            """{"login":"$login","password":"$portalPassword"}""", 201)["id"].asString()

        fun provision(id: String, login: String, scope: String) {
            call(post("/admin/accounts/operators"),root,"""{"userId":"$id","login":"$login","password":"$initial","permissions":["$scope"]}""",201)
            change(login)
        }

        private fun change(login: String) {
            val first = call(post("/admin/auth/login"),body="""{"login":"$login","password":"$initial"}""")
            assertTrue(first["passwordChangeRequired"].booleanValue())
            assertFalse(first.has("sessionToken"))
            call(post("/admin/auth/change-password"),body="""{"login":"$login","currentPassword":"$initial","newPassword":"$password"}""",expected=204)
        }

        fun grant(user: String, scope: String, enabled: Boolean, token: String, status: Int = 204) {
            call(put("/admin/accounts/operators/{user}/{scope}", user, scope), token, """{"enabled":$enabled}""", status)
        }

        fun login(login: String, status: Int = 200) =
            call(post("/admin/auth/login"), body = """{"login":"$login","password":"$password"}""", expected = status)
    }

    @Test fun `site presets follow the operator session but only operations can manage them`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val route = "/admin/settings/site/preset"
            val session = "/admin/auth/session"
            val publicSite = http.call(get("/settings/site"))
            assertFalse(publicSite.has("sitePreset"))
            assertEquals("", http.call(get(session), http.root)["sitePreset"].asString())
            http.call(get(route), expected = 401)
            val internal = """{"sitePreset":"internal"}"""
            val saved = http.call(put(route), http.root, internal)
            assertEquals(pg.mapper.readTree(internal), saved)

            val user = http.user("preset-reader")
            http.provision(user, "preset-reader", "audit")
            fun login() = http.login("preset-reader")["sessionToken"].asString()
            val token = login()
            assertEquals("internal", http.call(get(session), token)["sitePreset"].asString())
            http.call(get(route), token, expected = 403)
            http.call(put(route), token, """{"sitePreset":"full"}""", 403)
            http.grant(user, "operations", true, http.root)
            http.grant(user, "audit", false, http.root)
            assertEquals(saved, http.call(get(route), token))
            assertEquals(saved, http.call(put(route), token, "{}"))
            assertEquals(saved, http.call(put(route), token, """{"sitePreset":null}"""))
            val unknown = """{"sitePreset":"other"}"""
            val zh = http.call(put(route), token, unknown, 400)
            val en = http.call(put(route).header(ACCEPT_LANGUAGE, "en"), token, unknown, 400)
            assertTrue(zh["message"].asString().contains("恢复原布局"))
            assertTrue(en["message"].asString().contains("restore the original layout"))
            assertEquals(saved, http.call(get(route), token))

            val supply = """{"sitePreset":"b2b"}"""
            http.call(put(route).header("X-Request-Id", "preset-change"), token, supply)
            assertEquals("b2b", http.call(get(session), login())["sitePreset"].asString())
            val summary = pg.db.queryForObject("""SELECT summary::text FROM operator_audit
                WHERE request_id='preset-change' AND user_id=? AND http_status=200 AND action='site.preset_updated'
                AND target_type='platform_settings' AND target_id='1'""", String::class.java, UUID.fromString(user))
            assertEquals(pg.mapper.readTree(supply), pg.mapper.readTree(checkNotNull(summary)))
            assertEquals(publicSite, http.call(get("/settings/site")))
            assertEquals(publicSite, http.call(get("/admin/settings/site"), token))
            http.grant(user, "audit", true, http.root)
            http.grant(user, "operations", false, http.root)
            http.call(put(route), token, """{"sitePreset":""}""", 403)
            assertEquals("b2b", http.call(get(session), token)["sitePreset"].asString())
            http.call(put(route), http.root, """{"sitePreset":""}""")
            assertEquals("", http.call(get(session), token)["sitePreset"].asString())
            assertEquals(listOf("internal", "b2b", ""), pg.db.queryForList("""SELECT summary->>'sitePreset'
                FROM operator_audit WHERE action='site.preset_updated' ORDER BY id""", String::class.java))
        }
    }

    @Test fun `only new personal teams receive still eligible defaults and old grants never change`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val defaults = "/admin/accounts/teams/default-personal-models"
            val selection = """{"defaultPersonalModels":["deepseek-flash","deepseek-flash"]}"""
            val existing = http.call(post("/admin/accounts/teams"),http.root,"""{"name":"contract"}""",201)["id"].asString()
            http.call(put("/admin/accounts/teams/$existing/models"),http.root,"""{"models":["contract-only"]}""",204)
            fun existingGrants() = pg.db.queryForList("SELECT id, granted_models::text FROM account_team ORDER BY id")
            val before = existingGrants()
            val id = http.user("pricing-staff")
            http.provision(id,"pricing-staff","pricing")
            val staff = http.login("pricing-staff")["sessionToken"].asString()
            http.call(get(defaults),staff,expected=403)
            http.call(put(defaults),staff,selection,403)
            val costs = http.call(get("/admin/pricing/endpoint-costs").param("id","ds-flash"),staff).single()
            assertEquals("DEFAULT_ZERO", costs["priceSource"].asString())
            assertEquals("DeepSeek", costs["providerName"].asString())
            assertEquals("deepseek-flash", costs["upstreamModel"].asString())
            assertFalse(costs["batchOnly"].asBoolean())
            assertFalse(costs.has("apiKeyEnv") || costs.has("baseUrl") || costs.has("credentialMask"))
            assertTrue(costs["publicModels"].any { it.asString() == "deepseek-flash" })
            http.grant(id,"accounts",true,http.root)
            val initial = http.call(get(defaults),staff)
            assertTrue(initial["defaultPersonalModels"].isEmpty)
            assertTrue(initial["candidates"].single { it["publicModel"].asString()=="deepseek-flash" }["eligible"].booleanValue())
            val selected = http.call(put(defaults),staff,selection)["defaultPersonalModels"]
            assertEquals("deepseek-flash", selected.single().asString())
            assertEquals(selected,http.call(put(defaults),staff,"""{"defaultPersonalModels":null}""")["defaultPersonalModels"])
            http.call(put(defaults),staff,"""{"defaultPersonalModels":["deepseek-flash","unknown"]}""",400)
            assertEquals(selected,http.call(get(defaults),staff)["defaultPersonalModels"])
            assertEquals(before,existingGrants())

            val signup = PersonalSignupManager(TeamRepo(pg.db),WalletRepo(pg.db),ReferralRepo(pg.db))
            fun create(login: String): UUID {
                val user = UUID.fromString(http.user(login))
                return pg.tx.execute { signup.create(user,"same-name",null) }
            }
            fun grants(team: UUID) = pg.db.queryForList("SELECT unnest(granted_models) FROM account_team WHERE id=?", String::class.java, team)
            val first = create("first-customer")
            assertEquals(listOf("deepseek-flash"), grants(first))
            pg.db.update("UPDATE catalog_publication SET group_ids=ARRAY['contract'] WHERE public_model='deepseek-flash'")
            http.call(put(defaults),staff,selection,400)
            val excluded = create("other-customer")
            pg.db.update("UPDATE catalog_publication SET group_ids='{}',active=false WHERE public_model='deepseek-flash'")
            http.call(put(defaults),staff,selection,400)
            assertTrue(grants(create("retired-customer")).isEmpty())
            pg.db.update("UPDATE catalog_publication SET active=true WHERE public_model='deepseek-flash'")
            pg.db.update("UPDATE catalog_endpoint SET enabled=false WHERE id='ds-flash'")
            http.call(put(defaults),staff,selection,400)
            assertTrue(grants(create("disabled-customer")).isEmpty())
            pg.db.update("UPDATE catalog_endpoint SET enabled=true WHERE id='ds-flash'")
            assertTrue(grants(excluded).isEmpty())
            assertEquals(listOf("deepseek-flash"), grants(create("name-collision")))
            assertTrue(http.call(put(defaults),staff,"""{"defaultPersonalModels":[]}""")["defaultPersonalModels"].isEmpty)
            assertEquals(listOf("deepseek-flash"), grants(first))
            assertTrue(grants(create("empty-customer")).isEmpty())
        }
    }

    @Test fun `creating postpaid teams with or without a cap requires finance and supports explicit removal`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val id = http.user("accounts-staff")
            http.provision(id,"accounts-staff","accounts")
            val token = http.login("accounts-staff")["sessionToken"].asString()
            val path = "/admin/accounts/teams"
            val limit = "7.000000000000000001"
            val capped = """{"name":"credit","billingMode":"POSTPAID","currency":"CNY","creditLimit":"$limit"}"""
            val open = """{"name":"no-cap","billingMode":"POSTPAID","creditLimit":"-1"}"""
            http.call(post(path),token,capped,403)
            http.call(post(path),token,open,403)
            http.grant(id,"finance",true,http.root)
            val team = http.call(post(path),token,capped,201)["id"].asString()
            val wallet = "/admin/billing/wallets/$team"
            assertEquals(limit,http.call(get(wallet),token)["creditLimit"].asString())
            http.call(put(wallet),token,"""{"billingMode":"POSTPAID","creditLimit":null}""",204)
            assertEquals(limit,http.call(get(wallet),token)["creditLimit"].asString())
            http.call(put(wallet),token,"""{"creditLimit":"-1"}""",204)
            assertEquals("-1",http.call(get(wallet),token)["creditLimit"].asString())
            assertEquals("POSTPAID",http.call(post(path),token,open,201)["billingMode"].asString())
        }
    }

    @Test fun `team receivables separate posted charges adjustments archived net and idempotent receipts by currency`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val member = http.user("customer")
            val session = http.credentials.login("customer",http.portalPassword)
            val team = UUID.fromString(http.call(post("/admin/accounts/teams"),http.root,
                """{"name":"customer","billingMode":"PREPAID","currency":"CNY"}""",201)["id"].asString())
            val membership = "/admin/accounts/teams/$team/members/$member"
            val portal = "/account/teams/$team/wallet/postpaid"
            val admin = "/admin/billing/wallets/$team"
            http.call(get(portal),session,expected=404)
            http.call(put(membership),http.root,expected=204)
            val billed = UuidV7.create().toString()
            val prepaid = UuidV7.create().toString()
            val review = UuidV7.create().toString()
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,team_id,sale_currency,sale_status,sale_amount)
                VALUES (?,now(),?,'CNY','priced',2.000000000000000001),(?,now(),?,'CNY','priced',99),
                (?,now(),?,'USD','priced',1),(?,now(),?,'','missing_price',-1),(?,now(),?,'CNY','not_billable',-1),
                (?,now(),?,'CNY','wallet_above_reservation',-1)""",billed,team,prepaid,team,UuidV7.create().toString(),team,
                UuidV7.create().toString(),team,UuidV7.create().toString(),team,review,team)
            pg.db.update("UPDATE billing_request SET hold_team_id=?,hold_state='review',hold_wallet_backed=true WHERE request_id=?",team,review)
            pg.db.update("INSERT INTO billing_wallet_entry(team_id,kind,reference,amount) VALUES (?,'sale',?,-99)",team,prepaid)
            pg.db.update("""INSERT INTO billing_adjustment(id,request_id,attempt_id,currency,amount,reason,operator_id)
                VALUES (?,?,'','CNY',-0.5,'correction',?),(?,?,'upstream','CNY',100,'supplier',?)""",
                UuidV7.create(),billed,UUID.fromString(member),UuidV7.create(),billed,UUID.fromString(member))
            pg.db.update("""INSERT INTO billing_archived_receivable(team_id,currency,ledger_week,amount)
                VALUES (?,'CNY',date '2020-01-06',4.000000000000000002)""",team)
            http.call(put(admin),http.root,"""{"billingMode":"POSTPAID","creditLimit":"-1"}""",204)
            val receipt = "$admin/receipts/" + UuidV7.create()
            val payment = """{"currency":"CNY","amount":"1.000000000000000001","reason":"bank transfer"}"""
            repeat(2) { http.call(put(receipt),http.root,payment,204) }
            http.call(put("$admin/receipts/" + UuidV7.create()),http.root,
                """{"currency":"USD","amount":"2","reason":"advance transfer"}""",204)
            val totals = http.call(get("$admin/postpaid"),http.root)
            assertEquals(totals,http.call(get(portal),session))
            assertEquals(3,totals.size())
            val cny = totals.single { it["currency"].asString()=="CNY" }
            assertEquals("6.000000000000000003",cny["receivable"].asString())
            assertEquals("4.000000000000000002",cny["archivedNet"].asString())
            assertEquals("-0.5",cny["adjustment"].asString())
            assertEquals("1.000000000000000001",cny["received"].asString())
            assertEquals("4.500000000000000002",cny["outstanding"].asString())
            assertEquals(0,cny["pendingCount"].intValue())
            assertEquals(1,totals.single { it["currency"].asString()=="" }["pendingCount"].intValue())
            assertEquals("0",totals.single { it["currency"].asString()=="USD" }["outstanding"].asString())
            http.call(delete(membership),http.root,expected=204)
            http.call(get(portal),session,expected=404)
        }
    }

    @Test fun `legacy account lists stop at one thousand and large team details link to every member`() {
        PostgresFixture.dml().use { pg ->
            val http = AdminHttp(pg)
            val root = http.root
            // V1 seeds one operator, one user and one diagnostic team.
            fun addAccounts(first: Int, last: Int) {
                pg.db.update("""WITH users AS (
                    INSERT INTO account_user(id,login,password_hash)
                    SELECT gen_random_uuid(),'list-user-'||i,'' FROM generate_series(?,?) AS i RETURNING id,login
                    ) INSERT INTO operator_account(user_id,login,password_hash) SELECT id,login,'' FROM users""", first, last)
                pg.db.update("""INSERT INTO account_team(id,name)
                    SELECT gen_random_uuid(),'list-team-'||i FROM generate_series(?,?) AS i""", first, last)
            }
            addAccounts(1, 999)
            val team = pg.db.queryForObject("SELECT id FROM account_team WHERE name='list-team-1'", UUID::class.java)!!
            pg.db.update("INSERT INTO account_member(team_id,user_id) SELECT ?, id FROM account_user", team)
            val base = "/admin/accounts"
            val teamPath = "$base/teams/$team"
            val lists = listOf("$base/users", "$base/teams", "$base/operators")
            for (path in lists) {
                val rows = http.call(get(path), root)
                assertTrue(rows.isArray)
                assertEquals(1_000, rows.size())
            }
            val full = http.call(get(teamPath), root)
            assertEquals(1_000, full["members"].size())
            assertFalse(full.has("membersTruncated"))
            assertFalse(full.has("membersPageUrl"))

            addAccounts(1_000, 1_000)
            pg.db.update("INSERT INTO account_member(team_id,user_id) SELECT ?, id FROM account_user WHERE login='list-user-1000'", team)
            for (path in lists) {
                val message = http.call(get(path), root, expected = 400)["message"].asString()
                assertTrue("page" in message && "size" in message)
                val last = http.call(get(path).param("page","6").param("size","200"), root)
                assertEquals(1_001, last["total"].asInt())
                assertEquals(1, last["items"].size())
                if (path != "$base/operators") {
                    val row = last["items"].single()
                    val id = row["id"].asString().uppercase()
                    val found = http.call(get(path).param("page", "1").param("q", id), root)
                    assertEquals(1, found["total"].asInt())
                    assertEquals(row, found["items"].single())
                }
            }
            val detail = http.call(get(teamPath), root)
            assertEquals(full["id"], detail["id"])
            assertEquals(full["models"], detail["models"])
            assertTrue(detail["membersTruncated"].asBoolean())
            assertEquals("/admin/v1/api/accounts/teams/$team/members?page=1&size=50", detail["membersPageUrl"].asString())
            assertEquals(1_000, detail["members"].size())
            val rest = http.call(get("$teamPath/members").param("page","6").param("size","200"), root)
            assertEquals(1_001, rest["total"].asInt())
            val lastId = rest["items"].single()["id"]
            assertFalse(detail["members"].any { it["id"] == lastId })
        }
    }

    @Test fun `accounts search matches literal names before counting and paging and preserves creation ids`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val user = http.user("search-alpha")
            val team = http.call(post("/admin/accounts/teams"), http.root, """{"name":"Search-Alpha 上海%_+"}""", 201)
            pg.db.update("UPDATE account_user SET display_name='上海%_+' WHERE id=?", UUID.fromString(user))
            pg.db.update("""INSERT INTO account_user(id,login,password_hash,deleted) VALUES
                (gen_random_uuid(),'search-beta','',false),(gen_random_uuid(),'search-hidden','',true)""")
            pg.db.update("""INSERT INTO account_team(id,name,deleted) VALUES
                (gen_random_uuid(),'Search-Beta',false),(gen_random_uuid(),'Search-Hidden',true)""")
            for (resource in listOf("teams", "users")) {
                val path = "/admin/accounts/$resource"
                val id = if (resource == "teams") team["id"].asString() else user
                fun search(q: String, page: Int = 1) =
                    http.call(get(path).param("page", "$page").param("size", "1").param("q", q), http.root)
                val first = search("  ArCH- ")
                assertEquals(2, first["total"].asInt())
                assertEquals(id, first["items"].single()["id"].asString())
                val second = search("search-", 2)
                assertEquals(2, second["total"].asInt())
                val name = if (resource == "teams") "name" else "login"
                assertEquals("search-beta", second["items"].single()[name].asString().lowercase())
                val past = search("search-", 3)
                assertEquals(2, past["total"].asInt())
                assertTrue(past["items"].isEmpty)
                assertEquals(first["items"], search("上海")["items"])
                assertEquals(1, search("%_")["total"].asInt())
                assertEquals(0, search("hidden")["total"].asInt())
                assertEquals(0, search(id.take(10))["total"].asInt())
                assertEquals(http.call(get(path).param("page", "1").param("size", "1"), http.root), search("  "))
                http.call(get(path).param("page", "1").param("q", "x".repeat(255)), http.root, expected = 400)
            }
        }
    }

    @Test fun `sensitive detail enriches its GET once and deactivation blocks even a previously cached portal identity`() {
        PostgresFixture.open().use { pg ->
            val http = AdminHttp(pg)
            val user = http.user("profile-owner")
            val token = http.credentials.login("profile-owner", http.portalPassword)
            val session = http.credentials.lookup(WebAudience.PORTAL, credentialDigest(token))
            val projected = Base64.getUrlEncoder().withoutPadding().encodeToString(pg.mapper.writeValueAsBytes(session))
            fun projectedGet(path: String) = get(path).header(WebSession.HEADER, projected)
            val path = "/admin/accounts/users/{user}"
            assertEquals(user, http.call(projectedGet("/account/me"), http.service)["id"].asString())
            http.call(projectedGet("/account/keys"), http.service)
            http.call(projectedGet("/catalog/models"), http.service)

            // Catch a transient extra audit UPDATE inside PATCH/PUT even if their final action later overwrites it.
            pg.db.execute("""CREATE FUNCTION reject_internal_profile_view() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'user.viewed on an internal authorization read'; END; $$""")
            pg.db.execute("""CREATE TRIGGER check_profile_view AFTER UPDATE OF action ON operator_audit FOR EACH ROW
                WHEN (NEW.action='user.viewed' AND NEW.method<>'GET') EXECUTE FUNCTION reject_internal_profile_view()""")
            http.call(get(path, user).header("X-Request-Id", "profile-get"), http.root)
            http.call(patch(path, user).header("X-Request-Id", "profile-patch"), http.root, """{"displayName":"member"}""", 204)
            http.call(put("$path/status", user).header("X-Request-Id", "profile-disable"), http.root, """{"status":"disabled"}""", 204)
            http.call(projectedGet("/account/me"), http.service, expected=401)
            http.call(put("$path/status", user), http.root, """{"status":"active"}""", 204)
            for (route in listOf("/account/me", "/account/keys", "/catalog/models", "/catalog/models/any", "/announcements/active")) {
                http.call(projectedGet(route), http.service, expected=401)
            }
            http.call(delete("/account/session").header(WebSession.HEADER, projected), http.service, expected=401)
            http.call(get("/catalog/models"))
            http.call(get("/announcements/active"))
            http.call(get("/account/me"), token, expected=401)
            val fresh = http.credentials.login("profile-owner", http.portalPassword)
            assertEquals(user, http.call(get("/account/me"), fresh)["id"].asString())
            http.call(get("/account/keys"), fresh)
            assertEquals(listOf("user.viewed", "user.profile_updated", "user.disabled"), pg.db.queryForList("""SELECT action
                FROM operator_audit WHERE target_type='user' AND target_id=? AND request_id IN
                ('profile-get','profile-patch','profile-disable') AND http_status=200 ORDER BY id""", String::class.java, user))
            val limited = http.user("accounts-reader")
            http.provision(limited, "accounts-reader", "accounts")
            val limitedToken = http.login("accounts-reader")["sessionToken"].asString()
            http.call(get(path, limited).header("X-Request-Id", "profile-denied"), limitedToken, expected=403)
            assertEquals(listOf(""), pg.db.queryForList("SELECT action FROM operator_audit WHERE request_id='profile-denied' AND http_status=403",
                String::class.java))
        }
    }

    @Test fun `key impact reads complete one operator audit per authorized scope without key details`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val user = UUID.fromString(http.user("impact-owner"))
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'impact')", team)
            pg.db.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?)", team, user)
            val key = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_api_key(id,digest,name,key_prefix,team_id,user_id)
                VALUES (?,?,'private-name','masked-prefix',?,?)""", key, "a".repeat(64), team, user)
            http.call(get("/admin/accounts/keys/{keyId}/owner",key).header("X-Request-Id","key-owner"), http.root)
            val owner = pg.db.queryForMap("""SELECT action,target_type,target_id,team_id FROM operator_audit
                WHERE request_id='key-owner' AND method='GET' AND http_status=200""")
            assertEquals("api_key.owner_viewed", owner["action"])
            assertEquals("api_key", owner["target_type"])
            assertEquals(key.toString(), owner["target_id"])
            assertEquals(team, owner["team_id"])
            val path = "/admin/accounts/users/{userId}/key-impact"
            for (scope in listOf("account", "team")) {
                val request = get(path, user).header("X-Request-Id", "impact-$scope")
                if (scope == "team") request.param("teamId", team.toString())
                val data = http.call(request, http.root)
                assertEquals(scope, data["scope"].asString())
                assertEquals("private-name", data["keys"].values().single()["name"].asString())
                val row = pg.db.queryForMap("""SELECT action,target_type,target_id,team_id,summary::text
                    FROM operator_audit WHERE request_id=? AND method='GET' AND http_status=200""", "impact-$scope")
                assertEquals("user.key_impact_viewed", row["action"])
                assertEquals("user", row["target_type"])
                assertEquals(user.toString(), row["target_id"])
                assertEquals(if (scope == "team") team else UUID(0, 0), row["team_id"])
                assertEquals(pg.mapper.readTree("""{"scope":"$scope"}"""), pg.mapper.readTree(row["summary"] as String))
            }
            http.call(get(path, user).param("teamId", UUID.randomUUID().toString()).header("X-Request-Id", "impact-missing"),
                http.root, expected = 404)
            assertEquals(listOf(""), pg.db.queryForList("""SELECT action FROM operator_audit
                WHERE request_id='impact-missing' AND http_status=404""", String::class.java))
        }
    }

    @Test fun `operator roles apply to business routes and revoked sessions cannot revive after regrant`() {
        PostgresFixture.dml().use { pg ->
            val http = AdminHttp(pg)
            val id = http.user("operator")
            http.login("operator", 401)
            http.grant(id, "catalog", true, http.accountsKey, 401)
            http.provision(id, "operator", "catalog")
            val signed = http.login("operator")
            val token = signed["sessionToken"].asString()
            assertEquals(id, signed["userId"].asString())
            assertTrue(signed["catalog"].booleanValue())
            assertFalse(signed["accounts"].booleanValue())

            http.call(get("/admin/auth/session"), http.credentials.login("operator", http.portalPassword), expected = 401)
            http.call(get("/admin/auth/session"), http.service, expected = 401)
            http.call(get("/account/me"), token, expected = 401)
            http.call(get("/admin/catalog/vendors"), token)
            http.call(get("/admin/accounts/users"), token, expected = 403)
            for (path in listOf("/admin/accounts/users", "/admin/accounts/teams")) {
                http.call(get(path).param("page", "1").param("q", "operator"), token, expected = 403)
            }
            http.grant(id, "accounts", true, token, 403)
            http.grant(id, "accounts", true, http.root)
            http.grant(id, "catalog", false, http.root)
            http.call(get("/admin/catalog/vendors"), token, expected = 403)
            http.call(get("/admin/accounts/operators"), token, expected=403)
            http.grant(id, "accounts", false, http.root)
            http.call(get("/admin/auth/session"), token, expected = 401)
            http.grant(id, "accounts", true, http.root)
            http.call(get("/admin/auth/session"), token, expected = 401)
            val current = http.login("operator")["sessionToken"].asString()
            http.call(delete("/admin/auth/session"), current, expected = 204)
            http.call(get("/admin/accounts/users"), current, expected = 401)
        }
    }

    @Test fun `private diagnostics require the gateway and audit the named operator with catalog permission`() {
        PostgresFixture.dml().use { pg ->
            val http = AdminHttp(pg)
            val id = http.user("diagnostician")
            http.provision(id, "diagnostician", "audit")
            val session = http.login("diagnostician")["sessionToken"].asString()
            fun probe() = post(DIAGNOSTIC_AUTHORIZATION_PATH, "probe").param("target", "test-endpoint")
                .header(DIAGNOSTIC_OPERATOR_HEADER, "Bearer $session")

            http.call(probe(), session, expected = 401)
            http.call(post(DIAGNOSTIC_AUTHORIZATION_PATH, "probe").param("target", "test-endpoint"), http.service, expected = 401)
            http.call(probe(), http.service, expected = 403)
            http.grant(id, "catalog", true, http.root)
            http.call(probe().header("X-Request-Id", "diagnostic-granted"), http.service)
            val rows = http.call(auditPage(id), http.root)
            assertEquals(4, rows.size())
            assertEquals(1, rows.count { it["action"].asString() == "auth.login" })
            assertEquals(200, rows[0]["status"].intValue())
            assertEquals(403, rows[1]["status"].intValue())
            assertEquals("diagnostic-granted", rows[0]["requestId"].asString())
            assertTrue(rows[0]["target"].asString().contains("target=test-endpoint"))
            assertEquals("diagnostics.probe_authorized", rows[0]["action"].asString())
            assertEquals("endpoint", rows[0]["targetType"].asString())
            assertEquals("test-endpoint", rows[0]["targetId"].asString())
            assertFalse(rows[0].toString().contains(session))

            http.call(post(DIAGNOSTIC_AUTHORIZATION_PATH, "invoke").param("target", "public-model")
                .header(DIAGNOSTIC_OPERATOR_HEADER, "Bearer $session"), http.service)
            val invocation = http.call(auditPage(id), http.root).first()
            assertEquals("diagnostics.invoke_authorized", invocation.path("action").asString())
            assertEquals("diagnostic_target", invocation.path("targetType").asString())
            assertEquals("public-model", invocation.path("targetId").asString())
            assertEquals(setOf("keyId"), invocation.path("summary").propertyNames().toSet())
        }
    }

    @Test fun `audit includes accepted and rejected writes for the actual operator without capturing credentials or bodies`() {
        PostgresFixture.dml().use { pg ->
            val http = AdminHttp(pg)
            val first = http.user("first")
            val second = http.user("second")
            http.provision(first, "first", "catalog")
            http.provision(second, "second", "catalog")
            val token = http.login("first")["sessionToken"].asString()
            val peer = http.login("second")["sessionToken"].asString()
            val marker = "private body " + UUID.randomUUID()
            val vendor = """{"name":"vendor","description":"$marker"}"""
            val endpoint = "/admin/catalog/vendors/test"
            http.call(put(endpoint).header("X-Request-Id", "audit-first").header("X-User-Id", second), token, vendor, 204)
            http.call(put(endpoint), peer, vendor, 204)
            http.grant(first, "accounts", true, token, 403)

            val rows = http.call(auditPage(first), http.root)
            assertEquals(4, rows.size())
            assertEquals(1, rows.count { it["action"].asString() == "auth.login" })
            assertEquals(403, rows[0]["status"].intValue())
            assertEquals(200, rows[1]["status"].intValue())
            assertEquals("first", rows[1]["login"].asString())
            assertEquals("operator", rows[1]["actorType"].asString())
            assertEquals("audit-first", rows[1]["requestId"].asString())
            assertEquals("/admin/catalog/vendors/{*id}", rows[1]["route"].asString())
            assertFalse(rows.toString().contains(marker))
            assertFalse(rows.toString().contains(token))
            val next = http.call(auditPage(first).param("before", rows[0]["id"].longValue().toString()), http.root)
            assertEquals(rows[1]["id"], next.first()["id"])
            http.call(auditPage(first), peer, expected = 403)
        }
    }

    @Test fun `configuration writes record their operation and target without capturing prompt or credential text`() {
        PostgresFixture.dml().use { pg ->
            val http = AdminHttp(pg)
            val secretPrompt = "private-prompt-" + UUID.randomUUID()
            val pool = UUID.randomUUID().toString()
            fun check(request: MockHttpServletRequestBuilder, body: String?, action: String, type: String, target: String) {
                val requestId = UUID.randomUUID().toString()
                http.call(request.header("X-Request-Id", requestId), http.root, body, 204)
                val row = pg.db.queryForMap("SELECT action, target_type, target_id, summary::text FROM operator_audit WHERE request_id=?", requestId)
                assertEquals(listOf(action, type, target), listOf(row["action"], row["target_type"], row["target_id"]))
                assertFalse(row.toString().contains(secretPrompt))
                assertFalse(row.toString().contains(http.root))
                assertFalse(row.toString().contains("PRIVATE_PROXY_"))
            }
            val poolPath = "/admin/accounts/business-pools/$pool"
            check(put(poolPath), """{"publicModel":"deepseek-flash","api":"openai-chat","endpoints":["ds-flash"]}""",
                "business_pool.updated", "business_pool", pool)
            check(delete("$poolPath/routing"), null, "business_pool.routing_reset", "business_pool", pool)
            check(delete(poolPath), null, "business_pool.removed", "business_pool", pool)
            check(put("/admin/catalog/endpoints/ds-flash/compat-transform"), """{"stripFields":["response_format"]}""",
                "catalog.compat_updated", "endpoint", "ds-flash")
            check(put("/admin/catalog/chat-failover"), """{"defaultStatuses":[429,503],"endpointStatuses":{}}""",
                "catalog.chat_failover_updated", "chat_failover", "global")
            check(put("/admin/outbound/security"), """{"defaultUserAgent":"$secretPrompt","hideProviderInErrors":true}""",
                "catalog.outbound_security_updated", "outbound_security", "global")
            val transport = """{"upstreamHeaders":{"X-Tenant":"$secretPrompt"},"proxy":{"type":"http","host":"proxy.example",
                "port":8080,"usernameEnv":"PRIVATE_PROXY_USER","passwordEnv":"PRIVATE_PROXY_PASS"}}"""
            check(put("/admin/outbound/providers/deepseek-official"), transport,
                "catalog.outbound_transport_updated", "provider", "deepseek-official")
            check(put("/admin/outbound/endpoints/ds-flash"), transport,
                "catalog.outbound_transport_updated", "endpoint", "ds-flash")
            val prefix = "/admin/outbound/system-prompt-prefixes"
            check(put("$prefix/global"), """{"prefix":"$secretPrompt"}""", "catalog.system_prompt_prefix_updated", "system_prompt_prefix", "global")
            check(put("$prefix/endpoint").param("target", "ds-flash"), """{"prefix":"$secretPrompt"}""",
                "catalog.system_prompt_prefix_updated", "system_prompt_prefix", "endpoint:ds-flash")
            check(delete("$prefix/endpoint").param("target", "ds-flash"), null,
                "catalog.system_prompt_prefix_removed", "system_prompt_prefix", "endpoint:ds-flash")
        }
    }

    private fun auditPage(user: String) = get("/admin/accounts/operator-audit").param("userId", user)
        .param("from", Instant.now().minusSeconds(300).toString()).param("to", Instant.now().plusSeconds(1).toString())
}
