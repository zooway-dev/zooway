package org.zooway.protocol

import org.zooway.common.config.HttpClientPools
import org.zooway.protocol.batch.BatchProviderAdapter
import org.zooway.protocol.catalog.ChatCredentials
import org.zooway.protocol.catalog.UpstreamAuthProvider
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.config.ProtocolBodySettings
import org.zooway.protocol.llm.transport.ChatClient
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.validation.PrepaidChatPolicy
import org.zooway.protocol.llm.validation.RequestFormatProvider
import org.zooway.protocol.media.MediaApiHandler
import org.zooway.protocol.realtime.RealtimeSessionAdapter
import org.zooway.protocol.transport.ProviderHttpClients
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner
import org.springframework.core.type.filter.AssignableTypeFilter
import org.springframework.util.unit.DataSize
import org.springframework.web.reactive.function.client.WebClient
import tools.jackson.databind.json.JsonMapper

/** Discover the actual plugins once. Tests supply their own exchange and never fetch cloud credentials. */
internal object TestProviders {
    val prepaidPolicies: List<PrepaidChatPolicy>
    val formatProviders: List<RequestFormatProvider>
    val media: List<MediaApiHandler>
    val realtime: List<RealtimeSessionAdapter>
    val batch: List<BatchProviderAdapter>
    val usage: List<ChatUsageFormat>
    val transports: List<ProviderTransportFactory>
    val credentials: ChatCredentials

    init {
        AnnotationConfigApplicationContext().use { context ->
            val pools = HttpClientPools(context.environment)
            try {
                val size = DataSize.ofMegabytes(1)
                val builder = WebClient.builder().exchangeFunction { error("Unexpected network call during plugin binding") }
                val clients = ProviderHttpClients(pools, builder, ProtocolBodySettings(size, size))
                context.beanFactory.registerSingleton("mapper", JsonMapper.shared())
                context.beanFactory.registerSingleton("clients", clients)
                val scan = ClassPathBeanDefinitionScanner(context)
                scan.addExcludeFilter(AssignableTypeFilter(ChatClient::class.java))
                scan.scan("org.zooway.protocol.provider")
                context.refresh()
                prepaidPolicies = context.getBeansOfType(PrepaidChatPolicy::class.java).values.toList()
                formatProviders = context.getBeansOfType(RequestFormatProvider::class.java).values.toList()
                media = context.getBeansOfType(MediaApiHandler::class.java).values.toList()
                realtime = context.getBeansOfType(RealtimeSessionAdapter::class.java).values.toList()
                batch = context.getBeansOfType(BatchProviderAdapter::class.java).values.toList()
                usage = context.getBeansOfType(ChatUsageFormat::class.java).values.toList()
                transports = context.getBeansOfType(ProviderTransportFactory::class.java).values.toList()
                credentials = ChatCredentials(context.getBeansOfType(UpstreamAuthProvider::class.java).values.toList())
            } finally {
                pools.close()
            }
        }
    }
}
