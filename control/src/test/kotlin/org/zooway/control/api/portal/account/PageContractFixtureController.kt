package org.zooway.control.api.portal.account

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.http.response.JdbcColumns
import org.springframework.context.annotation.Profile
import org.springframework.core.io.ByteArrayResource
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.math.BigDecimal

@Profile("page-contract-test")
@RestController
@RequestMapping("/account/contract")
internal class PageContractFixtureController {
    @GetMapping("/page") @JdbcColumns @FinancialResponse
    fun page() = ResponseEntity.ok().eTag("\"r1\"").cacheControl(CacheControl.noCache())
        .body(mapOf("total" to 1, "items" to listOf(42), "sale_amount" to BigDecimal("1.5260000000000000002")))

    @DeleteMapping("/empty") @ResponseStatus(HttpStatus.NO_CONTENT)
    fun empty() {}

    @GetMapping("/string") fun string() = "中文"
    @GetMapping("/trace") fun trace() = org.slf4j.MDC.get("requestId")
    @GetMapping("/nil") fun nil(): Map<String, Any>? = null
    @GetMapping("/text", produces = [MediaType.TEXT_PLAIN_VALUE]) fun text() = "raw"
    @GetMapping("/bytes", produces = [MediaType.APPLICATION_OCTET_STREAM_VALUE]) fun bytes() = byteArrayOf(0, 1, -1)
    @GetMapping("/resource") fun resource() = ByteArrayResource(bytes())
    @GetMapping("/stream") fun stream() = ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
        .body(StreamingResponseBody { it.write(bytes()) })
    @PostMapping("/body", consumes = [MediaType.APPLICATION_JSON_VALUE]) fun body(@RequestBody input: Map<String,Int>) = input
    @GetMapping("/param") fun param(@RequestParam quantity: Int) = quantity
    @GetMapping("/status/{status}") fun status(@PathVariable status: Int): String =
        throw ResponseStatusException(HttpStatus.valueOf(status), "operation rejected")
    @GetMapping("/duplicate") fun duplicate(): String = throw DuplicateKeyException("private constraint")
    @GetMapping("/bug") fun bug(): String = error("private SQL and stack")
}
