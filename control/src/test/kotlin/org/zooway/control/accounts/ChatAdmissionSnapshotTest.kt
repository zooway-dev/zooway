package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class ChatAdmissionSnapshotTest {
    @Test fun `a snapshot without the new permission still requires a wallet check`() {
        val json = """{"retryEnabled":false,"affinityEnabled":false,"revision":1,"customerRpmScopes":0,"customerTpmScopes":0}"""
        val client = tools.jackson.databind.json.JsonMapper.builder().build().readValue(json, org.zooway.common.access.AccessSnapshot.Client::class.java)
        assertEquals(false, client.unlimitedPostpaidChat())
    }

    @Test fun `only an unlimited postpaid team with no budget or TPM gets the fast path`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val projection = AccountFixture(pg.db, pg.tx).gatewayAccess
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'spending policy')", team)
            val key = pg.apiKey(team)
            fun eligible() = projection.access().keys().values.single { it.keyId() == key }.unlimitedPostpaidChat()
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET billing_mode='POSTPAID' WHERE id=?", team)
            assertTrue(eligible())
            pg.db.update("UPDATE account_team SET credit_limit=0, credit_currency='CNY' WHERE id=?", team)
            assertFalse(eligible())
            pg.db.update("UPDATE account_team SET credit_limit=-1 WHERE id=?", team)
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
