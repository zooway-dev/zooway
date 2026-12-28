package org.zooway.control.pricing.preview

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.zooway.common.id.UuidV7
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.control.PostgresFixture
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.pricing.*
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import java.math.BigDecimal
import java.time.Instant

internal class PurchaseGapTest {
    @Test fun `the same card follows the actual Seedream model rather than the provisioned endpoint name`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val team = UuidV7.create()
            pg.db.update("""INSERT INTO account_team(id,name,granted_models,billing_mode)
                VALUES (?,'image shop',ARRAY['flash','layers'],'POSTPAID')""", team)
            val prices = pricingAdmin(pg.db, pg.tx)
            prices.card("tiered", CardVersion("CNY", Rates(native = mapOf(
                "imageOutput" to BigDecimal.ZERO, "imageOutput.2610000px" to BigDecimal.ZERO))))
            for ((name, model) in mapOf("flash" to SEEDREAM_FLASH, "layers" to SEEDREAM_55)) {
                pg.db.update("""INSERT INTO catalog_endpoint(id,provider_id,model_id,provider_endpoint_id,protocols,
                    enabled,validation_status,approved_protocols)
                    VALUES (?,'volcengine-ark-beijing',?,'ep-example',ARRAY['ark-images'],true,'passed',ARRAY['ark-images'])""", name, model)
                prices.setMediaLimits(name, "ark-images", MediaPrepaidLimits(1,1,null,null,false))
                pg.db.update("INSERT INTO catalog_publication(public_model,model_id,active) VALUES (?,?,true)",name,model)
                pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote,route_order)
                    VALUES (?,?,?,true,0)""", name,name,model)
                prices.endpoint(name,"PURCHASE",EndpointVersion(cardId = "tiered"))
            }
            val now = Instant.now()
            val costs = EndpointCostsQuery(pg.db)
            val missing = listOf("imageInput", "imageOutput.4630000px")
            val rows = costs.costs(null, now).associateBy { it["endpointId"] }
            assertEquals(emptyList<Any>(), rows.getValue("flash")["purchaseGaps"])
            assertEquals(listOf(EndpointCostsQuery.Gap("layers","ark-images",missing)),rows.getValue("layers")["purchaseGaps"])
            val lookup = PricingPreviewQuery(pg.db, pg.tx, ControlDatabaseSettings("", "", ""))
            val preview = PricingPreviewFacade(lookup, PricingQuery(pg.db), costs).preview(PricingPreviewInput(team, at=now))
            val gaps = preview.models.associate { it.publicModel to it.apis.single().endpoints.single().missingPurchaseRates }
            assertEquals(mapOf("flash" to emptyList<String>(), "layers" to missing), gaps)
            pg.db.update("UPDATE catalog_endpoint SET provider_endpoint_id='ep-replaced',last_update_time=clock_timestamp() WHERE id='layers'")
            assertEquals(listOf(EndpointCostsQuery.Gap("layers","ark-images",listOf("imageOutput.4630000px"))),
                costs.costs("layers", Instant.now()).single()["purchaseGaps"])
        }
    }

    @Test fun `Ark reports the active tariff and only requires video input if configured`() {
        val ark = PurchaseTarget("volcengine-ark-beijing",SEEDREAM_FLASH)
        val zero = BigDecimal.ZERO
        val pixels = Rates(native = seedreamTiers.associate { "imageOutput.${it}px" to zero })
        assertEquals(listOf("imageOutput"),ark.missing(pixels,"ark-images"))
        assertEquals(emptyList<String>(),ark.copy(model = SEEDREAM_55).missing(pixels,"ark-images"))
        val video = Rates(native = mapOf("videoOutputTokens.withoutVideo" to zero))
        assertEquals(listOf("videoOutputTokens.withoutVideo"),
            ark.missing(Rates(native = mapOf("videoOutputTokens.withVideo" to zero)),"ark-video"))
        assertTrue(ark.missing(video,"ark-video").isEmpty())
        val withVideo = ark.copy(limits = mapOf("ark-video" to MediaPrepaidLimits(null,0,30,1_000_000L,true)))
        assertEquals(listOf("videoOutputTokens.withVideo"),withVideo.missing(video,"ark-video"))
        val tiers = listOf("flex","fast","scale").flatMap { tier ->
            listOf("$tier.cacheHit", "$tier.cacheMiss", "$tier.output")
        }.associateWith { zero }
        val text = Rates(zero,zero,zero,native = tiers - "fast.output")
        assertEquals(listOf("fast.output"),ark.missing(text,"openai-chat"))
        assertTrue(ark.copy(provider = "kimi-official").missing(text,"openai-chat").isEmpty())
    }

    @Test fun `each image protocol selects its own output size and both Qwen input buckets remain independent`() {
        val api = "dashscope-image-async"
        val one = "imageOutput.qima_output_1k"
        val two = "imageOutput.qima_output_2k"
        val input = "imageInput.qima_input_2k"
        val rates = Rates(native = mapOf(one to BigDecimal.ZERO, "imageInput.qima_input_1k" to BigDecimal.ZERO))
        val target = PurchaseTarget("bailian", "bailian/qwen-image-3.0", mapOf(
            api to MediaPrepaidLimits(1,1,null,null,false,"1500x1500",null),
            "openai-images" to MediaPrepaidLimits(1,0,null,null,false,"1501x1500",null)))
        assertEquals(listOf(input),target.missing(rates,api))
        assertEquals(listOf(two),target.missing(rates,"openai-images"))
        assertEquals(listOf(two),target.missing(rates,"dashscope-image-sync"))
        assertTrue(target.missing(rates.copy(native = rates.native + (input to BigDecimal.ZERO)),api).isEmpty())
        assertEquals(listOf("imageOutput.1500x1500"),target.copy(model = "qwen-image-2.1").missing(rates,api))
    }

    @Test fun `a bound resolution can use the ordinary video rate but not another tier`() {
        val api = "dashscope-video"
        fun target(resolution: String?) = PurchaseTarget("bailian", "bailian/MiniMax/MiniMax-H3", mapOf(
            api to MediaPrepaidLimits(null,1,10,null,false,null,resolution)))
        val tier = Rates(native = mapOf("videoSecond.720p" to BigDecimal.ZERO))
        assertEquals(listOf("videoInputImage"),target("720p").missing(tier,api))
        val charged = tier.copy(native = tier.native + ("videoInputImage" to BigDecimal.ZERO))
        assertTrue(target("720p").missing(charged,api).isEmpty())
        assertEquals(listOf("videoSecond"),target("1080p").missing(charged,api))
        assertEquals(listOf("videoSecond"),target(null).missing(charged,api))
        assertTrue(target("1080p").missing(charged.copy(native = charged.native + ("videoSecond" to BigDecimal.ZERO)),api).isEmpty())
        assertTrue(target("720p").copy(model = "wan3.0-video").missing(tier,api).isEmpty())
    }

    @Test fun `each publication and channel keeps its own missing units even for an unused sample bucket`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val team = UuidV7.create()
            pg.db.update("INSERT INTO account_team(id,name,granted_models,billing_mode) VALUES (?,'retail',ARRAY['studio'],'POSTPAID')", team)
            pg.db.update("""INSERT INTO catalog_endpoint(id,provider_id,model_id,protocols,enabled,validation_status,approved_protocols)
                SELECT id,'kimi-official','kimi-k3',ARRAY['openai-chat'],true,'passed',ARRAY['openai-chat']
                FROM unnest(ARRAY['primary','backup','unpriced']) id""")
            pg.db.update("""INSERT INTO catalog_publication(public_model,model_id,active)
                VALUES ('studio','kimi-k3',true),('other','kimi-k3',true),('retired','kimi-k3',false)""")
            pg.db.update("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote,route_order)
                VALUES ('studio','primary','kimi-k3',true,0),('studio','backup','kimi-k3',false,1),('studio','unpriced','kimi-k3',false,2),
                ('other','backup','kimi-k3',true,0),('retired','backup','kimi-k3',true,0)""")
            val prices = pricingAdmin(pg.db, pg.tx)
            val zero = BigDecimal.ZERO
            val unset = BigDecimal("-1")
            prices.card("cached", CardVersion("CNY", Rates(unset, zero, zero)))
            prices.card("partial", CardVersion("CNY", Rates(zero, unset, unset)))
            prices.endpoint("primary", "PURCHASE", EndpointVersion(cardId = "cached"))
            prices.endpoint("backup", "PURCHASE", EndpointVersion(cardId = "partial"))
            val now = Instant.now()
            prices.card("partial", CardVersion("CNY", Rates(zero, zero, zero), effectiveAt = now.plusSeconds(120)))
            val costs = EndpointCostsQuery(pg.db)
            val rows = costs.costs(null, now).associateBy { it["endpointId"] }
            val missing = listOf("cacheMiss", "output")
            assertEquals(listOf("other", "studio").map { EndpointCostsQuery.Gap(it, "openai-chat", missing) },
                rows.getValue("backup")["purchaseGaps"])
            assertEquals(emptyList<Any>(), costs.costs("backup", now.plusSeconds(180)).single()["purchaseGaps"])
            val lookup = PricingPreviewQuery(pg.db, pg.tx, ControlDatabaseSettings("", "", ""))
            val preview = PricingPreviewFacade(lookup, PricingQuery(pg.db), costs)
            val result = preview.preview(PricingPreviewInput(team, at = now, inputTokens = 100, outputTokens = 5))
            val routes = result.models.single().apis.single().endpoints.associateBy { it.endpointId }
            val primary = routes.getValue("primary")
            assertTrue(primary.purchaseReady)
            assertEquals(0, primary.purchaseAmount?.signum())
            assertEquals(listOf("cacheHit"), primary.missingPurchaseRates)
            assertFalse(routes.getValue("backup").purchaseReady)
            assertNull(routes.getValue("backup").grossProfit)
            assertEquals(missing, routes.getValue("backup").missingPurchaseRates)
            assertEquals(listOf("cacheHit","cacheMiss","output"), routes.getValue("unpriced").missingPurchaseRates)
        }
    }

    @Test fun `native rates respect the actual fallback and retain zeroes`() {
        fun free(vararg keys: String) = Rates(native = keys.associateWith { BigDecimal.ZERO })
        assertEquals(emptyList<String>(), free("inferenceCall").missingBaseRates("openai-embeddings"))
        assertEquals(emptyList<String>(), free("videoSecond").missingBaseRates("dashscope-video"))
        assertEquals(listOf("imageOutput.4630000px"), free("imageOutput.2610000px").missingBaseRates("ark-images"))
        assertEquals(listOf("textOutput", "audioOutput"), free("textInput", "cachedTextInput", "audioInput", "cachedAudioInput")
            .missingBaseRates("dashscope-realtime"))
    }
}
