package org.zooway.control.api.internal.tasks

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.batch.BatchFileManifestService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class BatchFileManifestController(private val auth: CatalogTokens, private val manifests: BatchFileManifestService) {
    @PutMapping("/internal/batch-manifests/{endpoint}/{file}", consumes=["application/octet-stream"])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable endpoint: String, @PathVariable file: String,
             @RequestParam provider: String, @RequestParam model: String, @RequestParam digest: String) {
        auth.service(request)
        manifests.save(endpoint, file, provider, model, digest, request.contentLengthLong, request.inputStream)
    }
}
