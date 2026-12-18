package org.zooway.control.config

import org.zooway.common.config.ADMIN_API_PREFIX
import org.zooway.common.config.PORTAL_API_PREFIX
import java.lang.reflect.Method
import org.springframework.boot.webmvc.autoconfigure.WebMvcRegistrations
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

/** SCIM controllers have one public path and return RFC 7644 responses with real HTTP status codes. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@java.lang.annotation.Inherited
internal annotation class ScimApi

/** Payment processors require an exact, versioned callback with a native HTTP acknowledgement. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@java.lang.annotation.Inherited
internal annotation class PaymentCallbackApi

/** Register the same MVC handler and conditions under the public API prefix and its Control-local paths. */
@Configuration(proxyBeanMethods = false)
internal class PublicApiPaths : WebMvcRegistrations {
    override fun getRequestMappingHandlerMapping() = object : RequestMappingHandlerMapping() {
        override fun getMappingForMethod(method: Method, handlerType: Class<*>): RequestMappingInfo? {
            val mapping = super.getMappingForMethod(method, handlerType) ?: return null
            val paths = mapping.patternValues
            val versioned = when (pageAudience(handlerType)) {
                "admin" -> paths.map { ADMIN_API_PREFIX + it.removePrefix("/admin") }
                "portal" -> paths.map { PORTAL_API_PREFIX + it }
                else -> return mapping
            }
            return mapping.mutate().paths(*(paths + versioned).toTypedArray()).build()
        }
    }

    companion object {
        private val apiRoot = PublicApiPaths::class.java.packageName.substringBeforeLast('.') + ".api"
        private val pageRoles = mapOf("$apiRoot.admin" to "admin", "$apiRoot.portal" to "portal")

        fun pageAudience(type: Class<*>): String? = if (type.isAnnotationPresent(ScimApi::class.java) ||
            type.isAnnotationPresent(PaymentCallbackApi::class.java)) null
            else pageRoles[type.packageName.substringBeforeLast('.')]
    }
}
