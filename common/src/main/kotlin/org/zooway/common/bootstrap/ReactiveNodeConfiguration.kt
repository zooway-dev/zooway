package org.zooway.common.bootstrap

import org.zooway.common.catalog.CatalogRefresh
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.DelegationSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NettyListenBacklog
import org.zooway.common.config.NodeSettings
import org.zooway.common.files.UploadWorkCleaner
import org.zooway.common.lifecycle.InFlightCallPhases
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.metrics.NodeMetricsController
import org.zooway.common.metrics.RuntimeNodeReporter
import org.zooway.common.observability.reporting.RuntimeLogReporter
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

/** Install one catalog poller, reporter, metrics endpoint and shutdown registry per reactive JVM. */
@Configuration(proxyBeanMethods = false)
@Import(
    ControlClientSettings::class, DelegationSettings::class, NodeSettings::class, LogReportingSettings::class,
    LocalDiskSettings::class, UploadWorkCleaner::class, HttpClientPools::class, NettyListenBacklog::class,
    CatalogRefresh::class, RuntimeLogReporter::class, RuntimeNodeReporter::class, NodeMetricsController::class,
    InFlightCalls::class, InFlightCallPhases::class, org.zooway.common.billing.mq.BillingMqNode::class,
    org.zooway.common.slots.SlotAdmission::class, org.zooway.common.observability.reporting.SlotRuntime::class,
)
class ReactiveNodeConfiguration
