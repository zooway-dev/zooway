package org.zooway.control.registration

import org.zooway.common.access.operatorAllows
import org.zooway.control.PostgresFixture
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import java.io.BufferedReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus

internal class TestMailServiceTest {
    private val route = "/admin/settings/test-email"
    private val actor = UUID.randomUUID()
    private fun attempt(pg: PostgresFixture, id: UUID = actor) = pg.db.queryForObject(
        """INSERT INTO operator_audit(user_id,actor_type,method,route)
            VALUES (?,'operator','POST',?) RETURNING id,create_time""",
        { r, _ -> AuditAttempt(r.getLong(1), r.getTimestamp(2)) }, id,route)

    private fun service(pg: PostgresFixture, settings: SignupMailSettings) =
        TestMailService(settings, SignupMailClient(settings), TestMailQuery(pg.db))

    @Test fun `only the two operator roles can check a missing deployment without revealing credentials`() {
        for (method in listOf("POST","GET")) {
            for (role in listOf("accounts","security")) assertTrue(operatorAllows(setOf(role),route,method))
            for (role in listOf("finance","audit","catalog","operations")) assertFalse(operatorAllows(setOf(role),route,method))
        }
        assertFalse(operatorAllows(setOf("security"),route,"DELETE"))
        PostgresFixture.dml().retainingOnFailure { pg ->
            val secret = UUID.randomUUID().toString()
            val mail = service(pg, SignupMailSettings(username="fixture",password=secret))
            val deployment = mail.status()
            assertEquals(listOf("CONTROL_SIGNUP_SMTP_HOST","CONTROL_SIGNUP_SMTP_FROM"),deployment["missing"])
            val error = assertThrows(ControlProblem::class.java) { mail.send(actor,attempt(pg),"admin@example.test") }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE,error.statusCode)
            assertTrue(error.reason!!.contains("CONTROL_SIGNUP_SMTP_HOST"))
            assertFalse((deployment.toString()+error.body.toString()).contains(secret))
        }
    }

    @Test fun `one real SMTP envelope and independent cross-replica rate limits without a verification code`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { socket ->
                socket.soTimeout = 5000
                val settings = SignupMailSettings(host="127.0.0.1",port=socket.localPort,from="sender@example.test",
                    security="plain",hourlyLimit=2)
                val replica = service(pg,settings)
                val first = relay(socket)
                assertEquals(true,replica.send(actor,attempt(pg),"Admin@example.test")["sent"])
                val letter = first.get(5,TimeUnit.SECONDS)
                assertTrue(letter.contains("To: <admin@example.test>"))
                assertFalse(letter.contains("verification code"))
                val next = service(pg,settings)
                val limited = assertThrows(ControlProblem::class.java) { next.send(actor,attempt(pg),"second@example.test") }
                assertEquals(HttpStatus.TOO_MANY_REQUESTS,limited.statusCode)
                pg.db.update("UPDATE operator_audit SET http_status=429 WHERE id=(SELECT max(id) FROM operator_audit)")
                val second = UUID.randomUUID()
                val refused = relay(socket, reject = true)
                val error = assertThrows(ControlProblem::class.java) { next.send(second,attempt(pg,second),"second@example.test") }
                assertEquals(HttpStatus.BAD_GATEWAY,error.statusCode)
                assertFalse(error.body.toString().contains("private-server-reply"))
                assertNull(error.cause)
                refused.get(5,TimeUnit.SECONDS)
                val third = UUID.randomUUID()
                val hourly = assertThrows(ControlProblem::class.java) { replica.send(third,attempt(pg,third),"third@example.test") }
                assertEquals(HttpStatus.TOO_MANY_REQUESTS,hourly.statusCode)
                assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM account_email_quota",Int::class.java))
                assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM account_email_verification",Int::class.java))
                val invalid = assertThrows(ControlProblem::class.java) {
                    replica.send(actor,attempt(pg),"x@test.invalid\r\nBcc: other@example.test")
                }
                assertEquals(HttpStatus.BAD_REQUEST,invalid.statusCode)
            }
        }
    }

    private fun relay(server: ServerSocket, reject: Boolean = false) = FutureTask {
        server.accept().use { client ->
            client.soTimeout = 5000
            val read = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            val write = PrintWriter(client.getOutputStream(),true,Charsets.US_ASCII)
            write.println("220 test")
            assertEquals("EHLO localhost",read.readLine())
            write.println("250 OK")
            assertEquals("MAIL FROM:<sender@example.test>",read.readLine())
            if (reject) {
                write.println("550 private-server-reply")
                return@use ""
            }
            receive(read,write)
        }
    }.also { Thread.ofVirtual().start(it) }

    private fun receive(read: BufferedReader, write: PrintWriter): String {
        write.println("250 OK")
        assertEquals("RCPT TO:<admin@example.test>",read.readLine())
        write.println("250 OK")
        assertEquals("DATA",read.readLine())
        write.println("354 send data")
        val body = generateSequence { read.readLine() }.takeWhile { it != "." }.joinToString("\n")
        write.println("250 accepted")
        assertEquals("QUIT",read.readLine())
        return body
    }
}
