package org.zooway.control.taskconcurrency

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class TaskConcurrencyDenied(val scope: String) : ResponseStatusException(
    if (scope == "PROVIDER") HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.TOO_MANY_REQUESTS,
    "Task concurrency exhausted at $scope",
)
