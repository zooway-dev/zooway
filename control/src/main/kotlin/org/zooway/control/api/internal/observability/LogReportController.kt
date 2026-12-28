package org.zooway.control.api.internal.observability

import org.zooway.control.config.ReportReceiverSettings
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.isReportSegment
import jakarta.servlet.http.HttpServletRequest
import java.io.IOException
import java.security.MessageDigest
import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/internal/observability")
internal class LogReportController(receiver: ReportReceiverSettings, private val reports: ReportIngestionFacade) {

    private val expectedToken = receiver.token.also { value ->
        require(value.length in 32..512 && value.all { it.code in 33..126 }) { "Invalid Control log-report credential" }
    }.toByteArray(Charsets.US_ASCII)
    private val log = LoggerFactory.getLogger(javaClass)

    @RequestMapping(SEGMENT_PATH, method = [RequestMethod.HEAD])
    fun head(@PathVariable role: String, @PathVariable instance: String, @PathVariable stream: String,
             @PathVariable segment: String, request: HttpServletRequest): ResponseEntity<Void> =
        receive(role, instance, stream, segment, request, upload = false)

    @PutMapping(SEGMENT_PATH, consumes = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    fun put(@PathVariable role: String, @PathVariable instance: String, @PathVariable stream: String,
            @PathVariable segment: String, request: HttpServletRequest): ResponseEntity<Void> =
        receive(role, instance, stream, segment, request, upload = true)

    private fun unauthorized(request: HttpServletRequest): ResponseEntity<Void>? {
        val auth = request.getHeaders(HttpHeaders.AUTHORIZATION).asSequence().singleOrNull()
        if (auth == null || !auth.startsWith("Bearer ", ignoreCase = true) ||
            !MessageDigest.isEqual(expectedToken, auth.substring(7).toByteArray(Charsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build()
        }
        return null
    }

    private fun receive(role: String, instance: String, stream: String, segment: String, request: HttpServletRequest,
                        upload: Boolean): ResponseEntity<Void> {
        unauthorized(request)?.let { return it }
        val name = instance.toByteArray(Charsets.UTF_8)
        if ((role != "gateway" && role != "protocol") || stream !in setOf("billing", "usage", "trace", "inference") ||
            !isReportSegment(segment) || name.size !in 1..120 || instance.isBlank() ||
            instance == "." || instance == ".." || instance.any { it.isISOControl() || it == '/' || it == '\\' }) {
            return ResponseEntity.badRequest().build()
        }
        try {
            val lengths = request.getHeaders("Upload-Observed-Length").asSequence().toList()
            val observed = lengths.singleOrNull()?.toLongOrNull()
            if (lengths.isNotEmpty() && (observed == null || observed < 0 || stream != "billing")) {
                return ResponseEntity.badRequest().build()
            }
            var offset = 0L
            val bytes = if (upload) {
                if (request.getHeader(HttpHeaders.CONTENT_ENCODING)?.equals("identity", ignoreCase = true) == false) {
                    return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).build()
                }
                val value = request.getHeaders(OFFSET).asSequence().singleOrNull()
                offset = value?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
                    ?: return ResponseEntity.badRequest().build()
                val length = request.contentLengthLong
                if (length > MAX_BATCH) return ResponseEntity.status(413).build()
                val input = request.inputStream
                val body = if (length < 0) {
                    input.readNBytes(MAX_BATCH + 1)
                } else {
                    // Reporters send Content-Length. Read directly into the array used for hashing and decoding.
                    val batch = ByteArray(length.toInt())
                    if (input.readNBytes(batch, 0, batch.size) != batch.size) return ResponseEntity.badRequest().build()
                    if (input.read() != -1) {
                        // A longer stream is malformed. Keep the 413 precedence if it exceeds the batch limit.
                        val remaining = MAX_BATCH - batch.size
                        return if (input.readNBytes(remaining).size == remaining) ResponseEntity.status(413).build()
                            else ResponseEntity.badRequest().build()
                    }
                    batch
                }
                if (body.size > MAX_BATCH) return ResponseEntity.status(413).build()
                if (offset > Long.MAX_VALUE - body.size) return ResponseEntity.badRequest().build()
                if (observed != null && observed < offset + body.size) return ResponseEntity.badRequest().build()
                body
            } else null
            val receipt = reports.receiveHttp(role, instance, stream, segment, offset, bytes, observed,
                request.getHeaders(org.zooway.common.slots.SlotGrant.HEADER).asSequence().singleOrNull())
                ?: return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
            val response = ResponseEntity.status(receipt.status).cacheControl(CacheControl.noStore())
            receipt.offset?.let { response.header(OFFSET, it.toString()) }
            response.header("Upload-Framing", "jsonl")
            receipt.verifyStart?.let { response.header("Upload-Verify-Start", it.toString()) }
            receipt.verifyEnd?.let { response.header("Upload-Verify-End", it.toString()) }
            return response.build()
        } catch (error: IOException) {
            log.warn("Could not read a log report ({})", error.javaClass.simpleName)
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
        }
    }

    private companion object {
        const val SEGMENT_PATH = "/logs/{role}/{instance}/{stream}/{segment}"
        const val MAX_BATCH = 1024 * 1024
        const val OFFSET = "Upload-Offset"
    }
}
