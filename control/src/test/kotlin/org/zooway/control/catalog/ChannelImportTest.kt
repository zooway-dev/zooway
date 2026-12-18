package org.zooway.control.catalog

import org.zooway.control.catalog.imports.ChannelImportRequest
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.catalog.ChannelImportController
import org.zooway.control.asTestOperator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest

internal class ChannelImportTest {
    @Test fun `out of order rows use real write checks and publish one complete revision`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val catalog = CatalogFixture(pg.db,pg.tx)
            val importer = ChannelImportController(catalog.importer(pg.mapper))
            val request = MockHttpServletRequest().asTestOperator()
            val model = pg.db.queryForObject("SELECT min(id) FROM catalog_model WHERE NOT deleted",String::class.java)
            fun endpoint(id: String, protocol: String, price: Boolean = false) = pg.mapper.readTree("""{"kind":"endpoint","id":"$id",
                "config":{"modelId":"$model","providerId":"imported","protocols":["$protocol"]}${if (price) ""","purchaseCardId":"absent" """ else ""}}""")
            val provider = pg.mapper.readTree("""{"kind":"provider","id":"imported","config":{"name":"Test","baseUrl":"https://provider.example"}}""")
            fun revision() = pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1",Long::class.java)!!
            val before = revision()
            val factoryApis = pg.db.queryForList("SELECT DISTINCT unnest(protocols) FROM catalog_endpoint ORDER BY 1",String::class.java)
            val factoryPreview = importer.importChannels(request,ChannelImportRequest(listOf(provider) + factoryApis.map { endpoint("copy-$it",requireNotNull(it)) }))
            assertTrue(factoryPreview.items.all { it.valid },factoryPreview.toString())
            val valid = listOf(endpoint("valid","openai-chat"),provider)
            val preview = importer.importChannels(request,ChannelImportRequest(valid))
            assertTrue(preview.items.all { it.valid })
            assertFalse(preview.applied)
            val invalid = importer.importChannels(request,ChannelImportRequest(valid+listOf(endpoint("typo","unknown"),endpoint("unpriced","openai-chat",true)),false))
            assertEquals(listOf(true,true,false,false),invalid.items.map { it.valid })
            assertTrue(invalid.items[3].error!!.contains("purchaseCardId"))
            assertEquals(before,revision())
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM catalog_provider WHERE id='imported'",Int::class.java))
            assertTrue(importer.importChannels(request,ChannelImportRequest(valid,false)).applied)
            assertEquals(before+1,revision())
            assertEquals("pending",pg.db.queryForObject("SELECT validation_status FROM catalog_endpoint WHERE id='valid'",String::class.java))
            assertFalse(importer.importChannels(request,ChannelImportRequest(valid,false)).applied)
            assertEquals(before+1,revision())
        }
    }
}
