package org.zooway.control.turnstile

import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.PostgresFixture
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.credentials.ManagedCredentials
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class TurnstileTest {
    @Test fun `settings keep the secret write-only and require a complete enabled configuration`() {
        PostgresFixture.open().use { pg ->
            val repo = SystemConfigRepo(pg.db)
            val keys = ManagedCredentials(CredentialKeyring.parse("71".repeat(32))) { _, check -> check }
            val manager = TurnstileManager(repo, keys, OperatorAuditRepo(pg.db))
            val secret = UUID.randomUUID().toString()
            assertFalse(manager.read().enabled)
            assertThrows(ResponseStatusException::class.java) { pg.tx.execute { manager.save(TurnstileInput(enabled=true)) } }
            val initial = pg.tx.execute { manager.save(TurnstileInput(enabled=true, siteKey="public", secretKey=secret,
                allowedHostnames=listOf("Example.TEST"), protectCheckin=false)) }
            assertEquals(listOf("example.test"), initial.hostnames)
            assertTrue(initial.protects("signup"))
            assertFalse(initial.protects("checkin"))
            assertEquals(setOf("enabled","siteKey","protectSignup","protectPasswordReset","protectCheckin"), initial.publicView().keys)
            assertEquals(true, initial.adminView()["secretKeyConfigured"])
            assertFalse(secret in initial.adminView().toString())
            assertFalse(secret in pg.db.queryForObject(
                "SELECT to_jsonb(t)::text FROM system_config t WHERE config_key='turnstile'", String::class.java)!!)
            pg.tx.execute { manager.save(TurnstileInput(protectSignup=false)) }
            assertEquals(secret, keys.open("turnstile_settings", "1", manager.read().secret!!))
            assertThrows(ResponseStatusException::class.java) { pg.tx.execute { manager.save(TurnstileInput(clearSecretKey=true)) } }
            val cleared = pg.tx.execute { manager.save(TurnstileInput(enabled=false, clearSecretKey=true)) }
            assertNull(cleared.secret)
            assertNull(manager.read().secret)
            assertEquals(listOf("example.test"), manager.read().hostnames)
        }
    }
}
