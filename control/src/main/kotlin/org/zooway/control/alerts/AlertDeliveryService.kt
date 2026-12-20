package org.zooway.control.alerts

import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.http.missing
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class AlertDeliveryService(
    private val repo: AlertRepo,
    private val history: AlertHistoryQuery,
    private val client: AlertWebhookClient,
) {
    fun test(id: String) {
        if (!history.enabled(id)) missing()
        val row = repo.enqueue("test/${UuidV7.create()}","test",id,"info",uiText("alert.test")) ?: missing()
        if (repo.claim(row)?.let(::send) != true) throw ResponseStatusException(HttpStatus.BAD_GATEWAY,"Alert channel did not confirm delivery")
    }

    fun drain() {
        repo.expire()
        repeat(16) {
            val next = repo.claim(null) ?: return
            send(next)
        }
    }

    private fun send(row: AlertDelivery): Boolean {
        val ok = try {
            val target = history.target(row.channel)
            target != null && target.enabled && client.send(row, target)
        } catch (_: java.io.IOException) {
            false
        } catch (_: java.security.GeneralSecurityException) {
            false
        }
        val state = if (ok) "delivered" else if (row.attempts >= 3 || row.test) "failed" else "pending"
        repo.finish(row, state, ok)
        return ok
    }
}
