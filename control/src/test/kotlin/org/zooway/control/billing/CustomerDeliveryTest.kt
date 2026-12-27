package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.billing.BillingListsController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.http.HistoryWindow
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.reporting.BillDirectoryQuery
import org.zooway.common.access.operatorAllows
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset.UTC
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.JsonNode

internal class CustomerDeliveryTest {
    @Test fun `employee delivery needs a current member and never accepts another employee or an earlier membership`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val directory = BillDirectoryQuery(pg.reporting, pg.mapper)
            pg.db.update("""UPDATE account_team SET internal_use=true,billing_mode='POSTPAID',credit_limit=-1,credit_currency='',
                granted_models=ARRAY[?]::text[],last_update_time=clock_timestamp() WHERE id=?""", a.customer, a.team)
            fun member(id: String): UUID {
                val key = pg.apiKey(a.team)
                assertTrue(a.events.accept(a.finish(id, "ok", "B", 0, 10, 2).put("api", "chat/completions")))
                assertTrue(a.events.accept(a.outcome(id, "ok").put("api", "chat/completions").put("keyId", key.toString())))
                pg.db.update("UPDATE billing_request SET accepted_at=clock_timestamp() WHERE request_id=?", id)
                return pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            }
            val first = member("employee")
            member("colleague")
            val window = HistoryWindow.require(a.accepted, a.accepted.plusSeconds(60))
            fun calls() = pg.mapper.valueToTree<JsonNode>(directory.bills(a.team, window, null, 1, 1,
                a.customer, "openai-chat", memberId = first))
            assertEquals(1, calls().path("total").asInt())
            assertEquals("employee", calls().at("/items/0/requestId").asString())
            assertEquals(first.toString(), calls().at("/items/0/memberId").asString())
            assertFalse(pg.mapper.valueToTree<JsonNode>(directory.bills(a.team,window,null,1,1)).at("/items/0").has("memberId"))
            pg.db.update("UPDATE account_member SET deleted=true,last_update_time=clock_timestamp() WHERE user_id=?", first)
            assertEquals(0, calls().path("total").asInt())
            pg.db.update("UPDATE account_member SET deleted=false,last_update_time=clock_timestamp() WHERE user_id=?", first)
            assertEquals(0, calls().path("total").asInt())
        }
    }

    @Test fun `first paid call matches a personal wallet owner and an earlier real credit across history`() {
        val path = "/admin/billing/recharge/first-paid-usage"
        assertTrue(operatorAllows(setOf("finance"), path, "GET"))
        assertFalse(operatorAllows(setOf("audit", "accounts", "catalog"), path, "GET"))
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val http = MockMvcBuilders.standaloneSetup(BillingListsController(a.credentials, BillDirectoryQuery(pg.reporting, pg.mapper)))
                .pageApi(pg.mapper).build()
            fun lookup(model: String = a.customer): JsonNode = http.perform(get(path).with { it.asTestOperator() }
                .param("publicModel",model)).andReturn().response.pageResult(pg.mapper).path("data")
            val ownerKey = pg.apiKey(a.team)
            val otherKey = pg.apiKey(a.team)
            val payer = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, ownerKey)!!
            val order = UUID.randomUUID()
            pg.db.update("INSERT INTO referral_profile(user_id,personal_team_id) VALUES (?,?)",payer,a.team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,'CNY')",a.team)
            pg.db.update("""INSERT INTO recharge_order(id,team_id,payer_id,offer_id,channel,channel_version,currency,amount,
                bonus_amount,status,provider_trade_no,paid_at,expires_at,creem_product_id)
                VALUES (?,?,?,?,'creem',1,'CNY',12.34,1,'paid','order-receipt',now()-interval '61 days',now(),'product')""",
                order,a.team,payer,UUID.randomUUID())
            pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,amount,create_time)
                VALUES (?,'bonus',?,12.34,now()-interval '60 days')""",a.team,order.toString())
            fun charge(id: String, key: UUID, daysAgo: Int) {
                assertTrue(a.events.accept(a.finish(id,"final","B",0,10,2)))
                assertTrue(a.events.accept(a.outcome(id,"final").put("keyId",key.toString())))
                pg.db.update("""UPDATE billing_request SET accepted_at=now()-?*interval '1 day',
                    sale_amount=0.200000000000000001 WHERE request_id=?""",daysAgo,id)
                pg.db.update("""INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,request_id,amount)
                    SELECT ledger_week,team_id,'sale',request_id,request_id,-sale_amount FROM billing_request WHERE request_id=?""",id)
            }
            charge("before-credit", ownerKey, 70)
            charge("peer", otherKey, 55)
            charge("real-first", ownerKey, 40)
            assertFalse(lookup()["confirmed"].asBoolean())
            pg.db.update("UPDATE billing_wallet_entry SET kind='recharge' WHERE kind='bonus'")
            pg.db.update("UPDATE billing_wallet_entry SET amount=-0.200000000000000002 WHERE reference='real-first'")
            assertFalse(lookup()["confirmed"].asBoolean())
            pg.db.update("UPDATE billing_wallet_entry SET amount=-0.200000000000000001 WHERE reference='real-first'")
            pg.db.update("UPDATE account_api_key SET diagnostic=true WHERE id=?",ownerKey)
            assertFalse(lookup()["confirmed"].asBoolean())
            pg.db.update("UPDATE account_api_key SET diagnostic=false WHERE id=?",ownerKey)
            pg.db.update("UPDATE recharge_order SET creem_test_mode=true WHERE id=?",order)
            assertFalse(lookup()["confirmed"].asBoolean())
            pg.db.update("UPDATE recharge_order SET creem_test_mode=false WHERE id=?",order)
            charge("newer", ownerKey, 1)
            pg.db.update("UPDATE account_api_key SET deleted=true WHERE id=?",ownerKey)
            assertFalse(lookup(a.customer + "-alias")["confirmed"].asBoolean())
            pg.db.update("UPDATE referral_profile SET deleted=true WHERE user_id=?",payer)
            assertFalse(lookup()["confirmed"].asBoolean())
            pg.db.update("UPDATE referral_profile SET deleted=false WHERE user_id=?",payer)
            val first = lookup()
            assertTrue(first["confirmed"].asBoolean())
            assertEquals("real-first",first["requestId"].asString())
            assertEquals(order.toString(),first["orderId"].asString())
            assertEquals(payer.toString(),first["payerId"].asString())
            assertEquals(a.team.toString(),first["teamId"].asString())
            assertTrue(first["amount"].isString && first["saleAmount"].isString)
            assertEquals("12.34",first["amount"].asString())
            assertEquals("0.200000000000000001",first["saleAmount"].asString())
            pg.db.update("""INSERT INTO operator_audit(actor_type,method,route,action,target_type,target_id,summary)
                VALUES ('operator','POST','/complete','recharge.manually_completed','recharge_order',?,'{"alreadyPaid":false}')""",
                order.toString())
            assertFalse(lookup()["confirmed"].asBoolean())
        }
    }

    @Test fun `pending bills match either side across history and count a request only once`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val http = MockMvcBuilders.standaloneSetup(BillingListsController(a.credentials, BillDirectoryQuery(pg.reporting, pg.mapper)))
                .pageApi(pg.mapper).build()
            val id = "pending-retry"
            for (attempt in listOf("first", "final")) {
                assertTrue(a.events.accept(a.finish(id, attempt, "B", 0, 10, 2)))
            }
            assertTrue(a.events.accept(a.outcome(id, "final")))
            pg.db.update("""UPDATE billing_request SET accepted_at=now()-interval '100 days', sale_status='missing_price',
                sale_amount=-1 WHERE request_id=?""", id)
            pg.db.update("UPDATE billing_attempt SET purchase_status='missing_usage',purchase_amount=-1 WHERE request_id=?", id)
            fun pending(status: String? = null, team: UUID = a.team): JsonNode {
                val request = get("/admin/billing/requests").with { it.asTestOperator() }
                    .param("pendingOnly","true").param("teamId",team.toString()).param("size","1")
                if (status != null) request.param("status", status)
                return http.perform(request).andReturn().response.pageResult(pg.mapper).path("data")
            }
            assertEquals(0,pending("missing_usage", UUID.randomUUID()).path("total").asInt())
            assertEquals(0,pending("priced").path("total").asInt())
            for (status in listOf(null, "missing_price", "missing_usage")) {
                val page = pending(status)
                assertEquals(1,page.path("total").asInt())
                val row = page.at("/items/0")
                assertEquals("both",row.path("pendingSide").asString())
                assertEquals(id,row.path("requestId").asString())
                assertEquals(a.team.toString(),row.path("teamId").asString())
                assertEquals(a.customer,row.path("publicModel").asString())
                assertEquals(2,row.at("/purchases/0/pendingAttempts").asInt())
            }
            pg.db.update("UPDATE billing_request SET sale_status='priced',sale_amount=0.123456789 WHERE request_id=?",id)
            assertEquals("purchase",pending("missing_usage").at("/items/0/pendingSide").asString())
            assertEquals(0,pending("missing_price").path("total").asInt())
            pg.db.update("UPDATE billing_attempt SET purchase_status='not_billable' WHERE request_id=?",id)
            assertEquals(0,pending().path("total").asInt())
            pg.db.update("UPDATE billing_request SET sale_status='missing_price',sale_amount=-1 WHERE request_id=?",id)
            assertEquals("sale",pending().at("/items/0/pendingSide").asString())
        }
    }

    @Test fun `target and identity filter before paging and only the delivered attempt matches`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val directory = BillDirectoryQuery(pg.reporting, pg.mapper)
            val http = MockMvcBuilders.standaloneSetup(BillingListsController(a.credentials, directory)).pageApi(pg.mapper).build()
            val personal = pg.apiKey(a.team)
            val playground = pg.apiKey(a.team)
            val diagnostic = pg.apiKey(a.team)
            pg.db.update("UPDATE account_api_key SET playground=true WHERE id=?", playground)
            pg.db.update("UPDATE account_api_key SET diagnostic=true WHERE id=?", diagnostic)
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'other')", other)
            fun deliver(id: String, key: UUID, api: String? = "chat/completions", model: String = a.customer,
                        team: UUID = a.team, nativeProtocol: String? = null) {
                val finish = a.finish(id,"final","B",0,10,2).put("api",api).put("publicModel",model)
                if (nativeProtocol != null) finish.put("nativeProtocol",nativeProtocol)
                val outcome = a.outcome(id,"final").put("api",api).put("publicModel",model)
                    .put("keyId",key.toString()).put("teamId",team.toString())
                assertTrue(a.events.accept(finish))
                assertTrue(a.events.accept(outcome))
            }
            deliver("a-alias", personal, model = a.customer + "-alias")
            deliver("b-protocol", personal, "responses", nativeProtocol = "openai-chat")
            deliver("c-playground", playground)
            deliver("d-probe", diagnostic)
            deliver("e-foreign", pg.apiKey(other), team = other)
            deliver("f-unknown-key", UUID.randomUUID())
            deliver("g-unknown-api", personal, null)
            // A completed supplier attempt can be billable even when writing the response failed.
            val lost = "h-lost-response"
            assertTrue(a.events.accept(a.finish(lost,"final","B",0,10,2).put("api","messages")))
            assertTrue(a.events.accept(a.outcome(lost,"final","undelivered").put("api","messages").put("keyId",personal.toString())))
            val id = "z-failover"
            val failed = a.finish(id,"first","A",0,0,0).put("reason","http_error").putNull("usageFinal")
            failed.putObject("reconciliation").put("status","unknown")
            assertTrue(a.events.accept(failed))
            deliver(id, personal)
            pg.db.update("UPDATE account_api_key SET deleted=true WHERE id=?", personal)

            fun page(endpoint: String, kind: String, protocol: String = "openai-chat"): JsonNode {
                val query = get("/admin/billing/requests").with { it.asTestOperator() }
                    .param("from",a.accepted.toString()).param("to",a.accepted.plusSeconds(60).toString())
                    .param("teamId",a.team.toString()).param("publicModel",a.customer).param("protocol",protocol)
                    .param("endpointId",endpoint).param("credentialKind",kind).param("size","1")
                return http.perform(query).andReturn().response.pageResult(pg.mapper).path("data")
            }
            val result = page("B","personal")
            assertEquals(1,result.path("total").asInt())
            val item = result.at("/items/0")
            assertEquals(id,item.path("requestId").asString())
            assertEquals("personal",item.path("credentialKind").asString())
            assertEquals("openai-chat",item.path("protocol").asString())
            assertTrue(item.path("delivered").asBoolean())
            assertEquals("final",item.path("deliveredAttemptId").asString())
            assertEquals("B",item.path("deliveredEndpointId").asString())
            assertEquals(2,item.path("purchases").sumOf { it.path("attempts").asInt() })
            assertEquals(0,page("A","personal").path("total").asInt())
            assertEquals(0,page("B","diagnostic").path("total").asInt())
            assertEquals("c-playground",page("B","playground").at("/items/0/requestId").asString())
            assertEquals("b-protocol",page("B","personal","openai-responses").at("/items/0/requestId").asString())
            val window = HistoryWindow.require(a.accepted,a.accepted.plusSeconds(60))
            assertEquals(9L,directory.bills(null,window,null,1,1)["total"])
            assertEquals(2L,directory.bills(a.team,window,null,1,1,a.customer,"openai-chat","B")["total"])
            val failedPage = directory.bills(a.team,window,null,1,1,a.customer,"anthropic-messages")
            assertEquals(1L,failedPage["total"])
            val undelivered = pg.mapper.valueToTree<JsonNode>(failedPage).at("/items/0")
            assertEquals(lost,undelivered.path("requestId").asString())
            assertFalse(undelivered["delivered"].booleanValue())
            assertTrue(undelivered["deliveredEndpointId"].isNull)
            assertEquals(0,page("B","personal","anthropic-messages").path("total").asInt())
            assertTrue(a.events.accept(a.outcome(id,"first").put("keyId",personal.toString())))
            assertEquals(0,page("B","personal").path("total").asInt())
        }
    }

    @Test fun `personal history survives revocation and playground holds never expose an internal Key`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val key = pg.apiKey(a.team)
            val playground = pg.apiKey(a.team)
            fun owner(id: UUID) = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?",UUID::class.java,id)!!
            val user = owner(key)
            val peer = owner(playground)
            val id = "compacted"
            val start = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","protocol").put("event","attempt_started")
                .put("timestamp",a.accepted.toString()).put("requestId",id).put("attemptId","one").put("api","responses")
                .put("endpointId","B").put("providerId","provider").put("publicModel",a.customer)
            val finish = a.finish(id,"one","B",0,10,2).put("api","responses")
            val outcome = a.outcome(id,"one").put("api","responses").put("keyId",key.toString())
                .put("dispatched",true).put("attemptCount",1)
            for (event in listOf(start,finish,outcome)) assertTrue(a.events.accept(event))
            assertTrue(pg.db.queryForObject("SELECT outcome_fact='{}' FROM billing_request WHERE request_id=?",Boolean::class.java,id)!!)
            pg.db.update("UPDATE account_api_key SET deleted=true WHERE id=?", key)
            val receipt = a.reports.receipt(user,a.team,id)
            assertEquals("personal",receipt["credentialKind"])
            assertEquals(key,receipt["keyId"])
            assertEquals(a.team,receipt["teamId"])
            assertEquals("openai-responses",receipt["protocol"])
            assertEquals(true,receipt["delivered"])
            assertEquals("POSTPAID",receipt["billingMode"])
            assertEquals("-1",receipt["debitedAmount"])
            val hidden = mapOf("ready" to false)
            assertEquals(hidden,a.reports.receipt(peer,a.team,id))
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'other')", other)
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)",user,other)
            assertEquals(hidden,a.reports.receipt(user,other,id))
            val later = Clock.fixed(a.accepted.plus(Duration.ofDays(4)),UTC)
            val expired = BillingEvidenceJournal(pg.mapper,clock = later)
            val reports = BillingReportQuery(pg.db,pg.tx,pg.mapper,expired)
            assertNull(reports.receipt(user,a.team,id)["protocol"])
            val window = HistoryWindow.require(a.accepted,a.accepted.plusSeconds(60))
            val bills = BillDirectoryQuery(pg.reporting,pg.mapper,expired)
            assertEquals(0L,bills.bills(a.team,window,null,1,10,protocol = "openai-chat")["total"])

            pg.db.update("UPDATE account_api_key SET playground=true WHERE id=?",playground)
            val pending = "before-outcome"
            pg.tx.executeWithoutResult { pg.db.openBillingRequest(pending,a.accepted) }
            pg.db.update("""UPDATE billing_request SET hold_state='held',hold_team_id=?,hold_key_id=?,
                hold_public_model=?,hold_api='openai-chat' WHERE request_id=?""",a.team,playground,a.customer,pending)
            val hold = a.reports.receipt(peer,a.team,pending)
            assertEquals("playground",hold["credentialKind"])
            assertFalse(hold.containsKey("keyId"))
            assertEquals("openai-chat",hold["protocol"])
            assertEquals(false,hold["delivered"])
            assertEquals("-1",hold["saleAmount"])
            assertEquals(hidden,a.reports.receipt(user,a.team,pending))
            pg.db.update("UPDATE billing_request SET team_id=? WHERE request_id=?",other,pending)
            assertEquals(hidden,a.reports.receipt(peer,a.team,pending))
        }
    }
}
