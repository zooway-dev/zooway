package org.zooway.control.registration

import org.zooway.common.id.UuidV7
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.io.BufferedReader
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** A single ASCII mailbox. Both the SMTP envelope and the generated message use this same address. */
internal fun signupMailbox(input: String): String {
    fun invalid(): Nothing = throw ControlProblem(HttpStatus.BAD_REQUEST, "SIGNUP_EMAIL_INVALID", "email",
        "Enter a single valid email address.")
    if (input.length > 254 || input.any { it.code !in 32..126 }) invalid()
    val address = input.trim().lowercase()
    val local = address.substringBefore('@')
    val domain = address.substringAfter('@', "")
    val validLocal = local.length in 1..64 && !local.startsWith('.') && !local.endsWith('.') && ".." !in local &&
        local.all { it in 'a'..'z' || it in '0'..'9' || it in ".!#\$%&'*+-/=?^_`{|}~" }
    val validDomain = domain.isNotEmpty() && domain.split('.').all { part ->
        part.length in 1..63 && !part.startsWith('-') && !part.endsWith('-') &&
            part.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    }
    if (!validLocal || !validDomain) invalid()
    return address
}

@Component
internal class SignupMailClient(private val settings: SignupMailSettings) {
    private val sender = settings.from.takeIf(String::isNotBlank)?.let(::signupMailbox)

    fun requireConfigured() {
        if (settings.host.isBlank() || sender == null) throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE,
            "SIGNUP_MAIL_UNAVAILABLE", "email", "The registration mailbox is unavailable.")
    }

    fun send(to: String, token: String) = sendMessage(to, "Portal registration verification code",
        "Your registration code (valid for 10 minutes):\n$token\n\nIf you did not request registration, you can ignore this message.")

    fun sendMessage(to: String, subject: String, text: String) {
        requireConfigured()
        require(subject.isNotBlank() && subject.length <= 180 && subject.none(Char::isISOControl))
        require(text.length <= 16_384)
        send(signupMailbox(to), subject, text)
    }

    private fun send(to: String, subject: String, text: String) {
        val raw = Socket()
        raw.use {
            raw.connect(InetSocketAddress(settings.host, settings.port), 5_000)
            raw.soTimeout = 5_000
            val initial = if (settings.security == "tls") secure(raw) else raw
            var smtp = Exchange(initial)
            smtp.expect(220)
            smtp.command("EHLO localhost", 250)
            if (settings.security == "starttls") {
                smtp.command("STARTTLS", 220)
                smtp = Exchange(secure(raw))
                smtp.command("EHLO localhost", 250)
            }
            if (settings.username.isNotEmpty()) {
                val secret = "\u0000${settings.username}\u0000${settings.password}".toByteArray(Charsets.UTF_8)
                smtp.command("AUTH PLAIN " + Base64.getEncoder().encodeToString(secret), 235)
            }
            smtp.command("MAIL FROM:<$sender>", 250)
            smtp.command("RCPT TO:<$to>", 250, 251)
            smtp.command("DATA", 354)
            val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC))
            val title = if (subject.all { it.code in 32..126 }) subject else
                "=?UTF-8?B?" + Base64.getEncoder().encodeToString(subject.toByteArray(Charsets.UTF_8)) + "?="
            val ascii = text.all { it.code in 32..126 || it == '\n' }
            val content = if (ascii) text.lines().joinToString("\r\n") { if (it.startsWith('.')) ".$it" else it }
                else Base64.getMimeEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
            smtp.command(listOf("From: <$sender>", "To: <$to>", "Subject: $title", "Date: $date",
                "Message-ID: <${UuidV7.create()}@${sender!!.substringAfter('@')}>", "MIME-Version: 1.0",
                "Content-Type: text/plain; charset=utf-8", "Content-Transfer-Encoding: " + if (ascii) "7bit" else "base64",
                "", content, ".").joinToString("\r\n"), 250)
            // The relay committed DATA. A disconnected QUIT must not invalidate the delivered verification code.
            try { smtp.write("QUIT") } catch (_: IOException) { /* DATA was accepted. */ }
        }
    }

    private fun secure(socket: Socket): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(socket, settings.host, settings.port, true) as SSLSocket
        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        tls.startHandshake()
        return tls
    }

    private class Exchange(socket: Socket) {
        private val reader: BufferedReader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        private val writer = socket.getOutputStream().bufferedWriter(Charsets.US_ASCII)

        fun write(line: String) {
            writer.write(line)
            writer.write("\r\n")
            writer.flush()
        }

        fun command(line: String, vararg expected: Int) {
            write(line)
            expect(*expected)
        }

        fun expect(vararg expected: Int) {
            repeat(64) {
                val line = replyLine()
                val code = line.take(3).toIntOrNull()
                if (code == null || code !in expected || line.getOrNull(3) !in listOf(null, '-', ' ')) {
                    throw IOException("Registration SMTP relay returned status ${code ?: 0}")
                }
                if (line.getOrNull(3) != '-') return
            }
            throw IOException("Too many SMTP continuation lines")
        }

        // The greeting arrives before STARTTLS. Limit allocation to one SMTP reply line including its terminator.
        private fun replyLine(): String {
            val line = StringBuilder()
            repeat(512) {
                val ch = reader.read()
                if (ch < 0) throw IOException("Registration SMTP relay closed the connection")
                if (ch == '\n'.code) return line.toString().removeSuffix("\r")
                line.append(ch.toChar())
            }
            throw IOException("Registration SMTP relay sent an oversized reply line")
        }
    }
}
