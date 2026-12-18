package org.zooway.control.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.signup.smtp")
class SignupMailSettings(
    val host: String = "",
    val port: Int = 587,
    val from: String = "",
    val username: String = "",
    val password: String = "",
    val security: String = "starttls",
    val hourlyLimit: Int = 120,
) {
    init {
        require(port in 1..65535 && hourlyLimit > 0) { "Invalid signup SMTP port or hourly limit" }
        require(security in setOf("starttls", "tls", "plain")) { "Unknown signup SMTP security mode" }
        require(username.isEmpty() == password.isEmpty() && (username.isEmpty() || security != "plain")) {
            "Signup SMTP authentication needs both credentials and TLS"
        }
    }
}
