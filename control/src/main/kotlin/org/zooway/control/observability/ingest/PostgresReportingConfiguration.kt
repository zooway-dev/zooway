package org.zooway.control.observability.ingest

import org.zooway.control.config.LocalLogSettings
import org.zooway.control.observability.archive.RequestArchiveService
import org.zooway.control.observability.archive.TraceQuery
import org.zooway.control.observability.archive.TraceRepo
import org.zooway.control.observability.archive.TraceService
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.InferenceRecordService
import org.zooway.control.observability.local.LocalLogService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.DependsOn
import org.springframework.scheduling.annotation.EnableScheduling
import tools.jackson.databind.ObjectMapper

@Configuration(proxyBeanMethods = false)
@EnableScheduling
internal class PostgresReportingConfiguration {
    @Bean fun postgresTraces(query: TraceQuery, repository: TraceRepo, mapper: ObjectMapper, external: ExternalObservability) =
        TraceService(query, repository, mapper, external.elastic, external.archive)

    @Bean fun postgresReportStore(commits: ReportCommitService, mapper: ObjectMapper, traces: TraceService,
                                  events: BillingEventFacade, inference: InferenceRecordService, archives: RequestArchiveService,
                                  external: ExternalObservability) =
        ReportIngestionFacade(commits, mapper, traces, events::acceptBatch, inference, archives, external)

    @Bean
    @DependsOn("partitionMaintenance")
    @ConditionalOnProperty("control.local-observability.enabled", havingValue = "true")
    fun localLogReader(mapper: ObjectMapper, settings: LocalLogSettings, events: BillingEventFacade) =
        LocalLogService(mapper, settings, events::acceptBatch)
}
