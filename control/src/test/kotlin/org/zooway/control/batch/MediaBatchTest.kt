package org.zooway.control.batch

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.WalletReservation
import org.zooway.common.media.MediaBatch
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.internal.tasks.MediaBatchController
import org.zooway.control.billing.NativeSettlementTest
import org.zooway.control.billing.WalletFixture
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class MediaBatchTest {
    @Test
    fun `expired queued native creation returns its reservation before any worker can dispatch`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val api = "dashscope-video"
            val account = NativeSettlementTest.Account(pg,api,mapOf("videoSecond" to "0.1"))
            val team = account.team
            val key = pg.apiKey(team)
            val pricing = PricingQuery(pg.db)
            val wallets = WalletFixture(pg.db,pg.tx,pricing)
            wallets.funding.configure(team,"PREPAID","CNY")
            wallets.funding.fund(team,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.TEN,"fixture"),pg.financeActor)
            account.prices.setMediaLimits("ep",api,MediaPrepaidLimits(null,0,10,null,false))
            val jobs = mediaBatchJobs(pg.db,pg.mapper,pg.billingEvents(),wallets.admission)
            val tasks = taskSubmissions(pg.db,pg.mapper,pg.tx,wallets.admission)
            val body = pg.mapper.createObjectNode().put("model","public")
            val items = listOf("first","second").map { MediaBatch.Item(it,api,"public","ep","/api/v1/tasks",body,null,null) }
            jobs.create(team,MediaBatch.Submission("expire","f".repeat(64),key,items))
            val pending = items.map { jobs.claim(120000)!! }
            for (work in pending) {
                tasks.prepare(work.requestId(),work.attemptId(),team,api,"ep","public",null,work.startedAt().toEpochMilli(),
                    pg.mapper.writeValueAsBytes(body),key,"gateway-a")
                pg.db.update("INSERT INTO customer_rate_token_window(request_id,key_id,estimated) VALUES (?,?,10)",
                    work.requestId().toString(),key)
            }
            assertTrue(requireNotNull(wallets.query.view(team).reserved).signum()>0)
            pg.db.update("UPDATE media_batch_item SET queue_deadline=now()-interval '1 second'")
            assertTrue(pending.none { tasks.dispatch(it.requestId(),it.attemptId(),it.attemptId()) })
            val timeouts = mediaTimeouts(pg.db,pg.tx,pg.mapper,jobs)
            Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(List(2) { Callable { timeouts.expire() } }).forEach { it.get() }
            }
            assertEquals(listOf("failed","failed"),pg.db.queryForList("SELECT state FROM media_batch_item",String::class.java))
            assertEquals(listOf("rejected","rejected"),pg.db.queryForList("SELECT task_status FROM async_task_resource",String::class.java))
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM async_task_attempt",Int::class.java))
            assertTrue(pending.none { tasks.dispatch(it.requestId(),it.attemptId(),it.attemptId()) })
            assertNull(jobs.claim(120000))
            val balance = wallets.query.view(team)
            assertEquals(0,requireNotNull(balance.reserved).signum())
            assertEquals(0,BigDecimal.TEN.compareTo(requireNotNull(balance.balance)))
            assertEquals(listOf("released","released"),pg.db.queryForList("SELECT hold_state FROM billing_request",String::class.java))
            assertEquals(listOf(0L,0L),pg.db.queryForList("SELECT actual FROM customer_rate_token_window",Long::class.java))
        }
    }

    @Test
    fun `two workers share idempotent items and preserve ambiguous sync execution across restart`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val secret = UUID.randomUUID().toString()
            val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", secret))
            val events = pg.billingEvents()
            val jobs = mediaBatchJobs(pg.db, pg.mapper, events, WalletFixture(pg.db,pg.tx,PricingQuery(pg.db)).admission)
            val control = MediaBatchController(credentials, jobs)
            fun authenticated() = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $secret") }
            val team = UUID.randomUUID()
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name,billing_mode) VALUES (?,?,'POSTPAID'),(?,?,'POSTPAID')", team, "owner", other, "other")
            val originalKey = pg.apiKey(team)
            val body = pg.mapper.createObjectNode().put("model", "public")
            val items = listOf(
                MediaBatch.Item("image", "openai-images", "public", "image-endpoint", null, body, null, null),
                MediaBatch.Item("video", "dashscope-video", "public", "video-endpoint", "/api/v1/tasks", body, null, null),
                MediaBatch.Item<ObjectNode>("denied", "ark-images", "private", null, null, null, 403, "Unauthorized model"),
            )
            fun create(hash: String = "a".repeat(64)) = pg.tx.execute {
                control.create(authenticated(), team, MediaBatch.Submission("client-retry", hash, originalKey, items)).getValue("id") as UUID
            }
            val ids = Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(listOf(Callable { create() }, Callable { create() })).map { it.get() }
            }
            val batch = ids.first()
            assertEquals(batch, ids.last())
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { create("0".repeat(64)) }.statusCode.value())
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { control.batch(authenticated(), other, batch) }.statusCode.value())
            assertTrue(control.list(authenticated(), other, 25, null).isEmpty())
            assertEquals(mapOf("queued" to 2, "failed" to 1), control.batch(authenticated(), team, batch)["counts"])
            val work = Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(listOf(Callable { control.claim(authenticated(), 320000)!! },
                    Callable { control.claim(authenticated(), 320000)!! })).map { it.get() }.associateBy { it.api() }
            }
            val image = work.getValue("openai-images")
            val waiting = work.getValue("dashscope-video")
            assertEquals(originalKey, image.keyId())
            control.defer(authenticated(), waiting.requestId(), waiting.attemptId())
            assertNull(control.claim(authenticated(), 320000))
            pg.db.update("UPDATE media_batch_item SET expires_at=now() WHERE request_id=?", waiting.requestId())
            val video = control.claim(authenticated(), 320000)!!
            assertEquals(waiting.requestId(), video.requestId())
            assertNotEquals(waiting.attemptId(), video.attemptId())
            assertEquals(originalKey, video.keyId())
            control.defer(authenticated(), waiting.requestId(), waiting.attemptId())
            assertEquals("queued", control.item(authenticated(), team, batch, video.requestId())["status"])
            val authorization = WalletReservation.Request(team,image.requestId().toString(),image.model(),image.api(),
                listOf(image.endpoint()),image.startedAt(),"gateway",originalKey)
            fun dispatch(): Boolean = try {
                pg.tx.execute { control.dispatch(authenticated(),image.requestId(),image.attemptId(),authorization) }
                true
            } catch (error: ResponseStatusException) {
                assertEquals(409,error.statusCode.value(),error.reason)
                false
            }
            val permits = Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(List(2) { Callable(::dispatch) }).count { it.get() }
            }
            assertEquals(1,permits)
            pg.db.update("UPDATE media_batch_item SET expires_at=now()-interval '1 second' WHERE state IN ('executing','claimed')")
            val timeouts = mediaTimeouts(pg.db,pg.tx,pg.mapper,jobs)
            timeouts.expire()
            assertEquals("review", control.item(authenticated(), team, batch, image.requestId())["status"])
            val resumed = control.claim(authenticated(), 320000)!!
            assertEquals(video.requestId(), resumed.requestId())
            assertNotEquals(video.attemptId(),resumed.attemptId())
            assertNull(control.claim(authenticated(), 320000))
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,
                created_at_ms,submission_request_id,submission_attempt_id,submission_api,task_status)
                VALUES('public-task',?,'media',?,'public','supplier-task','media_task',?,?,?,'dashscope-video','succeeded')""",
                team, resumed.endpoint(), resumed.startedAt().toEpochMilli(), resumed.requestId(), resumed.attemptId())
            pg.db.update("UPDATE media_batch_item SET expires_at=now()-interval '1 second' WHERE request_id=?", video.requestId())
            assertNull(control.claim(authenticated(), 320000))
            val accepted = control.item(authenticated(), team, batch, video.requestId())
            assertEquals("/gateway/api/v1/tasks/public-task", accepted["task_url"])
            assertEquals("succeeded", accepted["status"])
            val result = pg.mapper.createObjectNode().put("url", "https://output.invalid/image")
            val completion = MediaBatch.Completion(image.attemptId(), 200, true, false, result, null)
            repeat(2) { pg.tx.executeWithoutResult { control.finish(authenticated(), image.requestId(), completion) } }
            val delivered = control.item(authenticated(), team, batch, image.requestId())
            assertEquals("succeeded", delivered["status"])
            assertEquals(result, delivered["result"])
            assertEquals(1, pg.db.queryForObject("""SELECT count(*) FROM billing_native_usage
                WHERE request_id=? AND attempt_id=? AND delivery->>'delivery'='delivered'""", Int::class.java,
                image.requestId().toString(), image.attemptId().toString()))
            assertEquals(listOf(batch), control.list(authenticated(), team, 1, null).map { it["id"] })
            assertTrue(control.list(authenticated(), team, 1, batch).isEmpty())
        }
    }
}
