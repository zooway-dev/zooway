package org.zooway.control.publishing

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal typealias InboxDestination = (scope: String, system: Boolean) -> String
internal typealias SystemNotice = (eventId: String, targetScope: String, title: String, content: String) -> Unit

@Component
internal class InboxManager(
    private val tx: TransactionTemplate,
    private val repo: InboxRepo,
    private val teamRepo: TeamRepo,
) {
    fun send(input: InboxMessage, destination: InboxDestination, campaign: (UUID) -> Map<String, Any?>): Map<String, Any?> =
        tx.execute { campaign(insert(input, null, destination)!!) }

    // Bind once at the caller. Resolve the current recipients inside each funding or admission transaction.
    fun systemSender(destination: InboxDestination): SystemNotice = { eventId, targetScope, title, content ->
        tx.executeWithoutResult {
            insert(InboxMessage("billing", targetScope, title, content), label(eventId, 512), destination)
        }
    }

    private fun insert(input: InboxMessage, eventId: String?, destination: InboxDestination): UUID? {
        if (input.category !in setOf("billing","ops","release")) badInput("Unknown inbox category")
        val scope = label(input.targetScope, 300)
        return repo.insert(input, eventId, scope, destination(scope, eventId != null))
    }

    fun systemTeamNotices(title: String, notices: List<Triple<String,UUID,String>>) {
        if (notices.isEmpty()) return
        val teams = notices.map { it.second }.distinct().toTypedArray()
        tx.executeWithoutResult {
            val valid = teamRepo.lockInboxTeams(teams)
            if (valid.size != teams.size) badInput("Unknown inbox destination")
            repo.insertForTeams(title, notices)
        }
    }

    fun markRead(user: UUID, campaign: UUID?) = repo.markRead(user, campaign)
}
