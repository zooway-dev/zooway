package org.zooway.gateway.api

import org.zooway.common.access.CustomerRates
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.customerrate.CustomerRateAdmission
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

@RestController
internal class CustomerRateCallbackController(private val rates: CustomerRateAdmission,settings: GatewayAccountSettings) {
    private val token = settings.serviceToken

    @PostMapping(CustomerRates.PRIVATE_TOKEN_PATH)
    fun arm(@RequestHeader(HttpHeaders.AUTHORIZATION,required=false) credential: String?, @RequestBody turn: CustomerRates.Turn): Mono<ResponseEntity<Void>> {
        if (token.isBlank() || !CustomerRates.proofMatches(turn.authorization(token), credential))
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        return rates.arm(turn).then(Mono.fromSupplier {
            ResponseEntity.noContent().header(CustomerRates.TURN_RECEIPT, turn.receipt(token)).build<Void>()
        })
    }
}
