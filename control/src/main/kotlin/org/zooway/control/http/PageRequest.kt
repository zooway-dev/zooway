package org.zooway.control.http

import org.zooway.common.config.isPublicPageApi
import org.zooway.common.access.paymentCallbackPath
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest

private val portalLocalRoots = listOf("/account", "/catalog", "/announcements", "/settings")
internal const val PAGE_OUTCOME = "org.zooway.control.pageOutcome"

internal fun HttpServletRequest.isPageRequest(): Boolean {
    val original = getAttribute(RequestDispatcher.ERROR_REQUEST_URI) as? String ?: requestURI
    val path = original.removePrefix(contextPath)
    if (paymentCallbackPath(path)) return false
    return isPublicPageApi(path) || portalLocalRoots.any { path == it || path.startsWith("$it/") }
}
