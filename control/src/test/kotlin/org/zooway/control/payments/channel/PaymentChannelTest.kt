package org.zooway.control.payments.channel

import com.sun.net.httpserver.HttpServer
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.PostgresFixture
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.PaymentCheckoutSettings
import org.springframework.mock.env.MockEnvironment
import org.zooway.control.credentials.ManagedCredentials
import java.math.BigDecimal
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

internal class PaymentChannelTest {
    @Test
    fun `stripe and epay use processor units without rounding or silently accepting extra precision`() {
        for (currency in listOf("JPY","KRW","VND")) {
            assertEquals(120L, PaymentAmounts.minor(BigDecimal("120.00"),currency))
            assertThrows<ResponseStatusException> { PaymentAmounts.minor(BigDecimal("120.01"),currency) }
        }
        for (currency in listOf("IDR","CNY","USD")) {
            assertEquals(12001L,PaymentAmounts.minor(BigDecimal("120.01"),currency))
        }
        val settings = PaymentChannel(publicBaseUrl="https://portal.example", allowedRedirectOrigins=listOf("https://customer.example"))
        assertEquals("https://customer.example/pay?tab=orders", checkoutRedirect("https://customer.example/pay?tab=orders",settings))
        for (bad in listOf("https://customer.example.invalid", "http://customer.example", "https://customer.example:8443/check",
            "https://customer.example@wrong.example", "//customer.example/return")) {
            assertThrows<ResponseStatusException> { checkoutRedirect(bad,settings) }
        }
        assertThrows<ResponseStatusException> { epayFields("money=100&money=200") }
    }

    @Test
    fun `timestamp signature covers the exact bytes and accepts any matching v1 within the allowed window`() {
        val now = Instant.now().epochSecond
        val secret = UUID.randomUUID().toString()
        val bytes = "{ \"memo\":\"人民币\" }".toByteArray(UTF_8)
        val hmac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(),"HmacSHA256")) }
        hmac.update("$now.".toByteArray())
        val header = "v1=" + "0".repeat(64) + ",t=$now,v1=" + HexFormat.of().formatHex(hmac.doFinal(bytes))
        val signature = StripeSignature.parse(header, now + 300)
        assertTrue(signature.matches(bytes,secret))
        assertFalse(signature.matches(bytes + 32.toByte(),secret))
        assertThrows<ResponseStatusException> { StripeSignature.parse(header,now+301) }
        assertThrows<ResponseStatusException> { StripeSignature.parse(header,now-301) }
        assertThrows<ResponseStatusException> { StripeSignature.parse("$header,t=$now",now) }
    }

    @Test
    fun `creem signs the original bytes and preserves gross tax and net separately`() {
        // RFC 4231 HMAC-SHA256 test case 2 gives an independent known digest.
        val bytes = "what do ya want for nothing?".toByteArray(UTF_8)
        val signature = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
        assertTrue(signatureMatches(creemSignature(bytes,"Jefe"),signature))
        assertFalse(signatureMatches(creemSignature(bytes + 32.toByte(),"Jefe"),signature))
        val revision = ChannelVersion(2,PaymentChannel())
        val id = UUID.randomUUID()
        val mapper = JsonMapper.builder().build()
        fun receipt(changes: Map<String,Any?>, mode: String = "prod", testMode: Boolean = false, allow: Boolean = false): PaymentReceipt {
            val order = mapOf("id" to "ord_1","type" to "onetime","status" to "paid","currency" to "EUR","product" to "prod_1",
                "amount" to 1010,"sub_total" to 1010,"amount_paid" to 1212,"tax_amount" to 202) + changes
            val session = mapOf("id" to "ch_1","mode" to mode,"status" to "completed","product" to mapOf("id" to "prod_1"),
                "metadata" to mapOf("order_id" to id.toString()),"order" to order)
            val body = mapper.readTree(mapper.writeValueAsBytes(session))
            return creemReceipt(body,id,revision.copy(settings=PaymentChannel(testMode=testMode)),allow)
        }
        val paid = receipt(emptyMap())
        assertEquals(BigDecimal("10.10"),paid.amount)
        assertEquals(1212L,paid.grossMinor)
        assertEquals(202L,paid.taxMinor)
        assertEquals(BigDecimal("10.10"),receipt(mapOf("tax_amount" to 0,"amount_paid" to 1010)).amount)
        for (invalid in listOf(mapOf("amount_paid" to 1211),mapOf("amount_paid" to null),mapOf("tax_amount" to -1),
            mapOf("amount_paid" to 1212.5),mapOf("sub_total" to null),mapOf("type" to "recurring"),mapOf("product" to "prod_2"))) {
            assertThrows<ResponseStatusException> { receipt(invalid) }
        }
        for (mode in listOf("test","sandbox")) {
            assertThrows<ResponseStatusException> { receipt(emptyMap(),mode) }
            assertThrows<ResponseStatusException> { receipt(emptyMap(),mode,true,false) }
            assertEquals(BigDecimal("10.10"),receipt(emptyMap(),mode,true,true).amount)
        }
        assertThrows<ResponseStatusException> { receipt(emptyMap(),"local") }
        assertThrows<ResponseStatusException> { receipt(emptyMap(),"prod",true,true) }
    }

    @Test
    fun `same order credentials survive rotation and checkout sends a real bounded form after commit`() {
        PostgresFixture.open().use { pg ->
            val captured = AtomicReference<Map<String,String>>()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(),0),0)
            server.createContext("/v1/checkout/sessions") { exchange ->
                val input = exchange.requestBody.readAllBytes().toString(UTF_8)
                captured.set(input.split('&').associate { field ->
                    URLDecoder.decode(field.substringBefore('='),UTF_8) to URLDecoder.decode(field.substringAfter('='),UTF_8)
                } + ("auth" to exchange.requestHeaders.getFirst("Authorization")) + ("key" to exchange.requestHeaders.getFirst("Idempotency-Key")))
                val reply = "{\"id\":\"cs_test\",\"url\":\"https://checkout.stripe.com/c/pay/reference\"}".toByteArray()
                exchange.sendResponseHeaders(200,reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            server.start()
            try { exerciseCheckout(pg, server.address.port, captured) } finally { server.stop(0) }
        }
    }

    private fun exerciseCheckout(pg:PostgresFixture, port:Int, captured:AtomicReference<Map<String,String>>) {
        val repo = PaymentChannelRepo(pg.db,pg.mapper)
        val keys = ManagedCredentials(CredentialKeyring.parse("10".repeat(32)), SystemConfigRepo(pg.db)::registerKey)
        val manager = PaymentChannelManager(repo,keys,pg.tx)
        val endpoint = URI.create("http://localhost:$port/v1/checkout/sessions")
        val client = CheckoutClient(endpoint,endpoint,endpoint,pg.mapper)
        val channels = PaymentChannelService(repo,manager,keys,client,PaymentCheckoutSettings(MockEnvironment()))
        val first = UUID.randomUUID().toString()
        channels.save("stripe", PaymentChannelInput(enabled=true,publicBaseUrl="https://portal.example", currencies=listOf("IDR"),
            webhookSecret=UUID.randomUUID().toString(),secretKey=first))
        val id = UUID.randomUUID()
        val request = channels.prepare("stripe",id,"IDR",BigDecimal("120.05"),null,null,null)
        channels.save("stripe",PaymentChannelInput(secretKey=UUID.randomUUID().toString()))
        val creemKey = UUID.randomUUID().toString()
        channels.save("creem",PaymentChannelInput(enabled=true,publicBaseUrl="https://portal.example",currencies=listOf("EUR"),
            apiKey=creemKey,webhookSecret=UUID.randomUUID().toString(),testMode=true))
        assertTrue(channels.available().none { it["channel"]=="creem" })
        assertThrows<ResponseStatusException> { channels.prepare("creem",id,"EUR",BigDecimal.TEN,null,null,null,"prod_1") }
        assertFalse(pg.mapper.writeValueAsString(channels.get("creem")).contains(creemKey))
        client.use { assertEquals(CheckoutSession("cs_test","https://checkout.stripe.com/c/pay/reference"),channels.checkoutSession(request)) }
        val result = captured.get()
        assertEquals(listOf("12005","idr",id.toString(),id.toString(),id.toString(),"Bearer $first"),
            listOf("line_items[0][price_data][unit_amount]","line_items[0][price_data][currency]","metadata[order_id]",
                "client_reference_id","key","auth").map(result::get))
        val json = pg.db.queryForObject("SELECT string_agg(config::text,'') FROM payment_channel",String::class.java)!!
        assertFalse(json.contains(first))
        assertFalse(pg.mapper.writeValueAsString(channels.get("stripe")).contains("ciphertext"))
        assertEquals(2L, channels.get("stripe")["version"])
    }
}
