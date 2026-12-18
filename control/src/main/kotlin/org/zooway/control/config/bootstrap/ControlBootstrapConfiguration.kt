package org.zooway.control.config.bootstrap

import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.config.SystemConfigRepo
import java.time.Duration
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.annotation.EnableTransactionManagement

@ConfigurationProperties("control.accounts")
internal class ControlDatabaseSettings(val jdbcUrl: String, val dbUser: String, val dbPassword: String,
    val initialAdminPassword: String = "", val initialPortalPassword: String = "", val maxPoolSize: Int = 16,
    val walletReserveMaxConcurrent: Int = 8, val walletReserveMaxWaiters: Int? = null,
    val walletReserveAcquireTimeout: Duration = Duration.ofMillis(200), val walletReserveLockTimeout: Duration = Duration.ofMillis(250),
    val personalWalletCurrency: String = "CNY")

@ConfigurationProperties("control.read-replica")
internal class ReadReplicaSettings(
    val jdbcUrl: String = "", val dbUser: String? = null, val dbPassword: String? = null,
    val maxPoolSize: Int = 4, val connectionTimeout: Duration = Duration.ofSeconds(1),
    val statementTimeout: Duration = Duration.ofSeconds(5),
)

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableTransactionManagement
internal class ControlBootstrapConfiguration {
    // Embedded Control refreshes its child context without running Spring Boot's ApplicationRunners.
    @Bean fun initializeSiteName(env: Environment, config: SystemConfigRepo) = SmartInitializingSingleton {
        val name = env.getRequiredProperty("zooway.site.initial-name").trim()
        require(name.length in 1..120 && name.none(Char::isISOControl)) {
            "ZOOWAY_SITE_NAME must contain 1 to 120 characters after trimming, with no control characters"
        }
        config.initializeSiteName(name)
    }

    @Bean fun walletReserveGate(settings: ControlDatabaseSettings, tomcat: TomcatServerProperties): WalletReserveGate {
        val limit = settings.walletReserveMaxConcurrent
        val servletThreads = tomcat.threads.max
        // Keep at least a quarter of the worker threads available for reports, releases, heartbeats and snapshots.
        val admissionThreads = servletThreads - maxOf(1, Math.ceilDiv(servletThreads, 4))
        require(limit in 1..admissionThreads) { "Wallet reserve pool of $limit exceeds the servlet admission budget of $admissionThreads" }
        val requested = settings.walletReserveMaxWaiters ?: 128
        return WalletReserveGate(limit, minOf(requested, admissionThreads - limit), settings.walletReserveAcquireTimeout)
    }

    @Bean fun initializeOperator(settings: ControlDatabaseSettings, operators: OperatorAccountService) = ApplicationRunner {
        if (settings.initialAdminPassword.isNotEmpty() || settings.initialPortalPassword.isNotEmpty())
            operators.initialize("admin", settings.initialAdminPassword, settings.initialPortalPassword, null, "installation")
    }
}
