package org.zooway.common.catalog

enum class GeminiAction(val wire: String) {
    GENERATE("generateContent"), STREAM("streamGenerateContent"), COUNT("countTokens");

    companion object {
        const val HEADER = "X-Gateway-Gemini-Action"
        fun errorStatus(status: Int): String = when (status) {
            400, 405, 415, 422 -> "INVALID_ARGUMENT"
            401 -> "UNAUTHENTICATED"
            403 -> "PERMISSION_DENIED"
            404 -> "NOT_FOUND"
            408, 504 -> "DEADLINE_EXCEEDED"
            413, 429 -> "RESOURCE_EXHAUSTED"
            502, 503 -> "UNAVAILABLE"
            else -> "INTERNAL"
        }
    }
}
