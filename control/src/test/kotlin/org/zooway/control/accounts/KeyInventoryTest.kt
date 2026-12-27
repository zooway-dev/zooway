package org.zooway.control.accounts

import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.keys.UserKeyImpactQuery
import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.keys.KeyRetryPolicy
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.accounts.AccountAdminController
import org.zooway.control.api.portal.account.AccountController
import org.zooway.control.asTestOperator
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class KeyInventoryTest {
    private lateinit var pg: PostgresFixture
    private lateinit var accounts: AccountController
    private lateinit var admin: AccountAdminController
    private lateinit var operator: MockHttpServletRequest

    @BeforeEach fun open() {
        pg = PostgresFixture.open()
        val token = UUID.randomUUID().toString()
        val env = MockEnvironment().withProperty("control.accounts.admin-token", token)
            .withProperty("control.accounts.service-token", UUID.randomUUID().toString())
        operator = request(token).asTestOperator()
        val fixture = AccountFixture(pg.db, pg.tx)
        val credentials = fixture.credentials(env)
        accounts = pg.portalAccount(credentials)
        admin = AccountAdminController(credentials, fixture.administration, fixture.pricingPreview)
    }

    @AfterEach fun close() {
        if (::pg.isInitialized) pg.close()
    }

    private fun request(token: String) = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $token") }

    private fun ownerOf(key: UUID) =
        pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!

    private fun session(user: UUID): MockHttpServletRequest {
        val token = "lgs_" + UUID.randomUUID()
        pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now() + interval '1 hour')",
            credentialDigest(token), user)
        return request(token)
    }

    private fun status(expected: HttpStatus, call: () -> Unit) {
        assertEquals(expected, assertThrows(ResponseStatusException::class.java) { call() }.statusCode)
    }

    @Test fun `team admin can inspect active keys only in the granted team and cannot manage a peers credential`() {
        val team = admin.createTeam(operator, AccountAdministrationService.NewTeam("contract")).id
        val personal = admin.createTeam(operator, AccountAdministrationService.NewTeam("personal")).id
        val managerKey = pg.apiKey(team)
        val manager = ownerOf(managerKey)
        val me = session(manager)
        val peerKey = pg.apiKey(team)
        val peer = session(ownerOf(peerKey))
        pg.apiKey(personal)
        admin.addMember(operator, personal, manager)
        val personalKey = accounts.create(me, KeyRequest(personal, "my key")).body!!.id

        assertEquals(setOf(managerKey, personalKey), accounts.keys(me).map { it["id"] }.toSet())
        assertEquals(managerKey, accounts.keys(me, team).single()["id"])
        status(HttpStatus.FORBIDDEN) { accounts.keys(me, team, "team") }
        status(HttpStatus.BAD_REQUEST) { accounts.keys(me, scope = "team") }
        status(HttpStatus.BAD_REQUEST) { accounts.keys(me, team, "all") }
        val cannotGrant = assertThrows(ResponseStatusException::class.java) {
            admin.addMember(peer, team, ownerOf(peerKey), AccountAdministrationService.MemberRole(true))
        }
        assertTrue(cannotGrant.statusCode == HttpStatus.UNAUTHORIZED || cannotGrant.statusCode == HttpStatus.FORBIDDEN)

        admin.addMember(operator, team, manager, AccountAdministrationService.MemberRole(true))
        admin.addMember(operator, team, manager)
        val membership = (accounts.me(me)["teams"] as List<*>).map { it as Map<*, *> }.single { it["id"] == team }
        assertEquals(true, membership["teamAdmin"])
        pg.db.update("""UPDATE account_api_key SET budget_limit=50,budget_currency='CNY',last_update_time=clock_timestamp()
            WHERE id IN (?,?)""", managerKey, peerKey)
        pg.db.update("""INSERT INTO billing_request(request_id,team_id,key_id,first_seen_at,accepted_at,sale_amount,sale_currency,sale_status)
            VALUES ('manager-sale',?,?,now(),now(),7,'CNY','priced'),('peer-sale',?,?,now(),now(),3,'CNY','priced'),
                   ('peer-other-currency',?,?,now(),now(),11,'USD','priced')""", team, managerKey, team, peerKey, team, peerKey)
        val teamRows = accounts.keys(me, team, "team")
        assertEquals(setOf(managerKey, peerKey), teamRows.map { it["id"] }.toSet())
        assertEquals(7, (teamRows.single { it["id"] == managerKey }["budgetUsed"] as java.math.BigDecimal).intValueExact())
        assertEquals(3, (teamRows.single { it["id"] == peerKey }["budgetUsed"] as java.math.BigDecimal).intValueExact())
        assertNull(accounts.keys(me, personal).single()["budgetUsed"])
        assertTrue(teamRows.none { "digest" in it || "apiKey" in it })
        assertEquals(ownerOf(peerKey), teamRows.single { it["id"] == peerKey }["userId"])
        assertEquals(0L, teamRows.first()["requests24h"])
        assertNull(teamRows.first()["lastUsedAt"])
        assertEquals(setOf(managerKey, personalKey), accounts.keys(me).map { it["id"] }.toSet())
        status(HttpStatus.FORBIDDEN) { accounts.keys(me, personal, "team") }
        status(HttpStatus.FORBIDDEN) { accounts.keys(peer, team, "team") }
        status(HttpStatus.NOT_FOUND) { accounts.revoke(me, peerKey) }
        status(HttpStatus.NOT_FOUND) { accounts.policy(me, peerKey, KeyRetryPolicy(true)) }

        admin.addMember(operator, team, manager, AccountAdministrationService.MemberRole(false))
        status(HttpStatus.FORBIDDEN) { accounts.keys(me, team, "team") }
        admin.addMember(operator, team, manager, AccountAdministrationService.MemberRole(true))
        admin.removeMember(operator, team, manager)
        admin.addMember(operator, team, manager)
        status(HttpStatus.FORBIDDEN) { accounts.keys(me, team, "team") }
        assertEquals(personalKey, accounts.keys(me).single()["id"])
    }

    @Test fun `24 hours counts original finished requests with matching attribution and preserves last usage outside the window`() {
        val team = admin.createTeam(operator, AccountAdministrationService.NewTeam("contract")).id
        val key = pg.apiKey(team)
        val user = ownerOf(key)
        val me = session(user)
        val oldKey = accounts.create(me, KeyRequest(team, "old key")).body!!.id
        val last = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MILLIS)
        val old = last.minus(Duration.ofHours(25))
        fun finish(id: String, at: Instant, apiKey: UUID = key) = pg.mapper.createObjectNode()
            .put("event","gateway_request_finished").put("service","gateway").put("api","chat/completions")
            .put("requestId",id).put("attemptId","second").put("httpStatus",200).put("timestamp",at.toString())
            .put("keyId",apiKey.toString()).put("teamId",team.toString()).put("userId",user.toString())
        val current = finish("current", last)
        val reported = pg.requestHistory()
        val failedAttempt = finish("current", last.minusSeconds(1)).put("service","protocol").put("event","upstream_attempt_finished")
            .put("attemptId","first").put("httpStatus",502)
        reported.store(listOf(current, failedAttempt,
            finish("another", last.minusSeconds(1)).put("httpStatus",502), finish("yesterday", old),
            finish("old-key", old, oldKey), finish("future", last.plusSeconds(3600)),
            finish("wrong-team", last).put("teamId",UUID.randomUUID().toString()),
            finish("wrong-user", last).put("userId",UUID.randomUUID().toString()), finish("control", last).put("api","unmatched")))
        reported.store(listOf(current))
        val rows = accounts.keys(me).associateBy { it["id"] }
        assertEquals(2L, rows.getValue(key)["requests24h"])
        assertEquals(last, (rows.getValue(key)["lastUsedAt"] as Timestamp).toInstant())
        assertEquals(0L, rows.getValue(oldKey)["requests24h"])
        assertEquals(old, (rows.getValue(oldKey)["lastUsedAt"] as Timestamp).toInstant())
        val review = UserKeyImpactQuery(pg.db).inspect(OperatorIdentity(UUID.randomUUID(),"reviewer",setOf("accounts")),user,team)
        assertEquals(2L,review.keys.first().requests24h)
        assertEquals(last,review.keys.first().lastUsedAt)
        assertEquals(old,review.keys.last().lastUsedAt)
    }

    @Test fun `offboarding preview follows actual source removal and excludes internal and expired keys`() {
        val team = admin.createTeam(operator, AccountAdministrationService.NewTeam("manual")).id
        val other = admin.createTeam(operator, AccountAdministrationService.NewTeam("another")).id
        val key = pg.apiKey(team)
        val owner = ownerOf(key)
        val me = session(owner)
        admin.addMember(operator,other,owner)
        val second = accounts.create(me, KeyRequest(other,"service")).body!!.id
        pg.apiKey(team)
        val expired = accounts.create(me, KeyRequest(team,"expired")).body!!.id
        pg.db.update("UPDATE account_api_key SET expires_at='epoch' WHERE id=?",expired)
        for (kind in listOf("diagnostic","playground")) {
            val internalKey = accounts.create(me,KeyRequest(team,kind)).body!!.id
            pg.db.update("UPDATE account_api_key SET $kind=true WHERE id=?",internalKey)
        }
        val actor = OperatorIdentity(UUID.randomUUID(),"reviewer",setOf("accounts"))
        val query = UserKeyImpactQuery(pg.db)
        status(HttpStatus.FORBIDDEN) { query.inspect(actor.copy(permissions=setOf("audit")),owner,team) }
        val teamOnly = query.inspect(actor,owner,team)
        assertTrue(teamOnly.willLoseTeamAccess)
        assertFalse(teamOnly.willDisableAccount)
        assertEquals(listOf("manual"),teamOnly.memberships.single().sources)
        assertEquals(key,teamOnly.keys.single().id)
        assertNull(teamOnly.keys.single().lastUsedAt)
        assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM account_member_source WHERE team_id=?",Int::class.java,team))
        pg.db.update("INSERT INTO account_member_source(user_id,team_id,source_id) VALUES (?,?,'manual'),(?,?,?)",
            owner,team,owner,team,directorySourceKey("hr"))
        val shared = query.inspect(actor,owner,team)
        assertTrue(shared.removesManualSource)
        assertFalse(shared.willLoseTeamAccess)
        assertTrue(shared.keys.isEmpty())
        assertEquals(setOf("manual","directory"),shared.memberships.single().sources.toSet())
        admin.removeMember(operator,team,owner)
        assertFalse(query.inspect(actor,owner,team).removesManualSource)
        val disabling = query.inspect(actor,owner,null)
        assertTrue(disabling.willDisableAccount)
        assertEquals(setOf(key,second),disabling.keys.map { it.id }.toSet())
        assertEquals(listOf("directory"),disabling.memberships.first { it.teamId==team }.sources)
        val ordinary = disabling.keys.first { it.id==second }
        assertTrue(ordinary.keyPrefix.isNotBlank())
        assertFalse(pg.mapper.writeValueAsString(disabling).contains("digest"))
    }
}
