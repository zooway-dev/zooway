package org.zooway.protocol.provider.bailian

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.media.MediaApi
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.TaskSubmission
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.*
import org.zooway.protocol.config.ProtocolBodySettings
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.media.findListedMediaTask
import org.zooway.protocol.registry.EndpointRegistry
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.util.unit.DataSize
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BailianRegionTest {
    private val mapper = JsonMapper.shared()
    private val singapore = "bailian.second"
    private val origin = "https://studio-1.ap-southeast-1.maas.aliyuncs.com"
    private val wan = "wan2.7-t2v-2026-06-12"

    private fun registry(pools: HttpClientPools): EndpointRegistry {
        val size = DataSize.ofMegabytes(1)
        val clients = ProviderHttpClients(pools, WebClient.builder(), ProtocolBodySettings(size, size))
        val credentials = object : ChatCredentials(emptyList()) {
            override fun validate(auth: UpstreamAuth, reference: String?, url: URI, trustedBase: URI, proxy: UpstreamProxy) =
                requireNotNull(reference) { "Missing fixture key" }
        }
        val names = ChatApi.entries.map { it.profile } + BailianSettings.chatProfiles.values
        val settings = ProviderProperties(validationProfiles = names.associateWith { "classpath:/validation/$it.json" })
        val transport = BailianTransport(BailianSettings(workspaceId = "original", apiKeyEnv = "BEIJING_FIXTURE"))
        val chats = ChatApi.entries.filter { it.profile in BailianSettings.chatProfiles }.map { entry ->
            object : ChatClient {
                override val api = entry
                override val protocol = entry.profile
                override fun execute(request: ObjectNode, downstream: ServerHttpResponse, execution: ChatExecution): Mono<Void> =
                    error("No network calls in a catalog test")
            }
        }
        return EndpointRegistry(settings, chats, listOf(BailianChatTokenUsage(), BailianResponsesTokenUsage(), BailianMessagesTokenUsage()),
            mapper, credentials, clients, listOf(transport), emptyList(), TestProviders.prepaidPolicies, TestProviders.formatProviders)
    }

    @Test fun mixedDispatchRequiresCurrentRevisionPublishedTargetAndOutputGrant() {
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val registry = registry(pools)
            val api = ChatApi.CHAT_COMPLETIONS
            val chat = setOf(api.profile)
            val providers = listOf(RuntimeCatalog.Provider(BailianSettings.PROVIDER, null, null),
                RuntimeCatalog.Provider(singapore, origin, "SG_FIXTURE"))
            val endpoints = providers.map { RuntimeCatalog.Endpoint(it.id(), it.id(), it.id(), null, null, chat,
                null, emptyMap(), null, null, true, emptySet(), chat, "passed", "", emptyMap(), 4096L, emptyMap()) }
            val ids = providers.map { it.id() }
            val mixed = mapOf(api.profile to RuntimeCatalog.MixedRoute(ids, 32768L, 4096L))
            val publication = RuntimeCatalog.Publication("alias", BailianSettings.PROVIDER, ids,
                emptyMap(), mapOf(api.profile to emptyList()), mixed)
            registry.prepare(RuntimeCatalog(7, providers, endpoints, listOf(publication), emptyList(), null))()
            assertNull(registry.mixedRoute(singapore, api, "alias", 6, 100L))
            assertNull(registry.mixedRoute(singapore, api, "other", 7, 100L))
            assertNull(registry.mixedRoute(singapore, api, "alias", 7, null))
            assertNull(registry.mixedRoute(singapore, api, "alias", 7, 4097L))
            assertNull(registry.mixedRoute(singapore, ChatApi.RESPONSES, "alias", 7, 100L))
            assertEquals(singapore, registry.mixedRoute(singapore, api, "alias", 7, 4096L)?.endpoint?.providerId)
            assertNotNull(registry.mixedRoute(BailianSettings.PROVIDER, api, "alias", 7, null))
        } finally {
            pools.close()
        }
    }

    @Test fun regionalCatalogKeepsHostsCredentialsAndAsyncTraceSeparate() {
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val registry = registry(pools)
            val providers = listOf(RuntimeCatalog.Provider(BailianSettings.PROVIDER, null, null),
                RuntimeCatalog.Provider(singapore, origin, "SG_FIXTURE"),
                RuntimeCatalog.Provider("bailian.no-key", origin, null),
                RuntimeCatalog.Provider("bailian.no-host", null, "SG_FIXTURE"))
            val apis = BailianSettings.chatProfiles.keys + MediaApi.VIDEO.id + REALTIME_API
            val endpoints = providers.map { RuntimeCatalog.Endpoint(it.id(), it.id(), wan, null, null, apis,
                null, emptyMap(), null, null, true, setOf(MediaApi.VIDEO.id), apis, "pending", "", emptyMap(), null, emptyMap()) }
            registry.prepare(RuntimeCatalog(1, providers, endpoints, emptyList(), emptyList(), null))()
            assertEquals(setOf("bailian.no-host", "bailian.no-key"),
                registry.endpointChecks.filter { it.error() != null }.map { it.endpointId() }.toSet())
            val beijing = requireNotNull(registry[BailianSettings.PROVIDER, ChatApi.CHAT_COMPLETIONS]).endpoint
            assertEquals("original.cn-beijing.maas.aliyuncs.com", beijing.baseUrl.host)
            assertEquals("BEIJING_FIXTURE", beijing.apiKeyEnv)
            for (api in listOf(ChatApi.CHAT_COMPLETIONS, ChatApi.RESPONSES, ChatApi.MESSAGES)) {
                val route = requireNotNull(registry[singapore, api])
                val path = if (api == ChatApi.MESSAGES) "/apps/anthropic" else "/compatible-mode/v1"
                assertEquals(URI(origin + path), route.endpoint.baseUrl)
                assertEquals("SG_FIXTURE", route.endpoint.apiKeyEnv)
                assertEquals(BailianSettings.chatProfiles[api.profile], route.format.id)
            }
            val voice = requireNotNull(registry.native(singapore, REALTIME_API))
            assertEquals("studio-1.ap-southeast-1.maas.aliyuncs.com", BailianRealtimeEvents.uri(voice).host)
            val video = requireNotNull(registry.native(singapore, MediaApi.VIDEO.id, existing = true))
            assertEquals(singapore, video.providerId)
            assertEquals("SG_FIXTURE", video.apiKeyEnv)
            checkTaskLookup(video, requireNotNull(registry.native(BailianSettings.PROVIDER, MediaApi.VIDEO.id)))
        } finally {
            pools.close()
        }
    }

    private fun checkTaskLookup(video: UpstreamEndpoint, other: UpstreamEndpoint) {
        val start = Instant.now()
        val trace = ProviderTaskTrace(singapore, wan, "create-1", start)
        val task = TaskSubmission("r", "a", "owner", MediaApi.VIDEO.id, video.id, wan, null, start.toEpochMilli(),
            start.toEpochMilli(), trace, 0, false, null, null, null, null)
        val result = findListedMediaTask(task, BailianVideo(), video) { url ->
            assertEquals(origin + "/api/v1/tasks", url.toString().substringBefore('?'))
            val response = mapper.createObjectNode().put("page_no", 1).put("total_page", 1)
            response.putArray("data").addObject().put("model_name", wan).put("gmt_create", start.toEpochMilli())
                .put("request_id", "create-1").put("task_id", "sg-task")
            Mono.just(response)
        }.block()
        assertEquals("sg-task", result?.nativeId())
        assertNull(findListedMediaTask(task, BailianVideo(), other) { error("Must not query Beijing") }.block())
    }

    @Test fun wan27PrepaidForwardsTheApprovedResolution() {
        val limits = MediaPrepaidLimits(null, 0, 5, null, null, null, "720p")
        val body = mapper.createObjectNode().put("model", wan)
        body.putObject("input").put("prompt", "a red ball")
        body.putObject("parameters").put("duration", 2)
        preparePrepaidBailianVideo(body, wan, limits)
        assertEquals("720P", body.at("/parameters/resolution").asString(""))
        assertEquals(2, body.at("/parameters/duration").intValue())
        body.withObjectProperty("parameters").put("resolution", "1080P")
        assertThrows(ResponseStatusException::class.java) { preparePrepaidBailianVideo(body, wan, limits) }
        val usage = bailianMediaUsage(mapper.readTree("""{"SR":720,"duration":2,"video_count":1}"""))
        assertEquals(720, usage?.get("SR")?.intValue())
    }
}
