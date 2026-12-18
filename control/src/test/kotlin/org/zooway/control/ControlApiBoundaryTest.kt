package org.zooway.control

import org.zooway.common.lifecycle.Readiness
import org.zooway.control.config.PublicApiPaths
import org.zooway.control.config.ScimApi
import org.zooway.control.config.PaymentCallbackApi
import javax.lang.model.SourceVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.mock.env.MockEnvironment
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

internal class ControlApiBoundaryTest {
    private fun audience(type: Class<*>, path: String): String {
        if (path == Readiness.PATH) return "internal"
        if (path == "/error") {
            assertTrue(ErrorController::class.java.isAssignableFrom(type), type.name)
            return "internal"
        }
        return when (val prefix = path.removePrefix("/").substringBefore('/')) {
            "admin", "internal" -> prefix
            else -> "portal"
        }
    }

    @Test
    fun `each MVC mapping belongs to its caller and delegates transactions to services`() {
        val root = "org.zooway.control"
        val scan = ClassPathScanningCandidateComponentProvider(false)
        scan.addIncludeFilter(AnnotationTypeFilter(Controller::class.java))
        val transactions = AnnotationTransactionAttributeSource()
        val routes = object : RequestMappingHandlerMapping() {
            init { setEmbeddedValueResolver(MockEnvironment()::resolveRequiredPlaceholders) }

            fun paths(type: Class<*>) = type.declaredMethods
                .filterNot { it.isBridge || it.isSynthetic }
                .flatMap { method ->
                    val mapping = getMappingForMethod(method, type) ?: return@flatMap emptyList()
                    assertNull(transactions.getTransactionAttribute(method, type),
                        "${type.simpleName}.${method.name} opens a transaction on an HTTP handler")
                    mapping.patternValues
                }
        }
        val roles = mutableSetOf<String>()
        for (bean in scan.findCandidateComponents(root)) {
            val type = Class.forName(requireNotNull(bean.beanClassName), false, javaClass.classLoader)
            val rolePackage = type.packageName.substringBeforeLast('.')
            val domain = type.packageName.substringAfterLast('.')
            assertTrue(SourceVersion.isIdentifier(domain) && !SourceVersion.isKeyword(domain), type.name)
            assertTrue(rolePackage in setOf("$root.api.admin", "$root.api.portal", "$root.api.internal"), type.name)
            for (path in routes.paths(type)) {
                val role = audience(type, path)
                assertEquals("$root.api.$role", rolePackage, "${type.simpleName} serves $path")
                val pageRole = role.takeUnless { it == "internal" || type.isAnnotationPresent(ScimApi::class.java) ||
                    type.isAnnotationPresent(PaymentCallbackApi::class.java) }
                assertEquals(pageRole, PublicApiPaths.pageAudience(type), "${type.simpleName} page contract for $path")
                roles.add(role)
            }
        }
        assertEquals(setOf("admin", "portal", "internal"), roles)
    }
}
