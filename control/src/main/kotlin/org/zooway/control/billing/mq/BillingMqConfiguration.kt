package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqOptions
import org.zooway.control.config.BillingBufferSettings
import org.zooway.control.observability.ingest.BillingEventFacade
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name=["zooway.storage-mode"], havingValue="mq")
internal class BillingMqConfiguration {
    @Bean(destroyMethod = "close")
    fun billingMqRuntime(env: Environment, repo: BillingOutboxRepo, tx: TransactionTemplate, mapper: ObjectMapper,
                         receiver: BillingEventFacade, context: ApplicationContext, buffers: BillingBufferSettings,
                         reports: ReportIngestionFacade): BillingMqService {
        val options = BillingMqOptions.from(env)
        val watermark = OutboxWatermark(buffers.dailyMaxPending, options.healthInterval.multipliedBy(2).plusSeconds(4))
        val accept = receiver::acceptBatch
        return BillingMqService(env, options, context,
            BillingQueueManager(repo, tx, mapper, accept),
            BillingOutboxManager(repo, tx, mapper, accept, watermark, buffers.outboxDays),
            reports::consumeObservations)
    }
}
