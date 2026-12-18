package org.zooway.control.api.portal.catalog

import org.zooway.control.publishing.ModelApiAddressFacade
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class ModelApiAddressController(private val address: ModelApiAddressFacade) {
    @GetMapping("/settings/model-api-base")
    fun current() = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(address.current())
}
