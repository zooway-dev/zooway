package org.zooway.control.batch

import org.zooway.control.batch.manifest.ManifestPageSink
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class BatchFileManager(private val files: BatchFileRepo, private val tx: TransactionTemplate) {
    fun register(endpoint: String, file: String, provider: String, model: String, digest: String, count: Long,
                 read: (ManifestPageSink) -> Unit) {
        tx.executeWithoutResult {
            if (files.register(endpoint, file, provider, model, digest, count)) read(files::insertRows)
        }
    }
}
