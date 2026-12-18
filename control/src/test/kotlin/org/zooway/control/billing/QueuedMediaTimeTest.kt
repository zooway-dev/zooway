package org.zooway.control.billing

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.WalletReservation
import org.zooway.common.media.MediaBatch
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.batch.mediaBatchJobs
import org.zooway.control.batch.mediaMetering
import org.zooway.control.batch.taskSubmissions
import org.zooway.control.billing.ledger.recordRateTokens
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.MediaTaskSettings
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import org.zooway.control.observability.traffic.model.CustomerRatePoint
import org.zooway.control.pricing.PricingQuery
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

internal class QueuedMediaTimeTest {
    private class Video(val pg: PostgresFixture) {
        val account = NativeSettlementTest.Account(pg, "ark-video", mapOf("videoOutputTokens.withoutVideo" to "10"))
        val team = account.team
        val key = pg.apiKey(team)
        private val prices = PricingQuery(pg.db)
        private val wallets = WalletFixture(pg.db, pg.tx, prices)
        private val timeout = Duration.ofDays(9)
        val tasks = taskSubmissions(pg.db, pg.mapper, pg.tx, wallets.admission)
        val jobs = mediaBatchJobs(pg.db, pg.mapper, account.events, wallets.admission, MediaTaskSettings(batchQueueTimeout = timeout))

        init {
            wallets.funding.configure(team, "POSTPAID")
            pg.db.update("UPDATE account_api_key SET tpm_limit=12000 WHERE id=?", key)
            account.prices.setMediaLimits("ep", account.api, MediaPrepaidLimits(null, 0, 4, 1000L, false, null, "480p"))
        }

        // Simulate elapsed queue time on the inputs only. The real claim and admission write all downstream rows.
        fun claim(id: UUID, queued: Instant, admitted: Instant, mode: String): MediaBatch.Work<ObjectNode> {
            val body = pg.mapper.createObjectNode().put("model", "public")
            val item = MediaBatch.Item("video", account.api, "public", "ep", "/tasks", body, null, null)
            val input = MediaBatch.Submission("video", "f".repeat(64), key, listOf(item))
            val batch = pg.tx.execute { jobs.create(team, input)["id"] as UUID }
            pg.db.update("UPDATE media_batch SET create_time=?,accounting_mode=? WHERE id=?", Timestamp.from(queued), mode, batch)
            assertEquals(1, pg.db.update("UPDATE media_batch_item SET create_time=?,request_id=?,queue_deadline=? WHERE batch_id=?",
                Timestamp.from(queued), id, Timestamp.from(queued.plus(timeout)), batch))
            val work = pg.tx.execute { jobs.claim(180000) }!!
            assertEquals(id, work.requestId())
            pg.db.update("UPDATE media_batch_item SET started_at=? WHERE request_id=?", Timestamp.from(admitted), id)
            return MediaBatch.Work(id, work.attemptId(), team, key, admitted, account.api, work.model(), work.endpoint(), work.body())
        }

        fun prepare(work: MediaBatch.Work<ObjectNode>) = tasks.prepare(work.requestId(), work.attemptId(), team,
            account.api, "ep", "public", null, work.startedAt().toEpochMilli(), pg.mapper.writeValueAsBytes(work.body()),
            key, "isolated", 1000L)

        fun collectTwice(work: MediaBatch.Work<ObjectNode>, poll: Instant) {
            val id = work.requestId()
            val attempt = work.attemptId()
            val start = work.startedAt()
            assertTrue(tasks.dispatch(id, attempt, attempt))
            val create = account.event("media_upstream_result", id.toString(), attempt.toString())
                .put("providerModel", "native").put("outboundModel", "native").put("operation", "create")
                .put("gatewayStartedAt", start.toString()).put("startedAt", start.plusMillis(100).toString())
                .put("timestamp", start.plusSeconds(1).toString()).put("httpStatus", 200).put("reason", "response")
                .put("nativeTaskId", "test-video").put("taskStatus", "PENDING").put("usageFinal", false).put("hasInputVideo", false)
            assertTrue(account.events.accept(create))
            pg.tx.executeWithoutResult {
                jobs.finish(id, MediaBatch.Completion(attempt, 200, true, false, pg.mapper.createObjectNode().put("ok", true), null))
            }
            val task = pg.db.queryForObject("SELECT id FROM async_task_resource WHERE submission_request_id=?", String::class.java, id)!!
            // A background poll carries its own start time and no gatewayStartedAt.
            val event = account.event("media_upstream_result", id.toString(), GatewayRequestId.createUuid(poll).toString())
                .put("nativeTaskId", "test-video").put("operation", "query").put("taskStatus", "SUCCEEDED").put("resultCount", 1)
                .put("usageFinal", true).put("reason", "response").put("httpStatus", 200)
                .put("startedAt", poll.toString()).put("timestamp", poll.plusSeconds(1).toString())
            event.putObject("usage").put("completion_tokens", 137).put("has_input_video", false)
            val meter = mediaMetering(pg.db, pg.tx, account.events, pg.mapper)
            repeat(2) { meter.complete(task, event) }
        }
    }

    private fun requestIds(queued: Instant) = listOf(
        UUID.fromString("1b27c0ed-5a40-44a8-bf21-30ed48c90f72"), GatewayRequestId.createUuid(queued))

    @Test fun usageOnlyTimeline() {
        val base = Instant.ofEpochSecond(Instant.now().epochSecond / 10 * 10 - 900)
        val queued = base.plusSeconds(2)
        val admitted = queued.plusSeconds(600)
        val poll = admitted.plusSeconds(120)
        for (id in requestIds(queued)) PostgresFixture.open().retainingOnFailure { pg ->
            pg.requestHistory()
            val video = Video(pg)
            val work = video.claim(id, queued, admitted, "usage-only")
            video.prepare(work)
            video.collectTwice(work, poll)
            val history = CustomerRateHistoryQuery(pg.db)
            fun tokens(at: Instant): Long {
                val from = Instant.ofEpochSecond(at.epochSecond / 10 * 10)
                val points = history.forKey(video.key, from, from.plusSeconds(10))["points"] as List<*>
                return points.filterIsInstance<CustomerRatePoint>().sumOf { it.knownTokens.longValueExact() }
            }
            assertEquals(listOf(0L, 137L, 0L), listOf(queued, admitted, poll).map(::tokens), "UUIDv${id.version()}")
            val first = base.epochSecond / 10
            val points = history.points(first, first + 75)
            assertEquals(137L, points.sumOf { it.knownTokens.longValueExact() })
            assertEquals(0L, points.sumOf { it.pendingTokenItems })
            assertEquals(setOf(admitted.epochSecond / 10), history.dirtyVersions(first, first + 75).keys)
            val bucket = pg.db.queryForObject("SELECT request_bucket FROM report_model_request WHERE request_id=?", Long::class.java, id.toString())
            assertEquals((if (id.version() == 7) queued else admitted).epochSecond / 10, bucket)
            assertEquals(137L, pg.db.queryForObject("SELECT actual FROM customer_rate_token_window WHERE request_id=?", Long::class.java, id.toString()))
        }
    }

    @Test fun videoTpmAcrossMidnight() = videoTpm(1)

    @Test fun videoTpmAcrossTwoMidnights() = videoTpm(2)

    private fun videoTpm(midnights: Long) {
        val zone = DeploymentTime.zone
        val day = LocalDate.now(zone)
        val admitted = day.atStartOfDay(zone).plusMinutes(1).toInstant()
        val queued = day.minusDays(midnights - 1).atStartOfDay(zone).minusMinutes(1).toInstant()
        for (id in requestIds(queued)) PostgresFixture.open().retainingOnFailure { pg ->
            val video = Video(pg)
            val work = video.claim(id, queued, admitted, "full")
            assertEquals(1000L, video.prepare(work).mediaLimits().maxVideoTokens())
            assertEquals(admitted.toEpochMilli(), pg.db.queryForObject(
                "SELECT created_at_ms FROM async_task_resource WHERE submission_request_id=?", Long::class.java, id))
            replayReservations(video, id, admitted, day.plusDays(1).atStartOfDay(zone).toInstant())
            val rows = pg.db.query("SELECT admission_day,estimated FROM customer_rate_token_window WHERE request_id=?",
                { row, _ -> row.getObject(1, LocalDate::class.java) to row.getLong(2) }, id.toString())
            assertEquals(listOf(day to 1000L), rows, "UUIDv${id.version()}")
        }
    }

    private fun replayReservations(video: Video, id: UUID, admitted: Instant, nextDay: Instant) {
        val ready = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val replays = listOf(admitted, nextDay).map { at ->
                val request = WalletReservation.Request(video.team, id.toString(), "public", video.account.api,
                    listOf("ep"), at, "isolated", video.key).withRateEstimate(1000L)
                pool.submit {
                    ready.await(10, TimeUnit.SECONDS)
                    video.pg.tx.executeWithoutResult { video.pg.db.recordRateTokens(video.key, request) }
                }
            }
            replays.forEach { it.get(20, TimeUnit.SECONDS) }
        }
    }
}
