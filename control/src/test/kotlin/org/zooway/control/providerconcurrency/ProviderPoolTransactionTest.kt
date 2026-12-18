package org.zooway.control.providerconcurrency

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.admin.routing.ProviderConcurrencyAdminController
import org.zooway.control.asTestOperator
import org.zooway.control.catalog.ModelCatalogRepo
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.web.server.ResponseStatusException

internal class ProviderPoolTransactionTest {
    @EnableTransactionManagement
    private class Transactions

    @Test
    fun `unknown endpoint rolls back creation of the pool through the HTTP handler`() {
        PostgresFixture.open().use { pg ->
            AnnotationConfigApplicationContext().use { context ->
                val env = MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                    .withProperty("control.accounts.service-token", UUID.randomUUID().toString())
                context.beanFactory.registerSingleton("credentials", AccountFixture(pg.db, pg.tx).credentials(env))
                context.beanFactory.registerSingleton("jdbc", pg.db)
                context.beanFactory.registerSingleton("transactionManager", requireNotNull(pg.tx.transactionManager))
                context.register(Transactions::class.java, ProviderLimitRepo::class.java, ModelCatalogRepo::class.java,
                    ProviderPoolManager::class.java, ProviderPoolService::class.java, ProviderConcurrencyAdminController::class.java)
                context.refresh()

                val controller = context.getBean(ProviderConcurrencyAdminController::class.java)
                val pool = UUID.randomUUID().toString()
                val error = assertThrows(ResponseStatusException::class.java) {
                    controller.save(MockHttpServletRequest().asTestOperator(), pool,
                        ProviderConcurrencyConfig(total = 10, endpoints = listOf("missing-$pool")))
                }
                assertEquals(HttpStatus.BAD_REQUEST, error.statusCode)
                assertEquals(0, pg.db.queryForObject(
                    "SELECT count(*) FROM provider_concurrency WHERE provider_concurrency_key=?", Int::class.java, pool))
            }
        }
    }
}
