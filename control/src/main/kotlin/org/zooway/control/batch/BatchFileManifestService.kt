package org.zooway.control.batch

import org.zooway.control.batch.manifest.BatchManifestClient
import org.zooway.control.http.badInput
import java.io.InputStream
import org.springframework.stereotype.Service

@Service
internal class BatchFileManifestService(
    private val client: BatchManifestClient,
    private val manager: BatchFileManager,
) {
    fun save(endpoint: String, file: String, provider: String, model: String, digest: String, size: Long, input: InputStream) {
        if (size !in 48L..(100L*1024*1024) || size % 48 != 0L || digest.length != 64 || digest.any { it !in '0'..'9' && it !in 'a'..'f' })
            badInput("Invalid Batch manifest")
        client.withManifest(input, size) { temp ->
            val count = size / 48
            manager.register(endpoint, file, provider, model, digest, count) { append ->
                client.read(temp, endpoint, file, count, append)
            }
        }
    }
}
