package org.zooway.control

import org.zooway.common.config.NodeSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.files.UploadWorkCleaner
import org.springframework.context.annotation.Import
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@ConfigurationPropertiesScan("org.zooway.control.config")
@Import(NodeSettings::class, LocalDiskSettings::class, UploadWorkCleaner::class)
@SpringBootApplication
class ControlApplication

fun main(args: Array<String>) {
    runApplication<ControlApplication>(*args)
}
