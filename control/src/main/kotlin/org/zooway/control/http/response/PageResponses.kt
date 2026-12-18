package org.zooway.control.http.response

import org.zooway.common.http.PageResponse
import org.zooway.control.config.PublicApiPaths
import org.zooway.control.http.PAGE_OUTCOME
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.MethodParameter
import org.springframework.core.annotation.Order
import org.springframework.core.io.Resource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import tools.jackson.databind.json.JsonMapper

@ControllerAdvice
@Order(2)
internal class PageResponses(private val json: JsonMapper) : ResponseBodyAdvice<Any>, HandlerInterceptor, WebMvcConfigurer {
    override fun supports(method: MethodParameter, converter: Class<out HttpMessageConverter<*>>) =
        PublicApiPaths.pageAudience(method.containingClass) != null

    override fun beforeBodyWrite(body: Any?, method: MethodParameter, type: MediaType, converter: Class<out HttpMessageConverter<*>>,
                                 request: ServerHttpRequest, response: ServerHttpResponse): Any? {
        val servlet = (request as ServletServerHttpRequest).servletRequest
        val status = (response as ServletServerHttpResponse).servletResponse.status
        if (servlet.method == "HEAD" || status !in 200..299 || body is ByteArray || body is Resource || body is StreamingResponseBody) return body
        val stringWriter = StringHttpMessageConverter::class.java.isAssignableFrom(converter)
        val explicitType = response.headers.contentType
        val produces = servlet.getAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE) as? Set<*>
        if (!type.isJson() && !(stringWriter && explicitType == null && produces.isNullOrEmpty())) return body
        val result = PageResponse.success(body)
        servlet.setAttribute(PAGE_OUTCOME, 200)
        response.setStatusCode(HttpStatus.OK)
        response.headers.remove(HttpHeaders.CONTENT_LENGTH)
        if (stringWriter) {
            response.headers.contentType = if (type.isJson()) type else MediaType.APPLICATION_JSON
            return json.writeValueAsString(result)
        }
        return result
    }

    override fun addInterceptors(registry: InterceptorRegistry) { registry.addInterceptor(this) }

    // MVC short-circuits void @ResponseStatus methods before it calls ResponseBodyAdvice.
    override fun postHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any, modelAndView: ModelAndView?) {
        if (handler !is HandlerMethod || PublicApiPaths.pageAudience(handler.beanType) == null) return
        if (request.method == "HEAD" || request.isAsyncStarted || response.isCommitted || request.getAttribute(PAGE_OUTCOME) != null) return
        if (response.status !in 200..299 || handler.method.returnType != Void.TYPE) return
        if (response.contentType?.let { !MediaType.parseMediaType(it).isJson() } == true) return
        response.status = 200
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        val bytes = json.writeValueAsBytes(PageResponse.success(null))
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
    }

    private fun MediaType.isJson() = type == "application" && (subtype == "json" || subtype.endsWith("+json"))
}
