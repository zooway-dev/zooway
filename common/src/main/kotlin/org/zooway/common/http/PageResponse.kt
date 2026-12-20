package org.zooway.common.http

import com.fasterxml.jackson.annotation.JsonInclude
import org.zooway.common.i18n.UiLanguage

/** HTTP contract shared by the Control page API and the Gateway's operator diagnostics. */
@JsonInclude(JsonInclude.Include.ALWAYS)
data class PageResponse(val code: Int, val data: Any?, val message: String) {
    companion object {
        fun success(data: Any?) = PageResponse(200, data, "")

        fun failure(code: Int, detail: String?, requestId: String, language: UiLanguage = UiLanguage.current()): PageResponse {
            val message = when {
                code == 500 -> language.text("page.internal", requestId)
                !detail.isNullOrBlank() -> detail
                code in knownCodes -> language.text("page.$code")
                else -> language.text("page.other", code)
            }
            return PageResponse(code, null, message)
        }

        private val knownCodes = setOf(400, 401, 403, 404, 405, 409, 412, 413, 415, 422, 429, 502, 503, 504)
    }
}
