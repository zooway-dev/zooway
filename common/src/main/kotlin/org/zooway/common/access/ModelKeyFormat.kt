package org.zooway.common.access

/** The suffix encodes 32 random bytes in unpadded base64url. It may itself contain hyphens. */
object ModelKeyFormat {
    const val PREFIX = "sk-"
    const val RANDOM_LENGTH = 43
    const val MAX_TAG = 16

    fun validTag(value: String, start: Int = 0, end: Int = value.length): Boolean {
        if (end - start !in 1..MAX_TAG || start < 0 || end > value.length) return false
        for (i in start until end) {
            val ch = value[i]
            if (ch in 'a'..'z' || ch in '0'..'9') continue
            if (ch != '-' || i == start || i == end - 1) return false
        }
        return true
    }

    fun masked(secret: String): String = secret.dropLast(RANDOM_LENGTH - 4) + "••••" + secret.takeLast(4)
}
