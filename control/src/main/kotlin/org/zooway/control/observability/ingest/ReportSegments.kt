package org.zooway.control.observability.ingest

internal data class ReportReceipt(val status: Int, val offset: Long? = null, val verifyStart: Long? = null, val verifyEnd: Long? = null)

internal data class ReportSourceCursor(
    val id: Long, val confirmed: Long, val pending: ByteArray, val deleted: Boolean,
    val externalEnd: Long, val externalDigest: ByteArray,
)

internal data class ReportChunk(val complete: Int, val expired: Int, val tail: ByteArray)

internal class ReportRange(
    val key: Array<String>, val offset: Long, val end: Long, val digest: ByteArray, val observed: Long?,
)

internal class ExternalWrite(val publish: () -> Int, val project: () -> Unit = {})
internal class DecodedReport(val chunk: ReportChunk, val external: ExternalWrite? = null)
