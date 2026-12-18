package org.zooway.control.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.pg-repack")
internal data class RepackSettings(val bin: String = "pg_repack")
