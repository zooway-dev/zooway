package org.zooway.control.accounts

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.zooway.common.access.AccessSnapshot
import org.zooway.control.PostgresFixture
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

internal class ChatAdmissionSnapshotTest {
    @Test fun `missing or legacy unlimited credit never grants internal admission`() {
        val mapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
        fun read(extra: String) = mapper.readValue(
            """{"retryEnabled":false,"affinityEnabled":false,"revision":1,"customerRpmScopes":0,"customerTpmScopes":0$extra}""",
            AccessSnapshot.Client::class.java)
        assertFalse(read("").internalChatWithoutHold())
        assertFalse(read(""","unlimitedPostpaidChat":true""").internalChatWithoutHold())
        assertFalse(read(""","internalChatWithoutHold":null""").internalChatWithoutHold())
        val internal = read(""","internalChatWithoutHold":true""")
        assertTrue(internal.internalChatWithoutHold())
        val written = mapper.readTree(mapper.writeValueAsBytes(internal))
        assertTrue(written.path("internalChatWithoutHold").asBoolean())
        assertFalse(written.has("unlimitedPostpaidChat"))
    }

    @Test fun `commercial teams require a wallet check even with unlimited credit and no budget`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val projection = AccountFixture(pg.db, pg.tx).gatewayAccess
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'spending policy')", team)
            val key = pg.apiKey(team)
            fun eligible() = projection.access().keys().values.single { it.keyId() == key }.internalChatWithoutHold()
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID' WHERE id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET credit_limit=0, credit_currency='CNY' WHERE id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET credit_limit=-1, customer_rpm_limit=60 WHERE id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_api_key SET budget_limit=1 WHERE id=?", key)
            assertFalse(eligible())
        }
    }

    @Test fun `only internal departments without a budget or TPM can skip the check`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val projection = AccountFixture(pg.db, pg.tx).gatewayAccess
            val team = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_team(id,name,internal_use,billing_mode)
                VALUES (?, 'internal department', true, 'POSTPAID')""", team)
            val key = pg.apiKey(team)
            fun eligible() = projection.access().keys().values.single { it.keyId() == key }.internalChatWithoutHold()
            assertTrue(eligible())
            pg.db.update("UPDATE account_api_key SET budget_limit=1 WHERE id=?", key)
            assertFalse(eligible())
            pg.db.update("UPDATE account_api_key SET budget_limit=-1, tpm_limit=60 WHERE id=?", key)
            assertFalse(eligible())
            pg.db.update("UPDATE account_api_key SET tpm_limit=-1 WHERE id=?", key)
            pg.db.update("UPDATE account_member SET customer_tpm_limit=60 WHERE team_id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_member SET customer_tpm_limit=-1 WHERE team_id=?", team)
            pg.db.update("UPDATE account_team SET customer_tpm_limit=60 WHERE id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET customer_tpm_limit=-1, customer_rpm_limit=60 WHERE id=?", team)
            assertTrue(eligible())
        }
    }
}
