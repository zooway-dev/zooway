package org.zooway.control.batch.manifest

import org.zooway.common.files.UploadWorkFiles
import org.zooway.control.http.badInput
import java.io.DataInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import org.springframework.stereotype.Component

internal typealias ManifestPageSink = (List<Array<Any>>) -> Unit

@Component
internal class BatchManifestClient {
    fun withManifest(input: InputStream, size: Long, consume: (Path) -> Unit) {
        val temp = UploadWorkFiles.create("batch-manifest-", ".bin")
        try {
            // Finish reading the network before starting the write transaction.
            val copied = Files.newOutputStream(temp).use { input.copyTo(it) }
            if (copied != size) badInput("Truncated Batch manifest")
            consume(temp)
        } finally { Files.deleteIfExists(temp) }
    }

    fun read(temp: Path, endpoint: String, file: String, count: Long, append: ManifestPageSink) {
        DataInputStream(Files.newInputStream(temp).buffered()).use { input ->
            var remaining = count
            val id = ByteArray(32)
            while (remaining > 0) {
                val page = List(minOf(remaining,512).toInt()) {
                    input.readFully(id)
                    val tokens = input.readLong()
                    val output = input.readLong()
                    if (tokens <= 0 || output < 0) badInput("Invalid Batch token bounds")
                    arrayOf<Any>(endpoint,file,HexFormat.of().formatHex(id),tokens,output)
                }
                append(page)
                remaining -= page.size
            }
        }
    }
}
