package org.zooway.control.config

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.access.ModelKeyHeaderService
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.checkin.CheckinManager
import org.zooway.control.checkin.CheckinRepo
import org.zooway.control.checkin.CheckinUpdate
import org.zooway.control.config.bootstrap.ControlBootstrapConfiguration
import org.zooway.control.config.site.PersonalModelsQuery
import org.zooway.control.config.site.SiteManager
import org.zooway.control.config.site.SitePresetUpdate
import org.zooway.control.config.site.SiteService
import org.zooway.control.config.site.SiteUpdate
import org.zooway.control.observability.dashboard.ExternalDashboard
import org.zooway.control.observability.dashboard.ExternalDashboardSettingsService
import org.zooway.control.referral.ReferralManager
import org.zooway.control.referral.ReferralRepo
import org.zooway.control.referral.ReferralUpdate
import java.math.BigDecimal
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.support.ResourcePropertySource
import org.springframework.mock.env.MockEnvironment

internal class SystemConfigTest {
    private fun startSite(config: SystemConfigRepo, name: String? = null) {
        val env = MockEnvironment()
        env.propertySources.addLast(ResourcePropertySource("classpath:org/zooway/control/control-defaults.properties"))
        if (name != null) env.setProperty("ZOOWAY_SITE_NAME", name)
        ControlBootstrapConfiguration().initializeSiteName(env, config).afterSingletonsInstantiated()
    }

    @Test fun `factory site adopts the default once and leaves other settings intact`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val probe = config.probeKey()
            val before = config.site()
            startSite(config)
            assertEquals(before + ("siteName" to "Zooway"), config.site())
            fun version() = pg.db.queryForObject("SELECT xmin::text FROM system_config WHERE config_key='site'", String::class.java)
            val first = version()
            startSite(config)
            assertEquals(first, version())
            assertEquals(probe, config.probeKey())
        }
    }

    @Test fun `unmarked names follow trimmed environment changes up to the length limit`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            startSite(config, "  团队 O'Reilly  ")
            assertEquals("团队 O'Reilly", config.site()["siteName"])
            val limit = "x".repeat(120)
            startSite(config, " $limit ")
            assertEquals(limit, config.site()["siteName"])
        }
    }

    @Test fun `an operator save wins against a concurrent startup and later restarts`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val site = SiteService(SiteManager(config, OperatorAuditRepo(pg.db)), PersonalModelsQuery(pg.db))
            startSite(config)
            overlap(pg, { site.save(SiteUpdate(siteName = "Studio")) }, { startSite(config, "Deployment") })
            assertEquals("Studio", site.site()["siteName"])
            startSite(config, "Overridden")
            assertEquals("Studio", site.site()["siteName"])
            assertFalse(site.site().containsKey("siteNameCustomized"))
        }
    }

    @Test fun `invalid initial names fail startup without storing the value`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val before = config.site()
            for (name in listOf("", "  ", "x".repeat(121), "a\nb")) {
                val failure = assertThrows(IllegalArgumentException::class.java) { startSite(config, name) }
                assertTrue(failure.message.orEmpty().contains("ZOOWAY_SITE_NAME"))
            }
            assertEquals(before, config.site())
        }
    }

    @Test fun `concurrent edits of public branding and key headers keep the other site values private and intact`() {
        PostgresFixture.dml().use { pg ->
            val settings = SystemConfigRepo(pg.db)
            val site = SiteService(SiteManager(settings, OperatorAuditRepo(pg.db)), PersonalModelsQuery(pg.db))
            val headers = ModelKeyHeaderService(settings, CatalogRevisionManager(pg.tx, ModelCatalogRepo(pg.db)))
            val links = ExternalDashboardSettingsService(settings)
            val probeKey = settings.probeKey()
            links.replace(listOf(ExternalDashboard("metrics", "Metrics", "grafana", "https://example.test/")))
            overlap(pg, { site.save(SiteUpdate(siteName = "Studio", siteSubtitle = "Local")) },
                { headers.update(ModelKeyHeaderService.Update(listOf("X-Access"))) })
            val visible = pg.tx.execute { site.save(SiteUpdate(siteSubtitle = "")) }
            assertEquals("Studio", visible["siteName"])
            assertEquals("", visible["siteSubtitle"])
            assertEquals(setOf("siteName","siteSubtitle","logoUrl","faviconUrl","footerText","termsUrl","privacyUrl",
                "supportUrl","hasSupportChannels"), visible.keys)
            assertEquals(false, visible["hasSupportChannels"])
            assertEquals(listOf("x-access"), headers.current().additionalHeaders)
            assertEquals("/gateway/", settings.baseUrl())
            assertEquals("metrics", links.list().single().path("id").asString())
            assertEquals(probeKey, settings.probeKey())
        }
    }

    @Test fun `tenant guide is opt-in and independent of support, site name and administrator preferences`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val site = SiteService(SiteManager(config, OperatorAuditRepo(pg.db)), PersonalModelsQuery(pg.db))
            val original = site.site().keys
            assertFalse("tenantGuideUrl" in original || "hideTenantGuide" in original)
            overlap(pg, { site.save(SiteUpdate(tenantGuideUrl = "/help", supportUrl = "/contact")) },
                { site.savePreset(SitePresetUpdate("b2b")) })
            startSite(config, "Deployment")
            assertEquals("Deployment", site.site()["siteName"])
            assertEquals("b2b", site.sitePreset())
            assertEquals("/help", site.save(SiteUpdate(siteSubtitle = "Team"))["tenantGuideUrl"])
            val hidden = site.save(SiteUpdate(hideTenantGuide = true, tenantGuideUrl = ""))
            assertEquals(original + setOf("tenantGuideUrl", "hideTenantGuide"), hidden.keys)
            assertEquals(true, hidden["hideTenantGuide"])
            assertEquals("/contact", hidden["supportUrl"])
            for (invalid in listOf("//host", "javascript:alert(1)", "/%2Fevil", "https://name@invalid.example")) {
                assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
                    site.save(SiteUpdate(hideTenantGuide = false, tenantGuideUrl = invalid))
                }
            }
            assertEquals(true, site.site()["hideTenantGuide"])
            val restored = site.save(SiteUpdate(hideTenantGuide = false))
            assertEquals(false, restored["hideTenantGuide"])
            assertEquals("", restored["tenantGuideUrl"])
            assertEquals("b2b", site.sitePreset())
        }
    }

    @Test fun `a legacy solo site keeps its preset but new sites and stale editors cannot select it`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val site = SiteService(SiteManager(config, OperatorAuditRepo(pg.db)), PersonalModelsQuery(pg.db))
            val solo = SitePresetUpdate("solo")
            fun rejectSolo() {
                val failure = assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { site.savePreset(solo) }
                assertEquals(400, failure.statusCode.value())
            }
            rejectSolo()
            assertEquals("", site.sitePreset())
            config.patchSite(mapOf("sitePreset" to "solo"))
            startSite(config)
            site.save(SiteUpdate(siteSubtitle = "Existing installation"))
            assertEquals("solo", site.sitePreset())
            assertEquals("solo", site.savePreset(solo))
            site.savePreset(SitePresetUpdate("b2b"))
            rejectSolo()
            assertEquals("b2b", site.sitePreset())
            assertEquals("Existing installation", site.site()["siteSubtitle"])
        }
    }

    @Test fun `a preset edit preserves branding and concurrent site updates across restarts`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val site = SiteService(SiteManager(config, OperatorAuditRepo(pg.db)), PersonalModelsQuery(pg.db))
            fun otherFields() = pg.db.queryForObject("""SELECT (value - 'sitePreset')::text FROM system_config
                WHERE config_key='site'""", String::class.java)
            val initial = otherFields()
            assertEquals("", site.sitePreset())
            site.savePreset(SitePresetUpdate("b2c"))
            // The full JSON includes the probe key. Keep it out of any failure output.
            assertTrue(initial == otherFields())
            startSite(config, "Deployment")
            assertEquals("Deployment", site.site()["siteName"])
            assertEquals("b2c", site.sitePreset())

            overlap(pg, { site.save(SiteUpdate(siteName = "Studio")) }, { site.savePreset(SitePresetUpdate("full")) })
            assertEquals("full", site.sitePreset())
            overlap(pg, { site.savePreset(SitePresetUpdate("internal")) }, { site.save(SiteUpdate(siteSubtitle = "Local")) })
            assertEquals("internal", site.sitePreset())
            assertEquals("Local", site.site()["siteSubtitle"])
            val customized = otherFields()
            site.savePreset(SitePresetUpdate(""))
            assertTrue(customized == otherFields())
            startSite(config, "Another deployment")
            assertEquals("Studio", site.site()["siteName"])
            assertEquals("", site.sitePreset())

            config.patchSite(mapOf("sitePreset" to "future"))
            assertEquals("", site.savePreset(SitePresetUpdate(null)))
            assertEquals("future", config.sitePreset())
        }
    }

    @Test fun `concurrent policy edits preserve decimal caps and checkin display scale`() {
        PostgresFixture.dml().use { pg ->
            val config = SystemConfigRepo(pg.db)
            val audit = OperatorAuditRepo(pg.db)
            val referrals = ReferralManager(config, audit)
            val checks = CheckinManager(CheckinRepo(pg.db), ReferralRepo(pg.db), TeamRepo(pg.db), WalletRepo(pg.db), config, audit)
            val first = BigDecimal("987654321098765432109876.123456789012345678")
            val last = first + BigDecimal("0.000000000000000001")
            val rate = BigDecimal("0.123456789012")
            overlap(pg, { referrals.save(ReferralUpdate(perOrderCap = first, lifetimeCap = last)) },
                { referrals.save(ReferralUpdate(enabled = true, rate = rate)) })
            pg.tx.executeWithoutResult {
                checks.save(CheckinUpdate(minAmount = BigDecimal("1234567890123456.7800"), maxAmount = BigDecimal("1234567890123456.79")))
            }
            val policy = referrals.policy()
            assertTrue(policy.enabled)
            assertEquals(rate, policy.rate)
            assertEquals(first, policy.perOrderCap)
            assertEquals(last, policy.lifetimeCap)
            assertEquals("1234567890123456.7800", checks.policy().view()["minAmount"])
            assertEquals("1234567890123456.79", checks.policy().view()["maxAmount"])
            assertEquals(listOf("number","number"), pg.db.queryForList("""SELECT jsonb_typeof(coalesce(value->'minAmount',value->'rate'))
                FROM system_config WHERE config_key IN ('checkin_policy','referral_policy')""", String::class.java))
        }
    }

    // Commit the first edit only once PostgreSQL shows the second writer waiting for it.
    private fun overlap(pg: PostgresFixture, first: () -> Unit, second: () -> Unit) {
        Executors.newSingleThreadExecutor().use { worker ->
            val waiting = pg.tx.execute {
                first()
                val edit = worker.submit { pg.tx.executeWithoutResult { second() } }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (pg.db.queryForObject("""SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted
                    AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))""", Boolean::class.java) != true) {
                    check(!edit.isDone && System.nanoTime() < deadline) { "Second write did not wait for the first edit" }
                    Thread.sleep(10)
                }
                edit
            }!!
            waiting.get(10, TimeUnit.SECONDS)
        }
    }
}
