package org.zooway.control.http.response

import org.zooway.control.db.controlRow
import org.springframework.core.MethodParameter
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
internal annotation class JdbcColumns

/** Public API field names for JDBC-backed endpoints. Native evidence and tariff dictionaries keep their original keys. */
@ControllerAdvice
@Order(0)
internal class ControlColumnResponse : ResponseBodyAdvice<Any> {
    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>) =
        returnType.hasMethodAnnotation(JdbcColumns::class.java)

    override fun beforeBodyWrite(body: Any?, returnType: MethodParameter, selectedContentType: MediaType,
                                 selectedConverterType: Class<out HttpMessageConverter<*>>, request: ServerHttpRequest,
                                 response: ServerHttpResponse): Any? {
        response.headers.add(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        if (selectedContentType.type != "application" || selectedContentType.subtype != "vnd.llmgateway.control.v1+json") return body
        return when (body) {
            is List<*> -> body.map(::record)
            else -> record(body)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun record(item: Any?): Any? {
        val row = item as? Map<String, Any?> ?: return item
        return controlRow(row).mapValues { (name, value) ->
            when (name) {
                "attempts", "adjustments", "rules" -> (value as? List<*>)?.map(::columns) ?: value
                "nativeEvidence" -> columns(value)
                else -> value
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun columns(value: Any?) = (value as? Map<String, Any?>)?.let(::controlRow) ?: value
}
