package org.zooway.control.accounts.login

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.normalizedWeComSubject
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.forbidden
import org.zooway.control.http.unauthorized
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

private const val FEISHU = "https://open.feishu.cn/open-apis"
private const val DING = "https://api.dingtalk.com/v1.0"
private const val WECOM = "https://qyapi.weixin.qq.com/cgi-bin"

/** Corporate subjects match directory sync. Public OAuth services identify the portal user by their numeric ID. */
@Service
internal class VendorOAuthService(private val network: IdentityNetworkClient, private val testOrigin: URI? = null,
                           private val credential: (LoginProvider) -> String = LoginProvider::secret) {
    @Autowired constructor(network: IdentityNetworkClient, credentials: ManagedCredentials) :
        this(network, credential = { it.secret(credentials) })

    fun authorization(provider: LoginProvider, redirect: String, state: String, challenge: String): String {
        val fields = linkedMapOf("redirect_uri" to redirect, "state" to state)
        val config = provider.config
        val url = when (provider.preset) {
            "github", "linuxdo" -> {
                fields["client_id"] = config.requiredText("clientId")
                fields["response_type"] = "code"
                fields["code_challenge_method"] = "S256"
                fields["code_challenge"] = challenge
                if (provider.preset == "github") fields["scope"] = "read:user user:email"
                if (provider.preset == "github") "https://github.com/login/oauth/authorize" else "https://connect.linux.do/oauth2/authorize"
            }
            "feishu" -> {
                fields.putAll(mapOf("client_id" to config.requiredText("appId"), "response_type" to "code",
                    "code_challenge_method" to "S256", "code_challenge" to challenge))
                "https://accounts.feishu.cn/open-apis/authen/v1/authorize"
            }
            "dingtalk" -> {
                fields.putAll(mapOf("client_id" to config.requiredText("appId"), "response_type" to "code", "prompt" to "consent",
                    "scope" to if (config.hasNonNull("corpId")) "openid corpid" else "openid"))
                if (config.hasNonNull("corpId")) fields["corpId"] = config.requiredText("corpId")
                "https://login.dingtalk.com/oauth2/auth"
            }
            "wecom" -> {
                fields.putAll(mapOf("login_type" to "CorpApp", "appid" to config.requiredText("corpId"),
                    "agentid" to config.requiredText("agentId")))
                "https://login.work.weixin.qq.com/wwlogin/sso/login"
            }
            else -> unusable()
        }
        return target(url, fields).toASCIIString()
    }

    fun exchange(provider: LoginProvider, redirect: String, verifier: String, code: String): ExternalPrincipal {
        if (code.isBlank() || code.length > 4096 || code.any(Char::isISOControl)) unauthorized()
        val secret = credential(provider).takeIf(String::isNotBlank) ?: unusable()
        return when (provider.preset) {
            "github", "linuxdo" -> social(provider, secret, redirect, verifier, code)
            "feishu" -> feishu(provider.config, secret, redirect, verifier, code)
            "dingtalk" -> dingTalk(provider.config, secret, code)
            "wecom" -> weCom(provider.config, secret, code)
            else -> unusable()
        }
    }

    fun test(provider: LoginProvider) {
        val secret = credential(provider).takeIf(String::isNotBlank) ?: unusable()
        when (provider.preset) {
            // Both require a real user grant. Validate the configured origins and credential; no fabricated authorization code.
            "github" -> listOf("https://github.com/login/oauth/authorize","https://api.github.com/user").forEach { target(it,emptyMap()) }
            "linuxdo" -> target("https://connect.linux.do/oauth2/token",emptyMap())
            "feishu" -> post("$FEISHU/auth/v3/tenant_access_token/internal",
                mapOf("app_id" to provider.config.requiredText("appId"), "app_secret" to secret))
                .success("code").token("tenant_access_token")
            "dingtalk" -> dingAppToken(provider.config, secret)
            "wecom" -> weComAppToken(provider.config, secret)
            else -> unusable()
        }
    }

    private fun social(provider: LoginProvider, secret: String, redirect: String, verifier: String, code: String): ExternalPrincipal {
        val fields = mutableMapOf("code" to code, "code_verifier" to verifier, "redirect_uri" to redirect)
        val client = provider.config.requiredText("clientId")
        val github = provider.preset == "github"
        val token = if (github) {
            fields["client_id"] = client
            fields["client_secret"] = secret
            network.postForm(target("https://github.com/login/oauth/access_token", emptyMap()), fields)
        } else {
            fields["grant_type"] = "authorization_code"
            network.postForm(target("https://connect.linux.do/oauth2/token", emptyMap()), fields, client to secret, rawBasic=true)
        }
        if (token.text("error") in setOf("bad_verification_code","invalid_grant","access_denied")) unauthorized()
        val headers = mapOf("Authorization" to "Bearer " + token.token("access_token"))
        return if (github) githubUser(headers + ("Accept" to "application/vnd.github+json"))
            else linuxDoUser(headers, provider.config.path("minTrustLevel").asInt(0))
    }

    private fun githubUser(headers: Map<String,String>): ExternalPrincipal {
        val profile = get("https://api.github.com/user", headers=headers)
        val id = profile.subjectId()
        val emails = network.loginArray(target("https://api.github.com/user/emails",mapOf("per_page" to "100")), headers)
        val primary = emails.singleOrNull { it.trueField("verified") && it.trueField("primary") }
        return ExternalPrincipal.fromProviderProfile(id,profile.memberId("login",254),primary?.text("email"),profile.text("name"))
    }

    private fun linuxDoUser(headers: Map<String,String>, minimum: Int): ExternalPrincipal {
        val profile = get("https://connect.linux.do/api/user", headers=headers)
        val active = profile.path("active")
        val silenced = profile.path("silenced")
        val trust = profile.number("trust_level")?.takeIf { it in 0..4 } ?: unusable()
        if (!active.isBoolean || !silenced.isBoolean) unusable()
        if (!active.booleanValue() || silenced.booleanValue()) forbidden(uiText("auth.linuxDoStatus"))
        if (trust < minimum) forbidden(uiText("auth.linuxDoTrust", minimum))
        return ExternalPrincipal.fromProviderProfile(profile.subjectId(),profile.memberId("username",254),null,profile.text("name"))
    }

    private fun feishu(config: JsonNode, secret: String, redirect: String, verifier: String, code: String): ExternalPrincipal {
        val grant = post("$FEISHU/authen/v2/oauth/token", mapOf("grant_type" to "authorization_code",
            "client_id" to config.requiredText("appId"), "client_secret" to secret, "code" to code,
            "redirect_uri" to redirect, "code_verifier" to verifier), rejectedCode = ::feishuGrantDenied)
        if (feishuGrantDenied(grant)) unauthorized()
        val token = grant.success("code").token("access_token")
        val profile = get("$FEISHU/authen/v1/user_info", headers = mapOf("Authorization" to "Bearer $token"))
            .success("code").path("data")
        if (config.hasNonNull("tenantKey") && config.requiredText("tenantKey") != profile.text("tenant_key")) unauthorized()
        val id = profile.memberId("open_id", 256)
        if (!id.startsWith("ou_") || id.length == 3 || id.any(Char::isWhitespace)) unauthorized()
        val principal = ExternalPrincipal.fromProviderProfile(id, id, profile.text("email"), profile.text("name"))
        return if (principal.email.isNotEmpty()) principal
            else ExternalPrincipal.fromProviderProfile(id, id, profile.text("enterprise_email"), principal.displayName)
    }

    private fun dingTalk(config: JsonNode, secret: String, code: String): ExternalPrincipal {
        val grant = post("$DING/oauth2/userAccessToken", mapOf("clientId" to config.requiredText("appId"),
            "clientSecret" to secret, "code" to code, "grantType" to "authorization_code"))
        val userToken = grant.token("accessToken")
        if (config.hasNonNull("corpId") && config.requiredText("corpId") != grant.text("corpId")) unauthorized()
        val me = get("$DING/contact/users/me", headers = mapOf("x-acs-dingtalk-access-token" to userToken))
        val union = me.memberId("unionId", 256)
        val result = post("https://oapi.dingtalk.com/topapi/user/getbyunionid", mapOf("unionid" to union),
            query = mapOf("access_token" to dingAppToken(config, secret)))
        if (result.number("errcode") == 60121L) unauthorized()
        val member = result.success("errcode").path("result")
        if (member.number("contact_type") != 0L && member.text("contact_type") != "0") unauthorized()
        val id = member.memberId("userid", 64)
        return ExternalPrincipal.fromProviderProfile(id, id, me.text("email"), me.text("nick"))
    }

    private fun dingAppToken(config: JsonNode, secret: String): String =
        post("$DING/oauth2/accessToken", mapOf("appKey" to config.requiredText("appId"), "appSecret" to secret)).token("accessToken")

    private fun weCom(config: JsonNode, secret: String, code: String): ExternalPrincipal {
        if (code.toByteArray(UTF_8).size > 512) unauthorized()
        val login = get("$WECOM/auth/getuserinfo", mapOf("access_token" to weComAppToken(config, secret), "code" to code))
        if (login.number("errcode") == 40029L || login.number("errcode") == 42003L) unauthorized()
        val member = login.success("errcode")
        if (member.hasNonNull("openid") || member.hasNonNull("external_userid")) unauthorized()
        val id = normalizedWeComSubject(member.text("userid").orEmpty()) ?: unauthorized()
        return ExternalPrincipal(id, id)
    }

    private fun weComAppToken(config: JsonNode, secret: String): String =
        get("$WECOM/gettoken", mapOf("corpid" to config.requiredText("corpId"), "corpsecret" to secret)).success("errcode").token("access_token")

    private fun get(url: String, query: Map<String,String> = emptyMap(), headers: Map<String,String> = emptyMap()): JsonNode =
        network.loginJson(target(url, query), headers, null)

    private fun post(url: String, body: Map<String,Any>, query: Map<String,String> = emptyMap(),
                     rejectedCode: (JsonNode) -> Boolean = { false }): JsonNode =
        network.loginJson(target(url, query), emptyMap(), body, rejectedCode)

    private fun target(url: String, query: Map<String,String>): URI {
        // Only literals in this adapter select scheme, authority and path; deployment still approves the origin.
        val base = network.endpoints.https(testOrigin?.resolve(URI.create(url).rawPath)?.toASCIIString() ?: url)
        if (query.isEmpty()) return base
        val parameters = query.entries.joinToString("&") { (key, value) ->
            key + "=" + URLEncoder.encode(value, UTF_8).replace("+", "%20")
        }
        return URI.create(base.toASCIIString() + "?" + parameters)
    }
}

private fun JsonNode.text(key: String): String? = get(key)?.takeIf { it.isString }?.stringValue()
private fun JsonNode.requiredText(key: String): String = text(key)?.takeIf(String::isNotBlank) ?: unusable()
private fun JsonNode.memberId(key: String, limit: Int): String = text(key)?.takeIf {
    it.isNotBlank() && it.length <= limit && it.none(Char::isISOControl)
} ?: unauthorized()
private fun JsonNode.token(key: String): String = text(key)?.takeIf {
    it.length in 1..8192 && it.all { c -> c.code in 33..126 }
} ?: unusable()
private fun JsonNode.number(key: String): Long? =
    get(key)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
private fun JsonNode.trueField(key: String) = get(key)?.takeIf { it.isBoolean }?.booleanValue() == true
private fun JsonNode.subjectId(): String = number("id")?.takeIf { it > 0 }?.toString() ?: unauthorized()
private fun JsonNode.success(key: String): JsonNode = takeIf { number(key) == 0L } ?: unusable()
private fun feishuGrantDenied(grant: JsonNode): Boolean = grant.number("code") in setOf(20003L, 20004L, 20008L, 20010L, 20024L, 20049L)
private fun unusable(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
    "Corporate identity provider did not accept the application request. Check its credentials, permissions and trusted addresses.")
