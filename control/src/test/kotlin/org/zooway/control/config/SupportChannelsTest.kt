package org.zooway.control.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import org.zooway.control.config.site.SiteUpdate
import org.zooway.control.config.site.SupportChannel
import java.util.Base64

internal class SupportChannelsTest {
    private val site = "/settings/site"
    private val admin = "/admin$site"
    private val details = "$site/support-channels"
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFgAI/ScL7WQAAAABJRU5ErkJggg=="
    private val image = "data:image/png;base64,$png"

    @Test fun `only portal sessions see private contacts and neither initial payload includes images`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            assertFalse(http.call(get(site))["hasSupportChannels"].booleanValue())
            assertEquals(0, http.call(get(details)).size())
            http.user("support-reader")
            val user = http.credentials.login("support-reader", http.portalPassword)
            val privateChannel = """{"name":"On call","note":"internal contact","guestVisible":false,"linkUrl":"tg://resolve?domain=example"}"""
            val mixed = """{"supportUrl":"/contact","supportChannels":[{"name":"Sales","imageUrl":"$image"},
                $privateChannel,{"name":"Forum","linkUrl":"https://example.org","guestVisible":true}]}"""
            val saved = http.call(put(admin).header("X-Request-Id", "save-contacts"), http.root, mixed)
            assertEquals(saved, http.call(get(admin), http.root))
            val channels = saved["supportChannels"]
            assertEquals(3, channels.size())
            assertEquals(image, channels[0]["imageUrl"].asString())
            assertTrue(channels[0]["guestVisible"].booleanValue())
            assertEquals(channels, http.call(get(details), user))
            val guests = http.call(get(details).param("signedIn", "true"))
            assertEquals(listOf(channels[0], channels[2]), guests.toList())
            for (token in listOf(null, user)) {
                val first = http.call(get(site), token)
                assertTrue(first["hasSupportChannels"].booleanValue())
                assertFalse(first.has("supportChannels"))
                assertFalse(first.toString().contains(png))
                assertEquals("/contact", first["supportUrl"].asString())
            }
            val audit = pg.db.queryForObject("""SELECT summary::text FROM operator_audit WHERE
                request_id='save-contacts' AND action='site.settings_updated'""", String::class.java)
            val summary = pg.mapper.readTree(checkNotNull(audit))
            assertEquals(2, summary.size())
            assertEquals(3, summary["supportChannelCount"].intValue())
            assertEquals(saved["siteName"], summary["siteName"])
            http.call(get(details), http.root, expected = 401)
            http.call(delete("/account/session"), user, expected = 204)
            http.call(get(details), user, expected = 401)
            assertEquals(guests, http.call(get(details)))
        }
    }

    @Test fun `private only channels hide the entry and unrelated settings preserve the list until an explicit clear`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val id = http.user("agent")
            http.provision(id, "agent", "audit")
            val operator = http.login("agent")["sessionToken"].asString()
            val user = http.credentials.login("agent", http.portalPassword)
            val change = """{"supportChannels":[{"name":"Group","guestVisible":false}]}"""
            http.call(put(admin), operator, change, 403)
            val list = http.call(put(admin), http.root, change)["supportChannels"]
            http.call(get(admin), operator, expected = 403)
            assertFalse(http.call(get(site))["hasSupportChannels"].booleanValue())
            assertEquals(0, http.call(get(details)).size())
            assertTrue(http.call(get(site), user)["hasSupportChannels"].booleanValue())
            assertEquals(list, http.call(get(details), user))
            for (patch in listOf("""{"supportChannels":null}""", """{"footerText":"updated"}""")) {
                assertEquals(list, http.call(put(admin), http.root, patch)["supportChannels"])
            }
            http.call(put(admin), http.root, """{"supportChannels":[null]}""", 400)
            http.call(put(admin), http.root, """{"supportChannels":[{"name":"Bad","linkUrl":"javascript:1"}]}""", 400)
            assertEquals(list, http.call(get(details), user))
            http.call(put(admin), http.root, """{"supportChannels":[]}""")
            assertFalse(http.call(get(site), user)["hasSupportChannels"].booleanValue())
            assertEquals(0, http.call(get(details), user).size())
        }
    }

    @Test fun `supported clients are explicit and invalid destinations or images reject the whole change`() {
        val channel = SupportChannel("Support")
        fun reject(vararg invalid: SupportChannel) {
            val error = assertThrows(ResponseStatusException::class.java) {
                SiteUpdate(supportChannels = listOf(channel) + invalid).validate()
            }
            assertEquals(400, error.statusCode.value())
        }
        val links = listOf("dingtalk", "feishu", "lark", "msteams", "wxwork", "slack", "tg").map { "$it://open?id=1" }
        SiteUpdate(supportChannels = (links + "mailto:help@example.org").map {
            channel.copy(linkUrl = it, imageUrl = "/images/qr.png")
        }).validate()
        reject(channel.copy(name = " "))
        reject(channel.copy(name = "a".repeat(33)))
        reject(channel.copy(note = "x".repeat(121)))
        reject(*Array(8) { channel })
        for (link in listOf("file:///tmp/a", "//example.org", "https://a@b", "tg:foo", "tg://", "/x",
            "mailto:bad", "mailto:x@example.org%0D%0ABcc:other@example.org", "javascript:alert(1)")) {
            reject(channel.copy(linkUrl = link))
        }
        for (url in listOf("/x.%73VG?x=1", "https://example.org/icon.svgz", "data:image/svg+xml;base64,PHN2Zy8+",
            "data:image/png;base64,PHN2Zy8+", "data:image/webp;base64,$png", "//example.org/x", "data:text/plain,abc")) {
            reject(channel.copy(imageUrl = url))
        }
    }

    @Test fun `individual and combined caps use decoded image bytes`() {
        val bytes = Base64.getDecoder().decode(png)
        fun sample(size: Int): SupportChannel {
            val padded = bytes.copyOf(size)
            bytes.copyInto(padded, size - 12, bytes.size - 12)
            return SupportChannel("QR", imageUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(padded))
        }
        val full = List(4) { sample(128 * 1024) }
        SiteUpdate(supportChannels = full).validate()
        for (invalid in listOf(full + SupportChannel("More", imageUrl = image), listOf(sample(128 * 1024 + 1)))) {
            val error = assertThrows(ResponseStatusException::class.java) { SiteUpdate(supportChannels = invalid).validate() }
            assertEquals(400, error.statusCode.value())
        }
    }
}
