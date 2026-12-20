package org.zooway.control.http

import jakarta.servlet.http.HttpServletRequest
import java.util.Locale
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver
import org.zooway.common.i18n.UiLanguage

/** DispatcherServlet scopes this locale to the request, including error dispatches. */
@Component("localeResolver")
internal class PageLocaleResolver : AcceptHeaderLocaleResolver() {
    override fun resolveLocale(request: HttpServletRequest): Locale =
        UiLanguage.from(request.getHeader(HttpHeaders.ACCEPT_LANGUAGE)).locale
}
