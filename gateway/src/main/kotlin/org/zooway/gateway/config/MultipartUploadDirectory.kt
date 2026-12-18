package org.zooway.gateway.config

import org.zooway.common.files.UploadWorkFiles
import java.nio.file.Path
import org.springframework.boot.http.codec.CodecCustomizer
import org.springframework.boot.webflux.autoconfigure.ReactiveMultipartProperties
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.codec.CodecConfigurer
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader
import org.springframework.stereotype.Component

/** Keep Boot's multipart limits and put its spill files under the same writer ownership as Batch. */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
internal class MultipartUploadDirectory(settings: ReactiveMultipartProperties) : CodecCustomizer {
    val path: Path = settings.fileStorageDirectory?.let { UploadWorkFiles.directory(Path.of(it).resolve("zooway-uploads")) }
        ?: UploadWorkFiles.directory()

    override fun customize(configurer: CodecConfigurer) {
        configurer.defaultCodecs().configureDefaultCodec { codec ->
            if (codec is DefaultPartHttpMessageReader) codec.setFileStorageDirectory(path)
        }
    }
}
