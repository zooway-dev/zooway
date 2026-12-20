package org.zooway.control.http

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.admin.pricing.PricingPreviewController
import org.zooway.control.api.portal.account.PageContractFixtureController
import org.zooway.control.asTestOperator
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import org.zooway.control.pricing.preview.PricingPreviewFacade
import org.zooway.control.pricing.preview.PricingPreviewQuery
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

internal class PageLanguageTest {
    @Test
    fun `negotiated errors and price explanations preserve page codes and publication names`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment()
                .withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
            val preview = PricingPreviewFacade(PricingPreviewQuery(pg.db, pg.tx, ControlDatabaseSettings("", "", "")),
                PricingQuery(pg.db), EndpointCostsQuery(pg.db))
            val mvc = MockMvcBuilders.standaloneSetup(PricingPreviewController(credentials, preview),
                PageContractFixtureController()).pageApi(pg.mapper).build()

            fun request() = get("/admin/pricing/preview").with { it.asTestOperator() }
            val invalid = mvc.perform(request().header(ACCEPT_LANGUAGE, "en")).andReturn().response
            assertEquals("Choose a team or a newly registered individual.", invalid.pageResult(pg.mapper, 400)["message"].asString())
            val missing = mvc.perform(get("/account/contract/param").header(ACCEPT_LANGUAGE, "en-US")).andReturn().response
            assertEquals("Missing required parameter quantity.", missing.pageResult(pg.mapper, 400)["message"].asString())
            val response = mvc.perform(request().header(ACCEPT_LANGUAGE, "zh;q=0.2,en;q=1")
                .param("targetMode", "new_personal_user").param("publicModel", "sample/alias")).andReturn().response
            val model = response.pageResult(pg.mapper).at("/data/models/0")
            assertEquals("sample/alias", model.path("publicModel").asString())
            assertEquals(listOf("Not a default model for new users", "This model is not published"),
                model.path("reasons").values().map { it.asString() })
            val fallback = mvc.perform(request()).andReturn().response
            assertEquals("请选择一个团队或新注册个人用户。", fallback.pageResult(pg.mapper, 400)["message"].asString())
        }
    }
}
