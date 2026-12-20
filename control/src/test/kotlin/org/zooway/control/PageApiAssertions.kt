package org.zooway.control

import org.zooway.control.http.ControlProblemHandler
import org.zooway.control.http.PageLocaleResolver
import org.zooway.control.http.response.ControlColumnResponse
import org.zooway.control.http.response.FinancialResponseAdvice
import org.zooway.control.http.response.PageResponses
import org.zooway.control.observability.RequestTraceFilter
import org.junit.jupiter.api.Assertions.*
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal fun StandaloneMockMvcBuilder.pageApi(mapper: JsonMapper): StandaloneMockMvcBuilder {
    val responses = PageResponses(mapper)
    return setControllerAdvice(ControlProblemHandler(), ControlColumnResponse(), FinancialResponseAdvice(mapper), responses)
        .setLocaleResolver(PageLocaleResolver())
        .addInterceptors(responses).addFilters<StandaloneMockMvcBuilder>(RequestTraceFilter())
}

internal fun MockHttpServletResponse.pageResult(mapper: JsonMapper, code: Int = 200): JsonNode {
    assertEquals(200, status)
    assertFalse(getHeader("X-Request-Id").isNullOrBlank())
    val body = mapper.readTree(contentAsByteArray)
    assertEquals(setOf("code","data","message"), body.propertyNames().toSet())
    assertEquals(code, body["code"].asInt(), body.toString())
    if (code == 200) assertEquals("", body["message"].asString()) else {
        assertTrue(body["data"].isNull)
        assertFalse(body["message"].asString().isBlank())
    }
    return body
}
