package org.zooway.protocol.provider

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.ChatCredentials
import org.zooway.protocol.catalog.StaticKeyAuth
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.provider.ark.ArkSettings
import org.zooway.protocol.provider.ark.ArkTransport
import org.zooway.protocol.provider.bailian.BailianSettings
import org.zooway.protocol.provider.bailian.BailianTransport
import org.zooway.protocol.provider.bedrock.BedrockAuth
import org.zooway.protocol.provider.bedrock.BedrockTransport
import org.zooway.protocol.provider.vertex.VertexAuth
import org.zooway.protocol.provider.vertex.VertexAuthFailure
import org.zooway.protocol.provider.vertex.VertexClaudeWire
import org.zooway.protocol.provider.vertex.VertexGeminiWire
import org.zooway.protocol.provider.vertex.VertexTransport
import java.net.URI
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
import org.springframework.core.env.SystemEnvironmentPropertySource
import tools.jackson.databind.json.JsonMapper

internal class ProviderTransportTest {
    @Test fun providerBeansBindDeploymentVariablesWithoutInheritingAnotherRegionsCredentials() {
        AnnotationConfigApplicationContext().use { context ->
            val source = SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
            context.environment.propertySources.replace(source, SystemEnvironmentPropertySource(source, mapOf(
                "PROTOCOL_BAILIAN_WORKSPACEID" to "workspace",
                "PROTOCOL_BAILIAN_APIKEYENV" to "BEIJING_FIXTURE",
                "PROTOCOL_BAILIAN_PROXY_TYPE" to "http",
                "PROTOCOL_BAILIAN_PROXY_HOST" to "local.test",
                "PROTOCOL_BAILIAN_PROXY_PORT" to "1234",
                "PROTOCOL_ARK_BASEURL" to "https://ark.test",
                "PROTOCOL_ARK_APIKEYENV" to "ARK_FIXTURE",
                "PROTOCOL_ARK_ENABLED" to "false",
            )))
            context.register(BailianTransport::class.java, ArkTransport::class.java)
            context.refresh()
            val bailian = context.getBean(BailianTransport::class.java)
            val beijing = requireNotNull(bailian.settings(BailianSettings.PROVIDER, null, null))
            assertEquals("workspace.cn-beijing.maas.aliyuncs.com", beijing.baseUrl.host)
            assertEquals("BEIJING_FIXTURE", beijing.apiKeyEnv)
            assertEquals(1234, bailian.staticProxy?.port)
            val other = requireNotNull(bailian.settings("bailian.second", URI("https://other.test"), null))
            assertNull(other.apiKeyEnv)
            assertNull(other.proxy.host)
            val ark = context.getBean(ArkSettings::class.java)
            assertEquals("ark.test", ark.baseUrl.host)
            assertEquals("ARK_FIXTURE", ark.apiKeyEnv)
            assertNull(context.getBean(ArkTransport::class.java).settings(ArkSettings.PROVIDER, ark.baseUrl, beijing))
        }
    }

    @Test fun signerAndWireSelectionIncludesCustomCloudProviderIds() {
        val adc = VertexAuth(JsonMapper.shared(), { error("No external calls") }, { null }, Path.of("."))
        val vertex = VertexTransport()
        val bedrock = BedrockTransport()
        val sigV4 = BedrockAuth()
        val credentials = ChatCredentials(listOf(adc, sigV4))
        assertSame(StaticKeyAuth, credentials.provider(UpstreamAuth.BEARER))
        assertSame(sigV4, credentials.provider(UpstreamAuth.AWS_SIGV4))
        assertSame(adc, credentials.provider(UpstreamAuth.GOOGLE_ADC))
        assertThrows(IllegalArgumentException::class.java) { ChatCredentials(listOf(adc, adc)) }
        assertSame(VertexClaudeWire, vertex.wire("custom", ChatApi.MESSAGES, UpstreamAuth.GOOGLE_ADC))
        assertSame(VertexGeminiWire, vertex.wire("custom", ChatApi.GEMINI, UpstreamAuth.GOOGLE_ADC))
        assertSame(VertexGeminiWire, vertex.wire("google-vertex", ChatApi.GEMINI, UpstreamAuth.GOOGLE_KEY))
        assertNull(vertex.wire("custom", ChatApi.GEMINI, UpstreamAuth.GOOGLE_KEY))
        assertEquals("credential_refresh", adc.failureStage(VertexAuthFailure("credential_refresh")))
        val resource = URI("https://example.test/v1/projects/test/locations/global/publishers/google")
        assertEquals("/v1/projects/test/locations/global/publishers/anthropic", adc.baseUrl(resource, ChatApi.MESSAGES).path)
        assertThrows(IllegalArgumentException::class.java) { adc.baseUrl(resource, ChatApi.CHAT_COMPLETIONS) }
        val converse = bedrock.conversation
        converse.validate(UpstreamAuth.BEARER, false)
        converse.validate(UpstreamAuth.AWS_SIGV4, false)
        assertThrows(IllegalArgumentException::class.java) { converse.validate(UpstreamAuth.AWS_SIGV4, true) }
        assertThrows(IllegalArgumentException::class.java) { converse.validate(UpstreamAuth.X_API_KEY, false) }
    }
}
