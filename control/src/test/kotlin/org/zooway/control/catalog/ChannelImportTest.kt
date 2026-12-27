package org.zooway.control.catalog

import org.zooway.control.catalog.imports.ChannelImportRequest
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.catalog.ChannelImportController
import org.zooway.control.asTestOperator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class ChannelImportTest {
    @Test fun `a stale channel preview or publication cannot replace a more recent decision`() {
        PostgresFixture.dml().use { pg ->
            val catalog = CatalogFixture(pg.db, pg.tx)
            val importer = ChannelImportController(catalog.importer(pg.mapper))
            val request = MockHttpServletRequest().asTestOperator()
            val provider = "kimi-official"
            val model = catalog.listings.detail("endpoints", "kimi-k31-pro")["modelId"] as String
            val row = pg.mapper.readTree("""{"kind":"endpoint","id":"added",
                "config":{"modelId":"$model","providerId":"$provider","protocols":["openai-chat"]}}""")
            fun revision() = catalog.listings.detail("providers", provider)["catalogRevision"] as Long
            val preview = ChannelImportRequest(listOf(row), expectedRevision = revision())
            assertTrue(importer.importChannels(request, preview).items.single().valid)
            catalog.items.provider(provider, CatalogParty(baseUrl = "https://new.example"))
            val stale = assertThrows(ResponseStatusException::class.java) {
                importer.importChannels(request, preview.copy(dryRun = false))
            }
            assertEquals(409, stale.statusCode.value())
            assertTrue(importer.importChannels(request, preview.copy(dryRun = false, expectedRevision = revision())).applied)

            val publication = "example/chat"
            val first = PublishedEndpoint("kimi-k31-pro", true)
            val second = PublishedEndpoint("added", false)
            catalog.publications.save(publication, CatalogPublication(model, listOf(first), guestVisible = false, guestPriceMode = "NONE"),
                createOnly = true, expectedRevision = catalog.listings.detail("endpoints", "added")["catalogRevision"] as Long)
            fun detail() = catalog.listings.detail("publications", publication)
            val version = detail()["catalogRevision"] as Long
            val appended = CatalogPublication(endpoints = listOf(first, second))
            catalog.publications.save(publication, appended, expectedRevision = version)
            val conflict = assertThrows(ResponseStatusException::class.java) {
                catalog.publications.save(publication, CatalogPublication(endpoints = listOf(second)), expectedRevision = version)
            }
            assertEquals(409, conflict.statusCode.value())
            val saved = detail()
            assertEquals(listOf(first.copy(modelId = model), second.copy(modelId = model)), saved["endpoints"])
            assertEquals(false, saved["guestVisible"])
            assertEquals("NONE", saved["guestPriceMode"])
        }
    }

    @Test fun `out of order rows use real write checks and publish one complete revision`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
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
