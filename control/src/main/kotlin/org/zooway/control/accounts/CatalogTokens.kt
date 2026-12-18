package org.zooway.control.accounts

import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest

internal class CatalogTokens(private val adminToken: String?, private val serviceToken: String?) {
    init {
        require(listOfNotNull(adminToken, serviceToken).all { it.length in 32..512 } && (adminToken == null || adminToken != serviceToken)) {
            "Configure distinct catalog admin and service tokens of 32 to 512 characters"
        }
    }
    fun admin(request: HttpServletRequest) {
        request.operator()
    }
    fun service(request: HttpServletRequest) = check(request, serviceToken)
    private fun check(request: HttpServletRequest, token: String?) {
        if (token == null || !MessageDigest.isEqual(token.toByteArray(Charsets.UTF_8), request.bearer().toByteArray(Charsets.UTF_8))) unauthorized()
    }
}
