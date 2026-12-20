package org.zooway.gateway.api

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
internal class BillingDashboardController(private val access: ManagedAccess, pools: HttpClientPools, settings: GatewayAccountSettings) {
    private val http = pools.controlClient().baseUrl(settings.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(settings.serviceToken) }.build()
    private val timeout = settings.timeout

    @GetMapping("$MODEL_API_PREFIX/v1/dashboard/billing/subscription","$MODEL_API_PREFIX/dashboard/billing/subscription")
    fun subscription(@RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?) =
        fetch("subscription", null, null, language)

    @GetMapping("$MODEL_API_PREFIX/v1/dashboard/billing/usage","$MODEL_API_PREFIX/dashboard/billing/usage")
    fun usage(@RequestParam(name="start_date") start: String?, @RequestParam(name="end_date") end: String?,
              @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?) =
        fetch("usage", start, end, language)

    private fun fetch(resource: String, start: String?, end: String?, language: String?) = access.identity().flatMap { identity ->
        http.get().uri { uri ->
            uri.path("/internal/accounts/keys/{key}/dashboard/{resource}").queryParam("revision",identity.revision())
            val variables = mutableMapOf("key" to identity.keyId().toString(),"resource" to resource)
            if (start != null) { uri.queryParam("start_date","{start}"); variables["start"] = start }
            if (end != null) { uri.queryParam("end_date","{end}"); variables["end"] = end }
            uri.build(variables)
        }.headers { if (language != null) it.set(HttpHeaders.ACCEPT_LANGUAGE, language) }.exchangeToMono { response ->
            response.bodyToMono(ByteArray::class.java).defaultIfEmpty(byteArrayOf()).map { bytes ->
                ResponseEntity.status(response.statusCode()).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(bytes)
            }
        }.timeout(timeout)
    }
}
