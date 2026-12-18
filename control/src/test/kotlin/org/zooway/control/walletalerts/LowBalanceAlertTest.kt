package org.zooway.control.walletalerts

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.store.TeamRepo
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class LowBalanceAlertTest {
    @Test fun onlyPrepaidPortalAdminsOwnRulesAndReservationsReduceAvailable() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            val user = pg.financeActor
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'wallet-alert-team')",team)
            pg.db.update("INSERT INTO account_member(team_id,user_id,team_admin) VALUES (?,?,true)",team,user)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency,balance,reserved) VALUES (?,'CNY',20.000011,17.000010)",team)
            val teams = TeamRepo(pg.db)
            teams.requirePrepaidAdmin(user,team)
            val a = LowBalanceRepo(pg.db)
            val b = LowBalanceRepo(pg.db)
            pg.tx.executeWithoutResult {
                a.lock(team)
                a.save(user,LowBalanceRule(team,enabled=true,threshold=BigDecimal("3.000001")))
            }
            val start = CountDownLatch(1)
            val claims = Executors.newFixedThreadPool(2).use { exec ->
                val jobs = listOf(a,b).map { repo -> exec.submit<LowBalanceDelivery?> { start.await(); repo.claim() } }
                start.countDown()
                jobs.mapNotNull { it.get(5,TimeUnit.SECONDS) }
            }
            assertEquals(1,claims.size)
            assertEquals(0,claims.single().available.compareTo(BigDecimal("3.000001")))
            assertNull(a.claim())
            val test = b.claim(team)!!
            assertNull(a.claim(team))
            a.finish(claims.single(),"failed","email_failed")
            b.finish(test,"delivered","")
            assertEquals("delivered",a.read(team).status)
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID' WHERE id=?",team)
            assertEquals(400,assertThrows(ResponseStatusException::class.java) { teams.requirePrepaidAdmin(user,team) }.statusCode.value())
            pg.db.update("UPDATE account_member SET portal_access=false WHERE team_id=? AND user_id=?",team,user)
            assertEquals(403,assertThrows(ResponseStatusException::class.java) { teams.requirePrepaidAdmin(user,team) }.statusCode.value())
        }
    }
}
