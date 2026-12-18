package org.zooway.common.tasks

/** Native operation identifier inside Batch request bodies and JSONL rows. */
const val BATCH_CHAT_PATH = "/v1/chat/completions"

/** Duration promised by the native file Batch create request, in hours. */
fun batchWindowHours(window: String?): Int? {
    if (window.isNullOrEmpty()) return null
    val digits = window.dropLast(1)
    if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
    val n = digits.toIntOrNull() ?: return null
    return when (window.last()) {
        'h' -> n.takeIf { it in 12..168 }
        'd' -> n.takeIf { it in 1..7 }?.times(24)
        else -> null
    }
}

object BatchJsonlLimits {
    const val MAX_LINE_BYTES = 8 * 1024 * 1024
    const val MAX_FILE_BYTES = 100 * 1024 * 1024
}

private val batchPathChars = BooleanArray(128).apply {
    for (ch in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_") this[ch.code] = true
}

fun validBatchPathId(id: String): Boolean {
    if (id.length !in 1..256) return false
    for (ch in id) if (ch.code >= batchPathChars.size || !batchPathChars[ch.code]) return false
    return true
}
