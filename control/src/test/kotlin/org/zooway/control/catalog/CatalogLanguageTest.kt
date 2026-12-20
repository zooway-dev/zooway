package org.zooway.control.catalog

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.portal.catalog.CatalogDirectoryController
import org.zooway.control.asTestOperator
import org.zooway.control.catalog.directory.ModelDirectory
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.pricing.PricingQuery
import java.util.PropertyResourceBundle
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode

internal class CatalogLanguageTest {
    @Test
    fun `every factory vendor title and description has one English label`() {
        val factory = FactoryCatalog.load()
        val english = requireNotNull(javaClass.getResourceAsStream("/db/catalog/factory-2026-11_en.properties"))
            .bufferedReader(Charsets.UTF_8).use { PropertyResourceBundle(it) }
        val keys = factory.vendors.map { "vendor.${it[0]}" } +
            factory.providers.map { "provider.${it[0]}" } +
            factory.models.flatMap { listOf("model.${it[0]}.displayName", "model.${it[0]}.description") }
        assertEquals(keys.toSet(), english.keySet())
        for (key in keys) {
            val text = english.getString(key)
            assertTrue(text.isNotBlank() && text.none { it in '\u4e00'..'\u9fff' || it == '{' || it == '}' }, key)
        }
    }

    private class Directory(private val pg: PostgresFixture) {
        private val admin = UUID.randomUUID().toString()
        private val service = UUID.randomUUID().toString()
        private val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment()
            .withProperty("control.accounts.admin-token", admin).withProperty("control.accounts.service-token", service))
        private val mvc = MockMvcBuilders.standaloneSetup(
            CatalogDirectoryController(credentials, ModelDirectory(pg.db, pg.tx, PricingQuery(pg.db))),
            CatalogFixture(pg.db, pg.tx).admin(CatalogTokens(admin, service)))
            .pageApi(pg.mapper).build()

        init {
            pg.db.update("""UPDATE catalog_endpoint SET enabled=true,validation_status='passed',approved_protocols=protocols
                WHERE model_id IN ('qwen3.8-flash','wan3.0-video','qwen3.8-max-0902')""")
            pg.db.update("""UPDATE catalog_publication SET active=true,guest_visible=public_model<>'qwen3.8-max-0902'
                WHERE model_id IN ('qwen3.8-flash','wan3.0-video','qwen3.8-max-0902')""")
        }

        fun invalidSort(language: String): String {
            val request = get("/catalog/models").param("sort", "invalid").header(ACCEPT_LANGUAGE, language)
            return mvc.perform(request).andReturn().response.pageResult(pg.mapper, 400)["message"].asString()
        }

        fun read(path: String, q: String? = null, language: String? = "en", page: Int? = null): JsonNode {
            val request = get(path)
            if (language != null) request.header(ACCEPT_LANGUAGE, language)
            if (q != null) request.param("q", q)
            if (page != null) request.param("page", page.toString()).param("size", "1").param("vendorId", "alibaba")
            if (path.startsWith("/admin/")) request.with { it.asTestOperator() }
            return mvc.perform(request).andReturn().response.pageResult(pg.mapper)["data"]
        }
    }

    @Test
    fun `model list errors identify the affected settings without changing the page code`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val directory = Directory(pg)
            assertEquals("模型列表的分页、上下文长度或排序参数无效。", directory.invalidSort("zh-CN"))
            assertEquals("Invalid catalog page, context or sort", directory.invalidSort("en"))
        }
    }

    @Test
    fun `English labels drive filtering before pagination and preserve authorized publication names`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val directory = Directory(pg)
            val first = directory.read("/catalog/models", "ALIBABA", page = 0)
            assertEquals(3, first["total"].asInt())
            assertEquals(1, first["items"].size())
            val vendor = first["facets"]["vendors"].values().single()
            assertEquals("alibaba", vendor["id"].asString())
            assertEquals("Alibaba", vendor["name"].asString())
            assertEquals(3, vendor["count"].asInt())
            val card = first["items"][0]
            assertEquals("qwen3.8-flash", card["publicModel"].asString())
            assertEquals("Qwen 3.8 Flash", card["displayName"].asString())
            assertEquals(vendor["name"], card["vendor"]["name"])
            assertEquals(card, directory.read("/catalog/models", "code repositories")["items"].values().single())
            assertEquals(card, directory.read("/catalog/models/qwen3.8-flash"))
            val alias = directory.read("/catalog/models", "0902 Snapshot")["items"].values().single()
            assertEquals("qwen3.8-max-2026-09-02", alias["publicModel"].asString())
            assertEquals("Qwen 3.8 Max · 0902 Snapshot", alias["displayName"].asString())
            assertTrue(alias["aliases"].isEmpty)
            assertEquals(alias, directory.read("/catalog/models/qwen3.8-max-2026-09-02"))
            val raw = directory.read("/catalog/models/qwen3.8-flash", language = null)
            assertEquals("千问 3.8 Flash", raw["displayName"].asString())
            assertEquals("阿里巴巴", raw["vendor"]["name"].asString())
            assertEquals(raw, directory.read("/catalog/models/qwen3.8-flash", language = "zh-CN"))
        }
    }

    @Test
    fun `provider search uses exact factory names and never translates a renamed provider`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val directory = Directory(pg)
            val path = "/admin/catalog/providers"
            val original = directory.read(path, "Model Studio")["items"].values().single()
            assertEquals("阿里云百炼（北京）", original["name"].asString())
            assertEquals("Alibaba Cloud Model Studio (Beijing)", original["localized"]["name"].asString())
            val ark = directory.read(path, "Volcengine")["items"].values().single()
            assertEquals("Volcengine Ark (Beijing)", ark["localized"]["name"].asString())
            assertEquals("火山方舟（北京）", directory.read(path, "方舟", "zh-CN")["items"][0]["name"].asString())
            pg.db.update("UPDATE catalog_provider SET name='专用渠道', last_update_time=now() WHERE id='bailian-beijing'")
            assertEquals(0, directory.read(path, "Model Studio")["total"].asInt())
            val custom = directory.read(path, "专用渠道")["items"].values().single()
            assertEquals("专用渠道", custom["localized"]["name"].asString())
        }
    }

    @Test
    fun `operator edits override individual fields and localized names never replace writable data`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val directory = Directory(pg)
            val admin = directory.read("/admin/catalog/models", "Qwen 3.8 Flash")["items"].values().single()
            assertEquals("千问 3.8 Flash", admin["displayName"].asString())
            assertEquals("Qwen 3.8 Flash", admin["localized"]["displayName"].asString())
            assertEquals("阿里巴巴", admin["vendorName"].asString())
            assertEquals("Alibaba", admin["localized"]["vendorName"].asString())
            val vendor = directory.read("/admin/catalog/vendors", "Alibaba")["items"].values().single()
            assertEquals("阿里巴巴", vendor["name"].asString())
            assertEquals("Alibaba", vendor["localized"]["name"].asString())
            pg.db.update("""INSERT INTO catalog_model(id,vendor_id,model_code,display_name,category,description)
                SELECT 'custom-copy',vendor_id,'custom-copy',display_name,category,description
                FROM catalog_model WHERE id='qwen3.8-flash'""")
            val copy = directory.read("/admin/catalog/models/custom-copy")
            assertEquals(admin["displayName"], copy["localized"]["displayName"])
            assertEquals(admin["description"], copy["localized"]["description"])
            pg.db.update("UPDATE catalog_model SET display_name='工作室助手' WHERE id='qwen3.8-flash'")
            pg.db.update("UPDATE catalog_model SET description='自定视频简介' WHERE id='wan3.0-video'")
            pg.db.update("UPDATE catalog_vendor SET name='运营自定' WHERE id='alibaba'")
            val chat = directory.read("/catalog/models", "code repositories")["items"].values().single()
            assertEquals("工作室助手", chat["displayName"].asString())
            assertEquals("运营自定", chat["vendor"]["name"].asString())
            val video = directory.read("/catalog/models", "自定视频简介")["items"].values().single()
            assertEquals("Wan 3.0 Video", video["displayName"].asString())
            assertEquals("自定视频简介", video["description"].asString())
            for (stale in listOf("Alibaba", "Qwen 3.8 Flash", "animated storyboards")) {
                assertEquals(0, directory.read("/catalog/models", stale)["total"].asInt(), stale)
            }
        }
    }
}
