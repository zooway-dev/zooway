package org.zooway.control.observability.inference.model

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus

internal const val MAX_SEARCH_REQUESTS = 4096
internal const val INFERENCE_READ_BATCH = 512
internal const val LEGACY_SEARCH_BYTES = 8L * 1024 * 1024
internal const val LEGACY_SEARCH_EVENTS = 128

internal fun searchTooBroad(detail: String): Nothing =
    throw ControlProblem(HttpStatus.BAD_REQUEST, "INFERENCE_SEARCH_TOO_BROAD", "keyword", uiText("inference.narrow", detail))
