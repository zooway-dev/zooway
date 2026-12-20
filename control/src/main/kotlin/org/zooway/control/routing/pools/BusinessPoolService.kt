package org.zooway.control.routing.pools

import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class BusinessPoolService(
    private val drafts: BusinessPoolPreviewQuery,
    private val manager: BusinessPoolManager,
) {
    fun list() = drafts.list()

    fun endpoints(publicModel: String, api: String) = drafts.published(publicModel, api)

    fun preview(mayUsePurchasePrice: Boolean, id: UUID, pool: BusinessPoolConfig) =
        drafts.preview(mayUsePurchasePrice, id, pool)

    fun save(mayUsePurchasePrice: Boolean, id: UUID, pool: BusinessPoolConfig) =
        manager.save(id, pool) { drafts.validate(mayUsePurchasePrice, pool) }

    fun publishedOrder(id: UUID) = manager.publishedOrder(id)

    fun remove(id: UUID) = manager.remove(id)
}
