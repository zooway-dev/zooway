package org.zooway.gateway.embedded

import org.zooway.gateway.control.ControlDestination
import org.zooway.control.ControlApplication
import org.zooway.common.lifecycle.EmbeddedGatewayDraining
import org.springframework.beans.factory.DisposableBean
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.io.support.ResourcePropertySource
import org.springframework.web.context.support.StandardServletEnvironment
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.security.SecureRandom
import java.util.Base64


/** Resolve Control before Gateway and an embedded Protocol bind their HTTP clients. */
class GatewayControlInitializer : ApplicationContextInitializer<GenericApplicationContext> {
    override fun initialize(context: GenericApplicationContext) {
        val env = context.environment
        if (!env.containsProperty("gateway.control-mode")) return
        val remote = env.value("gateway.control-base-url") ?: env.value("gateway.accounts.control-url") ?: env.value("control.base-url")
        val mode = env.value("gateway.control-mode") ?: if (remote == null) "embedded" else "remote"
        val accountToken = env.value("gateway.accounts.service-token") ?: env.value("control.accounts.service-token")
        val catalogToken = env.value("control.catalog.service-token") ?: accountToken
        val settings = mutableMapOf<String, Any>()
        val url = when (mode) {
            "remote" -> {
                catalogToken?.let { settings["control.catalog.service-token"] = it }
                accountToken?.let { settings["gateway.accounts.service-token"] = it }
                controlOrigin(remote ?: "http://127.0.0.1:8081")
            }
            "embedded" -> {
                val privateToken = accountToken ?: Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
                settings["control.catalog.service-token"] = catalogToken ?: privateToken
                settings["control.accounts.service-token"] = privateToken
                settings["gateway.accounts.service-token"] = privateToken
                embedded(context, settings)
            }
            else -> error("gateway.control-mode must be embedded or remote")
        }
        settings["control.base-url"] = url.toASCIIString()
        settings["gateway.control-embedded-active"] = (mode == "embedded")
        settings["gateway.accounts.control-url"] = url.toASCIIString()
        env.propertySources.addFirst(MapPropertySource("gatewayControlConnection", settings))
        context.beanFactory.registerSingleton("controlDestination", ControlDestination(url))
    }

    private fun embedded(gateway: GenericApplicationContext, tokens: Map<String, Any>): URI {
        val env = gateway.environment
        val address = InetAddress.getByName(env.getRequiredProperty("gateway.control-embedded-address"))
        val port = env.getRequiredProperty("gateway.control-embedded-port", Int::class.java)
        require(port in 0..65535) { "Invalid gateway.control-embedded-port" }
        val child = AnnotationConfigServletWebServerApplicationContext()
        child.id = "${gateway.id}:control"
        child.environment = controlEnvironment(env, tokens + mapOf("server.address" to address.hostAddress, "server.port" to port))
        child.beanFactory.conversionService = ApplicationConversionService.getSharedInstance()
        child.register(ControlApplication::class.java)
        try {
            child.refresh()
            gateway.addApplicationListener { event ->
                if (event is ContextClosedEvent && event.applicationContext === gateway)
                    child.publishEvent(EmbeddedGatewayDraining)
            }
            // Destruction follows Gateway's graceful HTTP, Protocol and log-report lifecycle phases.
            gateway.defaultListableBeanFactory.registerDisposableBean("embeddedControl", DisposableBean(child::close))
            val host = if (address.isAnyLocalAddress) (if (address is Inet6Address) "::1" else "127.0.0.1") else address.hostAddress
            return URI("http", null, host, requireNotNull(child.webServer).port, null, null, null)
        } catch (failure: Throwable) {
            child.close()
            throw failure
        }
    }

    private fun controlEnvironment(parent: ConfigurableEnvironment, privateSettings: Map<String, Any>): StandardServletEnvironment {
        val child = StandardServletEnvironment()
        child.conversionService = parent.conversionService
        child.setActiveProfiles(*parent.activeProfiles)
        for (source in parent.propertySources) {
            if (source.name != "configurationProperties") child.propertySources.addLast(source)
        }
        child.propertySources.addLast(ResourcePropertySource("classpath:org/zooway/control/control-defaults.properties"))
        child.propertySources.addFirst(MapPropertySource("embeddedControlServer", privateSettings + mapOf(
            "spring.application.name" to "control", "spring.main.web-application-type" to "servlet",
            "control.embedded-in-gateway" to true,
            "spring.cloud.gateway.server.webflux.enabled" to false, "spring.cloud.gateway.enabled" to false,
            "server.ssl.enabled" to false, "server.servlet.context-path" to "",
        )))
        ConfigurationPropertySources.attach(child)
        return child
    }

    private fun Environment.value(name: String) = getProperty(name)?.takeIf(String::isNotBlank)

    private fun controlOrigin(value: String): URI {
        val uri = runCatching { URI.create(value) }.getOrNull()
        requireNotNull(uri) { "Expected an HTTP(S) Control origin" }
        require(uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
            uri.rawPath in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null) { "Expected an HTTP(S) Control origin" }
        return uri
    }
}
