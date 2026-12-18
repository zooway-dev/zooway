package org.zooway.control.api.internal.observability

import org.zooway.common.http.PageResponse
import org.zooway.common.access.scimPath
import org.zooway.control.http.REQUEST_ID_HEADER
import org.zooway.control.http.controlRequestId
import org.zooway.control.http.isPageRequest
import org.zooway.control.http.pageFailure
import org.zooway.control.http.scimFailure
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.ServletException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.web.WebProperties
import org.springframework.boot.webmvc.autoconfigure.error.BasicErrorController
import org.springframework.boot.webmvc.autoconfigure.error.ErrorViewResolver
import org.springframework.boot.webmvc.error.ErrorAttributes
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.View
import tools.jackson.databind.json.JsonMapper

@Controller
@RequestMapping("\${spring.web.error.path:\${server.error.path:/error}}")
internal class ControlErrorController(attributes: ErrorAttributes, properties: WebProperties, views: ObjectProvider<ErrorViewResolver>,
                                     private val json: JsonMapper) : ErrorController {
    private val defaults = BasicErrorController(attributes, properties.error, views.orderedStream().toList())

    @RequestMapping
    fun error(request: HttpServletRequest): ResponseEntity<*> {
        scim(request)?.let { return it }
        if (!request.isPageRequest()) return defaults.error(request)
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .header(REQUEST_ID_HEADER, request.controlRequestId()).body(failure(request))
    }

    @RequestMapping(produces = [MediaType.TEXT_HTML_VALUE])
    fun errorHtml(request: HttpServletRequest, response: HttpServletResponse): ModelAndView {
        scim(request)?.let { failure -> return ModelAndView(View { _, _, output ->
            output.status = failure.statusCode.value()
            failure.headers.forEach { name, values -> output.setHeader(name, values.joinToString(", ")) }
            output.outputStream.write(json.writeValueAsBytes(failure.body))
        }) }
        if (!request.isPageRequest()) return defaults.errorHtml(request, response)
        return ModelAndView(View { _, _, output ->
            output.status = 200
            output.contentType = MediaType.APPLICATION_JSON_VALUE
            output.setHeader(REQUEST_ID_HEADER, request.controlRequestId())
            output.outputStream.write(json.writeValueAsBytes(failure(request)))
        })
    }

    private fun failure(request: HttpServletRequest): PageResponse {
        val error = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) as? Throwable
        val status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int
        return pageFailure(request, (error as? ServletException)?.rootCause ?: error, status?.takeIf { it in 400..599 } ?: 500)
    }

    private fun scim(request: HttpServletRequest): ResponseEntity<*>? {
        val path = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) as? String ?: return null
        if (!scimPath(path.removePrefix(request.contextPath))) return null
        val error = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) as? Throwable
        return scimFailure(request, (error as? ServletException)?.rootCause ?: error,
            request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int ?: 500)
    }
}
