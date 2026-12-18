package org.zooway.control.http

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal fun label(value: String, max: Int): String = value.trim().takeIf {
    it.isNotEmpty() && it.length <= max && it.none(Char::isISOControl)
} ?: badInput("Invalid name")

internal fun badInput(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, reason)

internal fun conflict(reason: String): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, reason)

internal fun missing(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND)

internal fun unauthorized(reason: String? = null): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED, reason)

internal fun forbidden(reason: String? = null): Nothing = throw ResponseStatusException(HttpStatus.FORBIDDEN, reason)
