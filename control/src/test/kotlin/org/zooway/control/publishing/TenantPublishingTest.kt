package org.zooway.control.publishing

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.api.admin.billing.RedemptionController
import org.zooway.control.api.admin.catalog.PublicationController
import org.zooway.control.api.admin.platform.InboxController
import org.zooway.control.api.portal.account.TeamInboxController
import org.zooway.control.api.portal.billing.TeamRedemptionController
import org.zooway.control.api.portal.catalog.PortalPublicationController
import org.zooway.control.asTestOperator
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.WalletFixture
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.publishing.redemption.RedemptionService
import org.zooway.control.publishing.redemption.RedemptionManager
import org.zooway.control.publishing.redemption.RedemptionQuery
import org.zooway.control.publishing.redemption.TeamRedemptionFacade
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class TenantPublishingTest {
    private lateinit var pg: PostgresFixture
    private lateinit var admin: MockHttpServletRequest
    private lateinit var codes: RedemptionController
    private lateinit var inbox: TenantInboxService
    private lateinit var mail: InboxController
    private lateinit var pubs: PublicationController
    private lateinit var portal: PortalPublicationController
    private lateinit var teamMail: TeamInboxController
    private lateinit var teamCodes: TeamRedemptionController
    private lateinit var wallets: WalletFixture

    @BeforeEach fun open() {
        pg = PostgresFixture.dml()
        val token = UUID.randomUUID().toString()
        admin = request(token).asTestOperator()
        val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", token)
            .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
        wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
        inbox = TenantInboxService(InboxQuery(pg.db), InboxManager(pg.tx, InboxRepo(pg.db), TeamRepo(pg.db)))
        mail = InboxController(credentials, inbox)
        val notices = PortalNoticeRepo(pg.db)
        pubs = PublicationController(credentials, PublicationManagement(notices))
        portal = PortalPublicationController(credentials, PortalPublications(notices))
        teamMail = TeamInboxController(credentials, inbox)
        val service = RedemptionService(RedemptionQuery(pg.db), RedemptionManager(pg.tx, wallets.repo, OperatorAuditRepo(pg.db)))
        codes = RedemptionController(credentials, service)
        teamCodes = TeamRedemptionController(credentials, TeamRedemptionFacade(service, wallets.funding, BillingReportQuery(pg.db, pg.tx, pg.mapper), inbox))
    }

    @AfterEach fun close() { if (::pg.isInitialized) pg.close() }

    private fun request(token: String) = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $token") }

    private fun team(currency: String = "CNY"): UUID {
        val id = UUID.randomUUID()
        pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", id, "Team $id")
        wallets.funding.configure(id, "PREPAID", currency)
        return id
    }

    private fun member(team: UUID): Pair<UUID, MockHttpServletRequest> {
        val key = pg.apiKey(team)
        val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
        val token = "lgs_" + UUID.randomUUID()
        pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')", credentialDigest(token), user)
        return user to request(token)
    }

    private fun status(code: HttpStatus, action: () -> Unit) {
        assertEquals(code, assertThrows(ResponseStatusException::class.java) { action() }.statusCode)
    }

    @Test fun `racing and replayed vouchers credit the same wallet only once and failed credit can be retried`() {
        val paidTeam = team()
        val (payerId, payer) = member(paidTeam)
        val foreign = team()
        val other = member(foreign).second
        val issued = codes.issue(admin, IssueCodes("LGW", "Voucher", BigDecimal("12.25"), 3, 2))
        assertTrue(issued.all { it["redeemedTeam"] == "" && it["redeemedTeamId"] == UUID(0, 0) && it["redeemedUserId"] == UUID(0, 0) })
        val keys = issued.map { it["code"] as String }
        assertEquals(3, keys.distinct().size)
        val voucher = RedeemCode(keys.first().lowercase())
        status(HttpStatus.NOT_FOUND) { teamCodes.redeem(other, paidTeam, voucher) }
        val unredeemed = pg.db.queryForMap("SELECT redeemed_user,redeemed_team FROM redemption_code WHERE code=?", keys.first())
        assertEquals(mapOf("redeemed_user" to UUID(0, 0), "redeemed_team" to UUID(0, 0)), unredeemed)
        val start = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { workers ->
            val replies = List(2) { workers.submit(Callable { start.await(5, TimeUnit.SECONDS); teamCodes.redeem(payer, paidTeam, voucher) }) }
            replies.forEach { assertEquals(BigDecimal("12.25"), it.get(10,TimeUnit.SECONDS)["amount"]) }
        }
        status(HttpStatus.CONFLICT) { teamCodes.redeem(other, foreign, voucher) }
        val redeemed = pg.db.queryForMap("SELECT redeemed_user,redeemed_team FROM redemption_code WHERE code=?", keys.first())
        assertEquals(mapOf("redeemed_user" to payerId, "redeemed_team" to paidTeam), redeemed)
        val wrongCurrency = team("USD")
        status(HttpStatus.BAD_REQUEST) { teamCodes.redeem(member(wrongCurrency).second, wrongCurrency, RedeemCode(keys[1])) }
        teamCodes.redeem(payer, paidTeam, RedeemCode(keys[1]))
        assertEquals(0, BigDecimal("24.50").compareTo(wallets.query.view(paidTeam).balance))
        assertEquals(listOf("SYSTEM", "SYSTEM"), pg.db.queryForList("SELECT operator_id FROM billing_wallet_entry WHERE kind='redemption'", String::class.java))
        assertEquals(2L, teamMail.unread(payer)["unread"])
        assertEquals(0L, teamMail.unread(other)["unread"])
        codes.revoke(admin, keys.last())
        status(HttpStatus.CONFLICT) { teamCodes.redeem(payer, paidTeam, RedeemCode(keys.last())) }
        status(HttpStatus.CONFLICT) { codes.revoke(admin, keys.first()) }
        val expired = codes.issue(admin, IssueCodes("LGW", "Expired", BigDecimal.ONE, 1, 1)).single()["code"] as String
        pg.db.update("UPDATE redemption_code SET expires_at=now()-interval '1 second' WHERE code=?", expired)
        status(HttpStatus.CONFLICT) { teamCodes.redeem(payer, paidTeam, RedeemCode(expired)) }
        val results = codes.list(admin, "redeemed", null, 2, 1)
        assertEquals(2L, results["total"])
        assertEquals(1, (results["items"] as List<*>).size)
        assertEquals(1L, codes.list(admin, "expired", null, 1, 1)["total"])
        status(HttpStatus.UNAUTHORIZED) { codes.list(payer, null, null, 1, 50) }
    }

    @Test fun `campaigns use the actual audience and private receipts and system notifications are idempotent`() {
        val team1 = team()
        val team2 = team()
        val (id, alice) = member(team1)
        val bob = member(team2).second
        pg.db.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?)", team2,id)
        pg.db.update("INSERT INTO pricing_group(id) VALUES ('enterprise')")
        for (team in listOf(team1, team2)) {
            pg.db.update("INSERT INTO pricing_team_terms(version_id,team_id,effective_at,group_id,tags) VALUES (?,?,now(),'enterprise','{}')",
                UUID.randomUUID(),team)
        }
        val campaign = mail.send(admin, InboxMessage("ops","group:enterprise","Maintenance","Tonight"))
        assertEquals(2L,campaign["sentCount"])
        val cid = campaign["id"] as UUID
        teamMail.read(alice,cid)
        teamMail.read(alice,cid)
        assertEquals(1L,mail.campaigns(admin,1,50).items.single()["readCount"])
        assertEquals(false,teamMail.messages(bob,1,50).items.single()["read"])
        val private = mail.send(admin, InboxMessage("release","team:$team1","Release","Models"))["id"] as UUID
        status(HttpStatus.NOT_FOUND) { teamMail.read(bob,private) }
        assertEquals(1L,teamMail.unread(alice)["unread"])
        val direct = mail.send(admin, InboxMessage("ops","user:$id","Hello","Welcome"))
        assertEquals(1L,direct["sentCount"])
        for (ignored in 1..2) inbox.systemNotice("bill-v1", "team:$team1","Balance","Credited")
        assertEquals(4L,teamMail.messages(alice,1,2).total)
        assertEquals(2,teamMail.messages(alice,2,2).items.size)
        teamMail.readAll(alice)
        assertEquals(0L,teamMail.unread(alice)["unread"])
        assertEquals(1L,teamMail.unread(bob)["unread"])
        pg.db.update("UPDATE account_member SET deleted=true WHERE user_id=? AND team_id=?", id,team1)
        status(HttpStatus.NOT_FOUND) { teamMail.read(alice,private) }
        assertEquals(2L,teamMail.messages(alice,1,50).total)
        status(HttpStatus.BAD_REQUEST) { mail.send(admin,InboxMessage("ops","team:${UUID.randomUUID()}","Missing","Target")) }
        status(HttpStatus.UNAUTHORIZED) { mail.send(alice,InboxMessage("ops","all","Forged","Mail")) }
    }

    @Test fun `recipient search filters before paging without including the broadcast destination`() {
        val first = team()
        val second = team()
        val (user, session) = member(first)
        val all = mail.targets(admin, 1, 100)
        assertEquals("all", all.items.first()["scope"])
        val teams = (1..2).map { mail.targets(admin, it, 1, "team", " teAm ") }
        assertTrue(teams.all { it.total == 2L })
        assertEquals(setOf("team:$first", "team:$second"), teams.map { it.items.single()["scope"] }.toSet())
        assertEquals("user:$user", mail.targets(admin, 1, 1, "user", user.toString().uppercase()).items.single()["scope"])
        assertEquals(0L, mail.targets(admin, 1, 1, "group", user.toString()).total)
        assertEquals(0L, mail.targets(admin, 1, 1, "team", "%").total)
        status(HttpStatus.BAD_REQUEST) { mail.targets(admin, 1, 1, "everyone") }
        status(HttpStatus.UNAUTHORIZED) { mail.targets(session, 1, 1, "team") }
    }

    @Test fun `a page of balance alerts is private to each team and can be replayed as a whole`() {
        val first = team()
        val second = team()
        val firstMember = member(first).second
        val secondMember = member(second).second
        val notices = listOf(Triple("balance-1", first, "First team"), Triple("balance-2", second, "Second team"))
        inbox.systemTeamNotices("Balance", notices)
        inbox.systemTeamNotices("Balance", notices.reversed())
        assertEquals(listOf("First team"), teamMail.messages(firstMember, 1, 50).items.map { it["content"] })
        assertEquals(listOf("Second team"), teamMail.messages(secondMember, 1, 50).items.map { it["content"] })
        status(HttpStatus.BAD_REQUEST) {
            inbox.systemTeamNotices("Balance", listOf(Triple("balance-3", first, "Another"),
                Triple("balance-4", UUID.randomUUID(), "Missing team")))
        }
        assertEquals(2L, mail.campaigns(admin, 1, 50).total)
    }

    @Test fun `disabled members cannot read old receipts or receive new mail and billing notices still commit`() {
        val team = team()
        val disabled = member(team).first
        val deleted = member(team).first
        val active = member(team).first
        fun send(scope: String) = inbox.send(InboxMessage("ops", scope, "Message", "Update"))
        val direct = send("user:$disabled")["id"] as UUID
        val broadcast = send("all")["id"] as UUID
        pg.db.update("UPDATE account_user SET status='disabled' WHERE id=?", disabled)
        pg.db.update("UPDATE account_user SET deleted=true WHERE id=?", deleted)

        for (user in listOf(disabled, deleted)) {
            assertEquals(0L, inbox.messages(user, 1, 50).total)
            assertEquals(0L, inbox.unread(user))
            status(HttpStatus.NOT_FOUND) { inbox.markRead(user, broadcast) }
            inbox.markRead(user, null)
            assertFalse(inbox.destinations(1, 100).items.any { it["scope"] == "user:$user" })
        }
        status(HttpStatus.NOT_FOUND) { inbox.markRead(disabled, direct) }
        status(HttpStatus.BAD_REQUEST) { send("user:$disabled") }
        assertEquals(1L, send("all")["sentCount"])
        assertEquals(1L, send("team:$team")["sentCount"])
        inbox.systemTeamNotices("Balance", listOf(Triple("system-team", team, "Posted")))
        inbox.systemNotice("system-owner", "user:$disabled", "Budget", "Posted")
        val receiptCounts = pg.db.queryForList("""SELECT c.event_key,count(r.user_id) AS recipients FROM inbox_campaign c
            LEFT JOIN inbox_recipient r ON r.campaign_id=c.id WHERE c.event_key<>'' GROUP BY c.event_key""")
        assertEquals(mapOf("system-team" to 1L, "system-owner" to 0L),
            receiptCounts.associate { it["event_key"] to it["recipients"] })
        assertEquals(4L, inbox.unread(active))
        assertEquals(2L, pg.db.queryForObject("""SELECT count(*) FROM inbox_recipient WHERE user_id=?
            AND read_at=TIMESTAMPTZ 'epoch' AND NOT deleted""", Long::class.java, disabled))
    }

    @Test fun `guests only see published releases and public active announcements through stable pages`() {
        val user = member(team()).second
        val guest = MockHttpServletRequest()
        val public = Announcement("Banner","First\nSecond","info","all",true)
        val banner = pubs.saveAnnouncement(admin,public).getValue("id")
        pubs.saveAnnouncement(admin,public.copy(title="Signed in",scope="authenticated"))
        pubs.saveAnnouncement(admin,public.copy(title="Off",active=false))
        assertEquals(listOf(banner),portal.active(guest,1,1).body!!.items.map { it["id"] })
        assertEquals(2L,portal.active(user,1,1).body!!.total)
        assertEquals(1,pubs.announcements(admin,2,2).items.size)
        pubs.saveAnnouncement(admin,public.copy(id=banner,active=false))
        assertEquals(0L,portal.active(guest,1,50).body!!.total)
        val release = Release(LocalDate.of(2026,11,26),"1","model","Launch","Summary",listOf("model1"),listOf("First","Second"),true)
        val first = pubs.saveRelease(admin,release).getValue("id")
        pubs.saveRelease(admin,release.copy(category="protocol",version="2"))
        pubs.saveRelease(admin,release.copy(title="Not yet",published=false))
        val models = portal.published("model",1,1)
        assertEquals(1L,models.total)
        assertEquals(listOf("model1"),models.items.single()["models"])
        assertEquals(listOf("First","Second"),models.items.single()["highlights"])
        assertEquals(3L,pubs.adminReleases(admin,null,1,50).total)
        pubs.deleteRelease(admin,first)
        assertEquals(0L,portal.published("model",1,1).total)
        status(HttpStatus.UNAUTHORIZED) { pubs.saveRelease(user,release) }
    }

    @Test fun `notice IDs cannot be edited or deleted as another kind and release order stays date first`() {
        val banner = Announcement("Title", "Body", "info", "all", true)
        val release = Release(LocalDate.of(2026, 12, 1), "v1", "feature", "New", "Details", published = true)
        val a = pubs.saveAnnouncement(admin, banner).getValue("id")
        val r = pubs.saveRelease(admin, release).getValue("id")
        val older = pubs.saveRelease(admin, release.copy(date = release.date.minusDays(1))).getValue("id")
        status(HttpStatus.NOT_FOUND) { pubs.saveAnnouncement(admin, banner.copy(id = r)) }
        status(HttpStatus.NOT_FOUND) { pubs.saveRelease(admin, release.copy(id = a)) }
        status(HttpStatus.NOT_FOUND) { pubs.deleteAnnouncement(admin, r) }
        status(HttpStatus.NOT_FOUND) { pubs.deleteRelease(admin, a) }
        assertEquals(a, pubs.announcements(admin, 1, 1).items.single()["id"])
        val first = portal.published(null, 1, 1).items.single()
        assertEquals(r, first["id"])
        assertEquals("2026-12-01", first["date"])
        assertEquals(emptyList<String>(), first["models"])
        assertEquals(older, portal.published(null, 2, 1).items.single()["id"])
        pubs.saveRelease(admin, release.copy(id = older, published = false))
        assertEquals(1, portal.published(null, 1, 2).items.size)
    }
}
