package org.zooway.common.billing

/** An explicit rejection before generation, separate from the scheduler's broader retry causes. */
enum class ChatRejection(val httpStatus: Int) {
    INVALID_PARAMETER(400), VALIDATION(422), AUTHENTICATION(401), PERMISSION(403), RATE_LIMIT(429)
}
