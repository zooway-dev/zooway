package org.zooway.control.registration

import org.zooway.control.audit.AuditAttempt
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import javax.net.ssl.SSLException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class TestMailService(settings: SignupMailSettings, private val mail: SignupMailClient, private val quota: TestMailQuery) {
    private val missing = buildList {
        if (settings.host.isBlank()) add("CONTROL_SIGNUP_SMTP_HOST")
        if (settings.from.isBlank()) add("CONTROL_SIGNUP_SMTP_FROM")
    }
    private val limit = minOf(10, settings.hourlyLimit)

    fun status(): Map<String, Any> = mapOf("configured" to missing.isEmpty(), "missing" to missing, "hourlyLimit" to limit)

    fun send(actor: UUID, attempt: AuditAttempt, email: String): Map<String, Any> {
        if (missing.isNotEmpty()) throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "TEST_MAIL_UNCONFIGURED",
            "email", "邮件服务未配置，请部署人员补齐 ${missing.joinToString("、")} 后重启 Control。")
        val address = try {
            signupMailbox(email)
        } catch (_: ControlProblem) {
            throw ControlProblem(HttpStatus.BAD_REQUEST, "TEST_MAIL_ADDRESS", "email", "请输入一个有效的收件邮箱。")
        }
        if (!quota.allowed(actor, attempt, limit)) throw ControlProblem(HttpStatus.TOO_MANY_REQUESTS,
            "TEST_MAIL_LIMIT", "email", "测试邮件发送过于频繁。每位管理员每分钟 1 封，全站每小时最多 ${limit} 封。")
        try {
            mail.sendMessage(address, "网关邮件服务测试", "这是一封由管理员发送的测试邮件。收到此邮件说明发信链路正常，无需回复。")
        } catch (failure: Exception) {
            // Never return or log the SMTP reply, transport exception, address or authentication data.
            val reason = when (failure) {
                is UnknownHostException -> "无法解析 SMTP 服务器地址，请核对主机名和 DNS。"
                is ConnectException -> "无法连接 SMTP 服务器，请核对主机名、端口与网络放行设置。"
                is SSLException -> "SMTP 加密连接失败，请核对 TLS 模式、证书与端口。"
                is SocketTimeoutException -> "等待 SMTP 服务器超时，投递结果未知，请先检查收件箱。"
                else -> "SMTP 发送失败，请部署人员核对加密方式、账号授权、发件人与收件地址。"
            }
            throw ControlProblem(HttpStatus.BAD_GATEWAY, "TEST_MAIL_FAILED", "email", reason)
        }
        return mapOf("sent" to true, "message" to "SMTP 服务器已接收测试邮件，请检查收件箱和垃圾邮件。")
    }
}
