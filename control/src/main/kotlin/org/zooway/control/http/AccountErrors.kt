package org.zooway.control.http

import org.springframework.http.HttpStatus

internal fun operatorPasswordConflict(field: String) = ControlProblem(HttpStatus.BAD_REQUEST,
    "OPERATOR_PASSWORD_CONFLICT", field, "Choose different operator and portal passwords.")
