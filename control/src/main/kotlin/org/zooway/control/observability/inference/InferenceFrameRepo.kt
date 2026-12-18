package org.zooway.control.observability.inference

import org.zooway.control.observability.inference.model.inferenceStorageMinute
import org.zooway.control.observability.store.LOCK_REPORT_IDS
import java.io.ByteArrayOutputStream
import java.sql.Timestamp
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

internal data class InferenceStream(val request: String, val attempt: String, val event: String)
internal data class InferencePieceId(val stream: InferenceStream, val index: Long, val piece: Long)
internal data class InferencePiece(val key: InferencePieceId, val at: Instant, val complete: Boolean,
    val body: ByteArray, val output: ByteArray, val elasticId: String, val storedBytes: Int)

/** Called inside the receipt transaction. A repeated identity can arrive from another segment or on a different day. */
@Repository
internal class InferenceFrameRepo(
    private val db: JdbcTemplate, private val mapper: ObjectMapper, private val tx: TransactionTemplate,
) {
    fun insert(pieces: List<InferencePiece>) = tx.executeWithoutResult {
        insertFresh(pieces)
    }

    private fun insertFresh(pieces: List<InferencePiece>) {
        val unique = pieces.distinctBy { it.key }
        val requests = unique.mapTo(mutableSetOf()) { it.key.stream.request }.toTypedArray()
        db.query(LOCK_REPORT_IDS, { _, _ -> Unit }, "report_inference_piece", requests)
        val known = existing(unique)
        val fresh = unique.filterNot { it.key in known }
        if (fresh.isEmpty()) return
        // Allocate the existing public cursor in receipt order, before gathering interleaved streams into blocks.
        val cursors = db.query("SELECT nextval('report_inference_piece_id_seq') FROM generate_series(1,?)",
            { r, _ -> r.getLong(1) }, fresh.size)
        val numbered = cursors.zip(fresh)
        val rows = mutableListOf<Array<Any?>>()
        val (localSse, singles) = numbered.partition { (_, p) -> p.key.stream.event == "sse_chunk" && p.elasticId.isEmpty() }
        for ((cursor, p) in singles) rows += row(cursor, p, p.body, p.output, "[]", p.storedBytes)
        val streams = localSse.groupBy { (_, p) -> p.key.stream to inferenceStorageMinute(p.at) }
        for (stream in streams.values) pack(stream, rows)
        db.batchUpdate("""INSERT INTO report_inference_piece
            (id,request_id,attempt_id,event_name,event_index,piece,occurred_at,complete,elastic_id,body,output,frames,stored_bytes)
            OVERRIDING SYSTEM VALUE VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?)""", rows)
    }

    private fun existing(pieces: List<InferencePiece>): Set<InferencePieceId> {
        val ranges = pieces.groupBy { it.key.stream }.mapValues { (_, group) ->
            group.minOf { it.key.index }..group.maxOf { it.key.index }
        }
        val streams = ranges.keys
        // Physical event_index is the greatest in a block. Appending to a stream skips its earlier blocks via the index.
        val found = db.query("""SELECT /* inference_piece_dedup */ p.request_id,p.attempt_id,p.event_name,
                coalesce(f.event_index,p.event_index),coalesce(f.piece,p.piece)
            FROM unnest(?::text[],?::text[],?::text[],?::bigint[],?::bigint[]) g(request_id,attempt_id,event_name,lo,hi)
            JOIN report_inference_piece p USING(request_id,attempt_id,event_name)
            LEFT JOIN LATERAL jsonb_to_recordset(p.frames) f(event_index bigint,piece bigint) ON true
            WHERE p.event_index>=g.lo AND coalesce((p.frames->0->>'event_index')::bigint,p.event_index)<=g.hi
              AND coalesce(f.event_index,p.event_index) BETWEEN g.lo AND g.hi""",
            { r, _ -> InferencePieceId(InferenceStream(r.getString(1), r.getString(2), r.getString(3)), r.getLong(4), r.getLong(5)) },
            streams.map { it.request }.toTypedArray(), streams.map { it.attempt }.toTypedArray(),
            streams.map { it.event }.toTypedArray(), ranges.values.map { it.first }.toLongArray(), ranges.values.map { it.last }.toLongArray())
        return found.toHashSet()
    }

    private fun row(cursor: Long, p: InferencePiece, body: ByteArray, output: ByteArray, frames: String, size: Int) =
        arrayOf<Any?>(cursor, p.key.stream.request, p.key.stream.attempt, p.key.stream.event, p.key.index,
            p.key.piece, Timestamp.from(p.at), p.complete, p.elasticId, body, output, frames, size)

    private fun pack(stream: List<Pair<Long, InferencePiece>>, rows: MutableList<Array<Any?>>) {
        if (stream.size == 1) {
            val (id, p) = stream.single()
            rows += row(id, p, p.body, p.output, "[]", p.storedBytes)
            return
        }
        val body = ByteArrayOutputStream()
        val output = ByteArrayOutputStream()
        val metadata = StringBuilder("[")
        var last: Pair<Long, InferencePiece>? = null
        var count = 0
        fun flush() {
            val (cursor, p) = last ?: return
            rows += if (count == 1) {
                row(cursor, p, p.body, p.output, "[]", p.storedBytes)
            } else {
                row(cursor, p, body.toByteArray(), output.toByteArray(), metadata.append(']').toString(), body.size() + output.size())
            }
            body.reset()
            output.reset()
            metadata.setLength(1)
            count = 0
            last = null
        }
        for (entry in stream.sortedWith(compareBy({ it.second.key.index }, { it.second.key.piece }))) {
            val (cursor, p) = entry
            if (p.storedBytes >= BLOCK_BYTES) {
                flush()
                rows += row(cursor, p, p.body, p.output, "[]", p.storedBytes)
                continue
            }
            var frame = offsets(cursor, p, body.size(), output.size())
            val blockBytes = body.size() + output.size() + p.storedBytes + metadata.length + frame.length + 2
            if (count > 0 && blockBytes > BLOCK_BYTES) {
                flush()
                frame = offsets(cursor, p, 0, 0)
            }
            if (count > 0) metadata.append(',')
            metadata.append(frame)
            body.write(p.body)
            output.write(p.output)
            last = entry
            count++
        }
        flush()
    }

    // All metadata values serialize to ASCII. Byte offsets refer to the original UTF-8/binary contents.
    private fun offsets(id: Long, p: InferencePiece, bodyAt: Int, outputAt: Int): String = mapper.createObjectNode()
        .put("id", id).put("event_index", p.key.index).put("piece", p.key.piece).put("at", p.at.toString())
        .put("complete", p.complete).put("body_at", bodyAt).put("body_len", p.body.size)
        .put("output_at", outputAt).put("output_len", p.output.size).toString()

    private companion object {
        const val BLOCK_BYTES = 32 * 1024
    }
}
