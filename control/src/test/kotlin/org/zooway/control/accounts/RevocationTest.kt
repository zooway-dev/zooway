package org.zooway.control.accounts

import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.api.admin.accounts.AccountAdminController
import org.zooway.control.api.internal.access.GatewayAccessController
import org.zooway.control.asTestOperator
import org.zooway.common.access.AccessSnapshot
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.PostgresFixture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

internal class RevocationTest {
    @Test fun `quick grant compares explicit grants including empty and preserves concurrent changes`() {
        PostgresFixture.dml().use { pg ->
            val service = AccountFixture(pg.db, pg.tx).administration
            val team = service.createTeam(AccountAdministrationService.NewTeam("Demo"), false).id
            fun save(names: Set<String>, expected: Set<String>? = null) =
                service.models(team, AccountAdministrationService.Models(names, expected))
            save(setOf("a", "b"), emptySet())
            val stale = assertThrows(ResponseStatusException::class.java) { save(setOf("c"), emptySet()) }
            assertEquals(HttpStatus.CONFLICT, stale.statusCode)
            save(setOf("a", "b", "c"), setOf("b", "a"))
            save(setOf("a", "c"))
            val revoked = assertThrows(ResponseStatusException::class.java) {
                save(setOf("a", "b", "c", "d"), setOf("a", "b", "c"))
            }
            assertEquals(HttpStatus.CONFLICT, revoked.statusCode)
            assertEquals(listOf("a", "c"), service.team(team)["models"])
        }
    }

    private fun request(token: String) = MockHttpServletRequest().also { it.addHeader("Authorization", "Bearer $token") }

    @Test fun `rejoining a team issues new keys and preserves the revoked key and affinity records`() {
        PostgresFixture.dml().use { pg ->
            val operatorToken = UUID.randomUUID().toString()
            val serviceToken = UUID.randomUUID().toString()
            val operator = request(operatorToken).asTestOperator()
            val service = request(serviceToken)
            val env = MockEnvironment().withProperty("control.accounts.admin-token", operatorToken)
                .withProperty("control.accounts.service-token", serviceToken)
            val fixture = AccountFixture(pg.db, pg.tx)
            val credentials = fixture.credentials(env)
            val admin = AccountAdminController(credentials, fixture.administration, fixture.pricingPreview)
            val account = pg.portalAccount(credentials)
            val gateway = GatewayAccessController(credentials, fixture.gatewayAccess)
            val login = UUID.randomUUID().toString()
            val password = UUID.randomUUID().toString()
            val user = admin.createUser(operator, AccountAdministrationService.NewUser(login, password)).getValue("id")
            val team = admin.createTeam(operator, AccountAdministrationService.NewTeam("Studio")).id
            admin.addMember(operator, team, user)
            admin.models(operator, team, AccountAdministrationService.Models(setOf("studio")))
            val session = request(credentials.login(login, password))
            val create = KeyRequest(team, "automation", true, true)
            val first = account.create(session, create).body!!
            val preference = AccessSnapshot.Preference("old-endpoint")
            gateway.remember(service, first.id, "studio", "openai-chat", 1, preference)
            assertEquals(preference, gateway.read(service, first.id, "studio", "openai-chat", 1).body)
            admin.removeMember(operator, team, user)
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException::class.java) { account.create(session, create) }.statusCode)
            admin.addMember(operator, team, user)
            admin.addMember(operator, team, user)
            gateway.remember(service, first.id, "studio", "openai-chat", 1, preference)
            assertTrue(account.keys(session).isEmpty())
            assertTrue(gateway.access(service).body!!.keys().isEmpty())
            assertNull(gateway.read(service, first.id, "studio", "openai-chat", 1).body!!.endpointId())
            assertTrue(pg.db.queryForObject("SELECT deleted FROM account_affinity WHERE key_id=?", Boolean::class.java, first.id)!!)
            val second = account.create(session, create).body!!
            assertNotEquals(first.id, second.id)
            assertEquals(setOf(credentialDigest(second.apiKey)), gateway.access(service).body!!.keys().keys)
            admin.models(operator, team, AccountAdministrationService.Models(emptySet()))
            assertTrue(gateway.access(service).body!!.teamModels()[team].isNullOrEmpty())
            admin.models(operator, team, AccountAdministrationService.Models(setOf("studio")))
            assertEquals(listOf("studio"), admin.team(operator, team)["models"])
            assertEquals(setOf("studio"), gateway.access(service).body!!.teamModels()[team])
            gateway.remember(service, second.id, "studio", "openai-chat", 1, preference)
            account.revoke(session, second.id)
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { account.revoke(session, second.id) }.statusCode)
            assertTrue(pg.db.queryForObject("SELECT deleted FROM account_affinity WHERE key_id=?", Boolean::class.java, second.id)!!)
            val expiredToken = credentials.login(login, password)
            pg.db.update("UPDATE account_session SET expires_at=now() WHERE digest=?", credentialDigest(expiredToken))
            assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) { credentials.user(request(expiredToken)) }.statusCode)
            credentials.login(login, password)
            assertTrue(pg.db.queryForObject("SELECT deleted FROM account_session WHERE digest=?", Boolean::class.java, credentialDigest(expiredToken))!!)
            account.logout(session)
            assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) { credentials.user(session) }.statusCode)
        }
    }
}
