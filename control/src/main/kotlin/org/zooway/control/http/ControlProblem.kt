package org.zooway.control.http

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class ControlProblem(status: HttpStatus, code: String, field: String, detail: String, cause: Throwable? = null) :
    ResponseStatusException(status, detail, cause) {
    init {
        body.setProperty("code", code)
        body.setProperty("field", field)
    }
}
