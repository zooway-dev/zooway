package org.zooway.control.api.admin.platform

import org.zooway.control.accounts.access.ModelKeyHeaderService
import org.zooway.control.accounts.access.ModelKeyHeaderService.Settings
import org.zooway.control.accounts.access.ModelKeyHeaderService.Update
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/settings/model-key-headers")
internal class ModelKeyHeadersController(private val headers: ModelKeyHeaderService) {
    @GetMapping
    fun current() = headers.current()

    @PutMapping
    fun update(@RequestBody change: Update): Settings = headers.update(change)
}
