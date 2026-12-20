package org.zooway.control.publishing

import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class TenantInboxService(private val query: InboxQuery, private val manager: InboxManager) {
    private val resolve: InboxDestination = query::destination
    private val notify = manager.systemSender(resolve)

    fun destinations(page: Int, size: Int, kind: String = "", q: String = "") =
        query.destinations(page, size, kind, q)
    fun campaigns(page: Int, size: Int) = query.campaigns(page, size)
    fun send(input: InboxMessage) = manager.send(input, resolve, query::campaign)

    fun systemNotice(eventId: String, targetScope: String, title: String, content: String) =
        notify(eventId, targetScope, title, content)

    fun systemTeamNotices(title: String, notices: List<Triple<String,UUID,String>>) =
        manager.systemTeamNotices(title, notices)

    fun messages(user: UUID, page: Int, size: Int) = query.messages(user, page, size)
    fun unread(user: UUID) = query.unread(user)
    fun markRead(user: UUID, campaign: UUID?) = manager.markRead(user, campaign)
}
