package org.zooway.control.billing

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.WalletReservation
import org.zooway.common.id.UuidV7
import org.zooway.common.tasks.SubmissionResult
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.internal.tasks.TaskSubmissionsController
import org.zooway.control.batch.mediaBatchJobs
import org.zooway.control.batch.mediaTimeouts
import org.zooway.control.batch.taskSubmissions
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.pricing.*
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal class PrepaidMediaWalletTest {
    private val history get() = org.zooway.control.http.HistoryWindow.require(Instant.now().minusSeconds(3600),Instant.now().plusSeconds(3600))
    @Test fun wan27PrepaidUsesNumericResolutionAndOriginalPriceVersion() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val model = "wan2.7-t2v-2026-06-12"
            val api = "dashscope-video"
            val a = NativeSettlementTest.Account(pg, api, mapOf("videoSecond.720p" to "0.40"))
            pg.db.update("UPDATE catalog_endpoint SET upstream_model=? WHERE id='ep'", model)
            a.prices.team(a.team, TeamVersion())
            a.prices.endpoint("ep", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = BigDecimal("1.20")))
            val rates = Rates(native = mapOf("videoSecond.720p" to BigDecimal("0.60"), "videoSecond.1080p" to BigDecimal.ONE))
            val change = a.prices.card("buy", CardVersion("CNY", rates))
            val limits = MediaPrepaidLimits(null, 0, 5, null, null, null, "720p")
            a.prices.setMediaLimits("ep", api, limits)
            val pricing = PricingQuery(pg.db)
            val wallets = WalletFixture(pg.db, pg.tx, pricing)
            wallets.funding.configure(a.team, "PREPAID", "CNY")
            wallets.funding.fund(a.team, UuidV7.create(), WalletFunding("CNY", BigDecimal.TEN, "transfer"), pg.financeActor)
            val tasks = taskSubmissions(pg.db, pg.mapper, pg.tx, wallets.admission)
            val request = UuidV7.create()
            val attempt = UuidV7.create()
            val at = Instant.ofEpochMilli(change.effectiveAt.toEpochMilli() + 1)
            val grant = tasks.prepare(request, attempt, a.team, api, "ep", "public", null, at.toEpochMilli(),
                """{"parameters":{"resolution":"720P","duration":2}}""".toByteArray(), pg.apiKey(a.team), "gw-a")
            assertEquals(limits.forTarget("cloud", model, model), grant.mediaLimits())
            assertEquals(0, BigDecimal("3.60").compareTo(wallets.query.view(a.team).reserved))
            assertTrue(tasks.dispatch(request, attempt, attempt))

            val receipt = a.event("media_upstream_result", request.toString(), attempt.toString())
                .put("providerModel", model).put("outboundModel", model).put("operation", "create")
                .put("reason", "response").put("httpStatus", 200).put("startedAt", at.toString()).put("gatewayStartedAt", at.toString())
                .put("nativeTaskId", "wan-video").put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            receipt.putObject("usage").put("SR", 720).put("duration", 2).put("output_video_duration", 2).put("video_count", 1)
            assertEquals(0, BigDecimal("0.80").compareTo(pricing.purchaseNative("ep", change.effectiveAt.minusNanos(1000), receipt).amount))
            // The purchase card covers both tiers, but only 720P is authorized on this prepaid endpoint.
            val fullHd = receipt.deepCopy()
            fullHd.withObjectProperty("usage").put("SR", 1080)
            assertEquals(0, BigDecimal("2.00").compareTo(pricing.purchaseNative("ep", at, fullHd).amount))
            repeat(2) { assertTrue(a.events.accept(receipt)) }
            val row = a.row()
            assertEquals(0, BigDecimal("1.20").compareTo(row["purchase_amount"] as BigDecimal))
            assertEquals(0, BigDecimal("1.44").compareTo(row["sale_amount"] as BigDecimal))
            assertEquals(0, BigDecimal("8.56").compareTo(wallets.query.view(a.team).balance))
            assertEquals(0, BigDecimal.ZERO.compareTo(wallets.query.view(a.team).reserved))
        }
    }

    @Test fun `concurrent media limits for two APIs survive separate saves and clears on one endpoint`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val account = NativeSettlementTest.Account(pg, "openai-images", mapOf("imageOutput.1024x1024" to "1"))
            pg.db.update("UPDATE catalog_endpoint SET protocols=ARRAY['openai-images','ark-video'] WHERE id='ep'")
            val limits = mapOf("openai-images" to MediaPrepaidLimits(2,0,null,null,null,"1024x1024",null),
                "ark-video" to MediaPrepaidLimits(null,0,10,1000L,false))
            val ready = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { workers ->
                val saves = limits.map { (api, bound) -> workers.submit {
                    ready.await(10, TimeUnit.SECONDS)
                    account.prices.setMediaLimits("ep", api, bound)
                } }
                saves.forEach { it.get(15, TimeUnit.SECONDS) }
            }
            assertEquals(limits.keys, account.prices.mediaLimits().filter { it["endpointId"]=="ep" }.map { it["api"] }.toSet())
            limits.forEach { (api,bound) -> assertEquals(bound, account.prices.mediaLimits("ep", api)) }
            account.prices.retireMediaLimits("ep", "ark-video")
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { account.prices.mediaLimits("ep", "ark-video") }.statusCode.value())
            assertEquals(limits["openai-images"], account.prices.mediaLimits("ep", "openai-images"))
            pg.db.update("UPDATE catalog_endpoint SET provider_endpoint_id='new-target' WHERE id='ep'")
            assertEquals(503, assertThrows(ResponseStatusException::class.java) {
                PricingQuery(pg.db).mediaBounds("public", "openai-images", "ep")
            }.statusCode.value())
        }
    }

    @Test fun `postpaid Ark TPM grants enforce the estimated duration and resolution without a wallet charge`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val api="ark-video"
            val account=NativeSettlementTest.Account(pg,api,mapOf("videoSecond" to "0.1"))
            val pricing=PricingQuery(pg.db)
            val wallets=WalletFixture(pg.db,pg.tx,pricing)
            wallets.funding.configure(account.team,"POSTPAID")
            val tasks=taskSubmissions(pg.db,pg.mapper,pg.tx,wallets.admission)
            val key=pg.apiKey(account.team)
            val limits=MediaPrepaidLimits(null,0,4,1000L,false,null,"480p")
            account.prices.setMediaLimits("ep",api,limits)
            fun prepare(id: UUID,estimate: Long)=tasks.prepare(id,UUID.randomUUID(),account.team,api,"ep","public",null,
                account.at.toEpochMilli(),"{}".toByteArray(),key,"origin",estimate)
            val id=UUID.randomUUID()
            val grant=prepare(id,1000)
            assertFalse(grant.prepaid())
            assertEquals(limits.forTarget("cloud","native","native"),grant.mediaLimits())
            assertEquals("4",pg.db.queryForObject("SELECT submission_media_limits->>'maxVideoSeconds' FROM async_task_resource WHERE submission_request_id=?",
                String::class.java,id))
            val stale=UUID.randomUUID()
            val denied=assertThrows(org.zooway.control.tasks.TaskSpendingDenied::class.java) { prepare(stale,999) }
            assertEquals(503,denied.failure.statusCode.value())
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM async_task_resource WHERE submission_request_id=?",Int::class.java,stale))
        }
    }

    private class Fixture(val pg: PostgresFixture, val api: String) {
        val image = api == "openai-images"
        val a = NativeSettlementTest.Account(pg, api, if (image) mapOf("imageOutput.1024x1024" to ".3") else mapOf("videoSecond" to ".1"))
        val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
        val limits = if (image) MediaPrepaidLimits(3,0,null,null,null,"1024x1024",null) else MediaPrepaidLimits(null,0,10,null,false)
        val request = UUID.randomUUID()
        val attempt = UUID.randomUUID()
        val input = WalletReservation.Request(a.team,request.toString(),"public",api,listOf("ep"),a.at,"gw-a")

        init {
            wallets.funding.configure(a.team,"PREPAID","CNY")
            wallets.funding.fund(a.team, UUID.randomUUID(), WalletFunding("CNY",BigDecimal.TEN,"transfer"), pg.financeActor)
            a.prices.setMediaLimits("ep",api,limits)
            assertEquals(limits.forTarget("cloud", "native", "native"), wallets.admission.reserve(input).mediaLimits())
        }

        fun balance(book: String, reserved: String) {
            val view = wallets.query.view(a.team)
            assertEquals(0,book.toBigDecimal().compareTo(view.balance))
            assertEquals(0,reserved.toBigDecimal().compareTo(view.reserved))
        }

        fun providerEvent(request: String, attempt: String) = a.event("media_upstream_result", request, attempt)
            .put("providerModel", "native").put("outboundModel", "native")

        fun imageResult(count: Int) = providerEvent(request.toString(),attempt.toString()).apply {
            put("operation","create").put("gatewayStartedAt",a.at.toString()).put("usageFinal",true).put("resultCount",count)
            putObject("usage").put("image_count",count).put("width",1024).put("height",1024)
        }

        fun imageDelivery() = a.event("native_delivery",request.toString(),attempt.toString()).put("delivery","delivered")
            .put("dispatched",true).apply { remove("providerId") }

        fun prepareTask(): Pair<TaskSubmissionsController, MockHttpServletRequest> {
            val service = UUID.randomUUID().toString()
            val http = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $service") }
            val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", service))
            val tasks = TaskSubmissionsController(credentials, taskSubmissions(pg.db, pg.mapper, pg.tx, wallets.admission))
            tasks.prepare(http, request, attempt, a.team, api, "ep", "public", null, a.at.toEpochMilli(), byteArrayOf(1),
                pg.apiKey(a.team), "gateway-a")
            return tasks to http
        }
    }

    @Test fun `usage before the create receipt settles the original request once across rollback and replay`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val f = Fixture(pg, "dashscope-video")
            val (tasks, http) = f.prepareTask()
            assertTrue(tasks.dispatch(http, f.request, f.attempt, f.attempt))
            val request = f.request.toString()
            val native = "video-result-first"
            val result = f.providerEvent("poll-request", "poll-attempt")
                .put("operation", "query").put("nativeTaskId", native).put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            result.putObject("usage").put("duration", BigDecimal("7.63"))
            val created = f.providerEvent(request, f.attempt.toString())
                .put("operation", "create").put("nativeTaskId", native).put("taskStatus", "PENDING")
                .put("reason", "response").put("httpStatus", 200).put("gatewayStartedAt", f.a.at.toString())

            fun debits() = pg.db.query("SELECT request_id, amount FROM billing_wallet_entry WHERE team_id=? AND kind='sale'",
                { row, _ -> row.getString(1) to row.getBigDecimal(2).stripTrailingZeros() }, f.a.team)
            val expected = listOf(request to BigDecimal("-0.6104"))
            assertTrue(f.a.events.accept(result))
            assertTrue(debits().isEmpty())
            f.balance("10", ".8")

            pg.tx.executeWithoutResult { upload ->
                assertTrue(f.a.events.accept(created))
                assertEquals(expected, debits())
                upload.setRollbackOnly()
            }
            assertEquals("", pg.db.queryForObject("SELECT upstream_id FROM async_task_resource WHERE submission_request_id=?",
                String::class.java, f.request))
            assertTrue(debits().isEmpty())
            f.balance("10", ".8")

            val status = "SELECT task_status || '/' || meter_status FROM async_task_resource WHERE submission_request_id=? AND upstream_id=?"
            for (receipt in listOf(created, result, created, result)) {
                assertTrue(f.a.events.accept(receipt))
                assertEquals(expected, debits())
                assertEquals("succeeded/collected", pg.db.queryForObject(status, String::class.java, f.request, native))
            }
            f.balance("9.3896", "0")
        }
    }

    @Test fun `late original creation receipt with final seconds settles a timed out media job once`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val f = Fixture(pg,"dashscope-video")
            val (tasks,http) = f.prepareTask()
            assertTrue(tasks.dispatch(http,f.request,f.attempt,f.attempt))
            pg.db.update("UPDATE async_task_resource SET poll_deadline=now()-interval '1 second' WHERE submission_request_id=?",f.request)
            val batches = mediaBatchJobs(pg.db,pg.mapper,f.a.events,f.wallets.admission)
            mediaTimeouts(pg.db,pg.tx,pg.mapper,batches).expire()
            val checkMeter = "SELECT meter_status FROM async_task_resource WHERE submission_request_id=?"
            assertEquals("review",pg.db.queryForObject(checkMeter,String::class.java,f.request))
            val receipt = f.providerEvent(f.request.toString(),f.attempt.toString()).put("operation","create")
                .put("reason","response").put("httpStatus",200).put("gatewayStartedAt",f.a.at.toString())
                .put("nativeTaskId","late-job").put("taskStatus","SUCCEEDED").put("usageFinal",true)
            receipt.putObject("usage").put("output_video_duration",3)
            assertTrue(f.a.events.accept(receipt))
            assertEquals("review",pg.db.queryForObject(checkMeter,String::class.java,f.request))
            f.balance("10",".8")
            receipt.withObjectProperty("usage").put("duration",BigDecimal("7.63"))
            repeat(2) { assertTrue(f.a.events.accept(receipt)) }
            assertEquals("collected",pg.db.queryForObject(checkMeter,String::class.java,f.request))
            f.balance("9.3896","0")
            assertEquals(1,f.wallets.history.entries(f.a.team,20,0,history).count { it["kind"]=="sale" && it["request_id"]==f.request.toString() })
        }
    }

    @Test fun `three image authorization settles the two delivered images once and native bill adjustments reach the same wallet`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg,"openai-images")
            f.balance("10",".72")
            f.a.prices.setMediaLimits("ep",f.api,MediaPrepaidLimits(1,0,null,null,null,"1024x1024",null))
            assertEquals(3, f.wallets.admission.reserve(f.input).mediaLimits().maxOutputImages())
            f.a.prices.card("buy", CardVersion("CNY",Rates(native=mapOf("imageOutput.1024x1024" to BigDecimal.TEN)),
                effectiveAt=f.a.at.plusSeconds(1)))
            val result = f.imageResult(2).put("startedAt",f.a.at.plusSeconds(2).toString())
            assertTrue(f.a.events.accept(result))
            f.balance("10",".72")
            repeat(2) { f.a.events.accept(f.imageDelivery()); f.a.events.accept(result) }
            val row = f.a.row()
            val id = row["billing_id"] as String
            assertEquals(0, BigDecimal("20").compareTo(row["purchase_amount"] as BigDecimal))
            f.balance("9.52","0")
            assertEquals(id,f.wallets.history.reservations(f.a.team,"settled",50,0,history).single()["native_billing_id"])
            assertFalse(f.a.reports.pending(50,0).any { it["request_id"] == f.request.toString() })
            val adjustment = UUID.randomUUID()
            repeat(2) { f.a.ledger.adjust(id,adjustment,Adjustment("CNY",BigDecimal("-.1"),"credit partial delivery"), pg.financeActor) }
            f.a.ledger.recheck(id)
            f.balance("9.62","0")
            val entries = f.wallets.history.entries(f.a.team,20,0,history)
            assertEquals(1,entries.count { it["kind"]=="sale" && it["reference"]==id && it["request_id"]==f.request.toString() })
            assertEquals(1,entries.count { it["kind"]=="adjustment" })
        }
    }

    @Test fun `an asynchronous video keeps its hold through the acknowledgement and missing seconds and uses the original request after a mode change`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg,"dashscope-video")
            f.balance("10",".8")
            val origin = pg.mapper.createObjectNode().put("requestId",f.request.toString()).put("attemptId",f.attempt.toString())
                .put("gatewayStartedAt",f.a.at.toString()).put("attemptStartedAt",f.a.at.plusSeconds(1).toString())
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms,
                media_submission,submission_request_id) VALUES ('public-task',?,'media','ep','public','provider-task','media_task',?,?::jsonb,?)""",
                f.a.team,f.a.at.toEpochMilli(),origin.toString(),f.request)
            val ack = f.a.event("native_delivery",f.request.toString(),f.attempt.toString()).put("event","request_outcome")
                .put("delivery","delivered").put("deliveredAttemptId",f.attempt.toString()).put("dispatched",true)
            f.a.events.accept(ack)
            val partial = f.providerEvent("poll-one","different-attempt").put("operation","query")
                .put("nativeTaskId","provider-task").put("taskStatus","SUCCEEDED").put("usageFinal",true)
            partial.putObject("usage").put("output_video_duration",3)
            f.a.events.accept(partial)
            f.wallets.funding.configure(f.a.team,"POSTPAID")
            f.balance("10",".8")
            val completed = partial.deepCopy().put("requestId","poll-two")
            completed.withObjectProperty("usage").put("duration",BigDecimal("7.63"))
            repeat(2) { f.a.events.accept(completed) }
            f.balance("9.3896","0")
            assertEquals(1,f.wallets.history.entries(f.a.team,20,0,history).count { it["kind"]=="sale" })
        }
    }

    @Test fun `429 compensations keep the same money until the final definitive rejection`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg,"dashscope-video")
            val (tasks, http) = f.prepareTask()
            f.wallets.admission.releaseUndispatched(f.a.team,f.request.toString())
            assertTrue(tasks.dispatch(http,f.request,f.attempt,f.attempt))
            tasks.result(http,f.request,SubmissionResult(f.attempt.toString(),"retry_pending",429,"busy"))
            f.balance("10",".8")
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.operatorRelease(f.a.team,f.request.toString(),"still queued") }
            pg.db.update("UPDATE async_task_resource SET status_observed_at=now()-interval '6 minutes' WHERE submission_request_id=?",f.request)
            val retry = UUID.randomUUID()
            assertTrue(tasks.dispatch(http,f.request,f.attempt,retry))
            repeat(2) { tasks.result(http,f.request,SubmissionResult(retry.toString(),"rejected",429,"busy")) }
            f.balance("10","0")
            assertEquals("task_rejected",f.wallets.history.reservations(f.a.team,"released",20,0,history).single()["reason"])
        }
    }

    @Test fun `a late task receipt after a 503 replaces the pending entry on the team statement`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg, "dashscope-video")
            val (tasks, http) = f.prepareTask()
            assertTrue(tasks.dispatch(http, f.request, f.attempt, f.attempt))
            tasks.result(http, f.request, SubmissionResult(f.attempt.toString(), "rejected", 503, "unavailable"))
            f.balance("10", ".8")
            assertEquals("wallet_awaiting_confirmation", f.a.teamRows().single()["status"].asString())

            val created = f.providerEvent(f.request.toString(), f.attempt.toString())
                .put("operation", "create").put("reason", "response").put("httpStatus", 200).put("taskStatus", "PENDING")
                .put("gatewayStartedAt", f.a.at.toString()).put("nativeTaskId", "late-task")
            val completed = f.providerEvent("late-poll", "poll-attempt").put("operation", "query")
                .put("nativeTaskId", "late-task").put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            completed.putObject("usage").put("duration", 3)
            assertTrue(f.a.events.accept(created))
            repeat(2) { assertTrue(f.a.events.accept(completed)) }

            val receipt = f.a.teamRows().single()
            assertEquals("priced", receipt["status"].asString())
            assertEquals(f.request.toString(), receipt["sourceRequestId"].asString())
            val statement = pg.mapper.valueToTree<JsonNode>(f.a.reports.statement(f.a.team, f.a.at, f.a.at.plusSeconds(100)))
            val status = statement["statuses"].single()
            assertEquals("priced", status["status"].asString())
            assertEquals(1, status["requests"].intValue())
            assertEquals(0, BigDecimal(".24").compareTo(statement.at("/totals/0/exact").decimalValue()))
            f.balance("9.76", "0")
        }
    }

    @Test fun `an image provider exceeding the admitted item count stays under review without moving cash`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg,"openai-images")
            f.a.events.accept(f.imageDelivery())
            f.a.events.accept(f.imageResult(4))
            val row = f.a.row()
            assertEquals("wallet_quantity_above_limit",row["sale_status"])
            assertEquals(BigDecimal("-1"), row["sale_amount"])
            f.a.ledger.recheck(row["billing_id"] as String)
            f.balance("10",".72")
        }
    }

    @Test fun `a missing supplier target may arrive later and an unexpected target cannot spend the hold`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg, "openai-images")
            f.a.events.accept(f.imageDelivery())
            val actual = f.imageResult(1)
            f.a.events.accept(actual.deepCopy().apply { remove("providerModel") })
            assertEquals("wallet_missing_provider_target", f.a.row()["sale_status"])
            f.balance("10", ".72")
            f.a.events.accept(actual)
            f.balance("9.76", "0")

            val request = UUID.randomUUID().toString()
            val attempt = UUID.randomUUID().toString()
            f.wallets.admission.reserve(WalletReservation.Request(f.a.team, request, "public", f.api, listOf("ep"), f.a.at, "gw-b"))
            f.a.events.accept(f.imageDelivery().put("requestId", request).put("attemptId", attempt))
            val unexpected = f.imageResult(1).put("requestId", request).put("attemptId", attempt).put("providerModel", "unquoted-model")
            repeat(2) { f.a.events.accept(unexpected) }
            val bill = f.a.reports.nativeUsage("ep", 20, 0, request).single()
            assertEquals("wallet_provider_target_mismatch", bill["sale_status"])
            assertEquals(BigDecimal("-1"), bill["sale_amount"])
            f.balance("9.76", ".72")
        }
    }

    @Test fun `a 402 before dispatch closes both billing sides until a contradictory supplier receipt arrives`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg, "openai-images")
            f.wallets.funding.fund(f.a.team, UUID.randomUUID(), WalletFunding("CNY", BigDecimal("-9.28"), "withdraw available funds"), pg.financeActor)
            val request = UUID.randomUUID().toString()
            val attempt = UUID.randomUUID().toString()
            val rejected = WalletReservation.Request(f.a.team, request, "public", f.api, listOf("ep"), f.a.at, "gw-b")
            assertEquals(402, assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(rejected) }.statusCode.value())
            val delivery = f.imageDelivery().put("requestId", request).put("attemptId", attempt)
                .put("delivery", "undelivered").put("dispatched", false)
            repeat(2) { f.a.events.accept(delivery) }
            val waived = f.a.row()
            val id = waived["billing_id"] as String
            assertEquals("not_billable", waived["purchase_status"])
            assertEquals("not_billable", waived["sale_status"])
            f.wallets.admission.releaseUndispatched(f.a.team, request)
            assertFalse(f.a.reports.pending(50, 0).any { it["request_id"] == id || it["request_id"] == request })

            f.a.events.accept(f.imageResult(1).put("requestId", request).put("attemptId", attempt))
            val disputed = f.a.row()
            assertEquals("conflicting_records", disputed["purchase_status"])
            assertEquals("conflicting_records", disputed["sale_status"])
            assertNotNull(disputed["conflict_payload"])
            f.balance(".72", ".72")
        }
    }
}
