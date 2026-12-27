package org.zooway.control.api.admin.accounts

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator
import org.zooway.control.accounts.operator.NavigationService
import org.zooway.control.http.badInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
internal class NavigationController(private val accounts: AccountCredentialsService, private val navigation: NavigationService) {
    @GetMapping("/admin/me/navigation-preferences")
    fun personal(request: HttpServletRequest) = access(request, false)

    @PutMapping("/admin/me/navigation-preferences")
    fun savePersonal(request: HttpServletRequest, @RequestBody body: JsonNode) = access(request, false, body)

    @GetMapping("/admin/settings/site/navigation")
    fun site(request: HttpServletRequest) = access(request, true)

    @PutMapping("/admin/settings/site/navigation")
    fun saveSite(request: HttpServletRequest, @RequestBody body: JsonNode) = access(request, true, body)

    private fun access(request: HttpServletRequest, site: Boolean, body: JsonNode? = null): ResponseEntity<Map<String, Any>> {
        if (request.parameterMap.isNotEmpty()) badInput(uiText("navigation.invalid"))
        val user = request.operator().userId
        val digest = accounts.operatorDigest(request)
        val result = if (body == null) navigation.read(user, digest, site) else navigation.save(user, digest, site, body)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }
}
