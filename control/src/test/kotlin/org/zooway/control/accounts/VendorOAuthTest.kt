package org.zooway.control.accounts

import com.sun.net.httpserver.HttpExchange
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.VendorHttpsFixture
import org.zooway.control.directory.respond
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.login.VendorOAuthService
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class VendorOAuthTest {
    private val mapper = JsonMapper.shared()
    private lateinit var fixture: VendorHttpsFixture
    private lateinit var oauth: VendorOAuthService
    private val requests = ConcurrentLinkedQueue<Request>()
    private val replies = ConcurrentHashMap<String,Reply>()
    private val callback = "https://customer.example/callback/portal"
    private val code = "qr+code/&=val"
    private val verifier = "v".repeat(43)

    private data class Request(val path: String, val method: String, val query: Map<String,String>,
                               val bearer: String?, val dingToken: String?, val body: JsonNode?)
    private data class Reply(val value: Any, val status: Int)

    @BeforeAll fun start(@TempDir dir: Path) {
        fixture = VendorHttpsFixture(dir, "wecom", CloudDirectoryConfig("unused", "1"), ::serve)
        oauth = VendorOAuthService(fixture.network, fixture.origin) { fixture.secret }
    }

    @AfterAll fun stop() = fixture.close()
    @BeforeEach fun reset() { requests.clear(); replies.clear() }

    private fun serve(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val body = if (exchange.requestMethod == "POST") mapper.readTree(exchange.requestBody) else null
        requests.add(Request(path, exchange.requestMethod, query(exchange.requestURI),
            exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("x-acs-dingtalk-access-token"), body))
        val result = replies[path] ?: Reply(mapOf("error" to "unexpected endpoint"), 404)
        respond(exchange, result.value, result.status)
    }

    private fun query(uri: URI) = uri.rawQuery.orEmpty().split('&').filter(String::isNotEmpty).associate {
        URLDecoder.decode(it.substringBefore('='), UTF_8) to URLDecoder.decode(it.substringAfter('='), UTF_8)
    }

    private fun reply(path: String, value: Any, status: Int = 200) { replies[path] = Reply(value, status) }
    private fun success(vararg fields: Pair<String,Any>) = mapOf("code" to 0) + fields
    private fun ok(vararg fields: Pair<String,Any>) = mapOf("errcode" to 0) + fields
    private fun provider(preset: String, vararg fields: Pair<String,String>): LoginProvider {
        val config = mapper.createObjectNode()
        if (preset == "wecom") config.put("corpId", "ww-corp").put("agentId", "77") else config.put("appId", "application")
        fields.forEach { (key,value) -> config.put(key,value) }
        return LoginProvider(preset,preset,"oauth2",true,true,true,false,"","ZOOWAY_IDP_SECRET_FIXTURE",
            config,Instant.EPOCH,preset)
    }
    private fun login(p: LoginProvider) = oauth.exchange(p,callback,verifier,code)
    private fun refused(status: Int, operation: () -> Unit) {
        val ex = assertThrows(ResponseStatusException::class.java, operation)
        assertEquals(status, ex.statusCode.value())
        assertFalse(listOf(fixture.secret,code,"untrusted-text","private-user-token").any { ex.toString().contains(it) })
        assertNull(ex.cause)
    }

    @Test fun `browser redirects use official authorities and only request the supported identity scope`() {
        val origins = "https://accounts.feishu.cn,https://login.dingtalk.com,https://login.work.weixin.qq.com"
        val network = IdentityNetworkClient(MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", origins))
        try {
            val browser = VendorOAuthService(network)
            fun start(p: LoginProvider) = URI.create(browser.authorization(p,callback,"browser-state","challenge"))
            val shared = mapOf("redirect_uri" to callback,"state" to "browser-state")
            val feishu = start(provider("feishu"))
            assertEquals("https://accounts.feishu.cn/open-apis/authen/v1/authorize",feishu.toString().substringBefore('?'))
            assertEquals(shared + mapOf("client_id" to "application","response_type" to "code",
                "code_challenge_method" to "S256","code_challenge" to "challenge"),query(feishu))
            val ding = start(provider("dingtalk","corpId" to "corp-selected"))
            assertEquals("https://login.dingtalk.com/oauth2/auth",ding.toString().substringBefore('?'))
            val basic = shared + mapOf("client_id" to "application","response_type" to "code","prompt" to "consent")
            assertEquals(basic + mapOf("scope" to "openid corpid","corpId" to "corp-selected"),query(ding))
            assertEquals(basic + ("scope" to "openid"),query(start(provider("dingtalk"))))
            val wecom = start(provider("wecom"))
            assertEquals("https://login.work.weixin.qq.com/wwlogin/sso/login",wecom.toString().substringBefore('?'))
            assertEquals(shared + mapOf("login_type" to "CorpApp","appid" to "ww-corp","agentid" to "77"),query(wecom))
        } finally { network.close() }
    }

    @Test fun `Feishu exchanges the same redirect and verifier for an app open id and checks the tenant`() {
        val p = provider("feishu","tenantKey" to "selected")
        reply(FEISHU_GRANT,success("access_token" to "private-user-token"))
        fun user(email: Any, tenant: String = "selected", id: String = "ou_member") {
            reply(FEISHU_ME,success("data" to mapOf("open_id" to id,"user_id" to "different","union_id" to "another",
                "name" to "Member", "tenant_key" to tenant,"email" to email,"enterprise_email" to "Office@EXAMPLE.COM")))
        }
        for (primary in listOf("", "N/A", "invalid space@example.com", 123)) {
            user(primary)
            assertEquals(ExternalPrincipal("ou_member","ou_member","office@example.com","Member"),login(p))
        }
        val grant = requests.first()
        assertEquals("POST",grant.method)
        assertEquals(FEISHU_GRANT,grant.path)
        assertEquals(mapper.valueToTree(mapOf("client_id" to "application","client_secret" to fixture.secret,
            "grant_type" to "authorization_code","code" to code,"code_verifier" to verifier,"redirect_uri" to callback)),grant.body)
        val me = requests.elementAt(1)
        assertEquals(FEISHU_ME,me.path)
        assertEquals("GET",me.method)
        assertEquals("Bearer private-user-token",me.bearer)
        assertTrue(me.query.isEmpty())
        user("personal@example.com")
        assertEquals("personal@example.com",login(p).email)
        user("", "other")
        refused(401) { login(p) }
        user("", id = "unrelated")
        refused(401) { login(p) }
        reply(FEISHU_GRANT,mapOf("code" to 20049,"error_description" to "untrusted-text"),400)
        refused(401) { login(p) }
        reply(FEISHU_GRANT,mapOf("code" to 20002,"error_description" to "untrusted-text"),400)
        refused(503) { login(p) }
    }

    @Test fun `DingTalk resolves a union id with a distinct app token and accepts only an internal employee`() {
        val p = provider("dingtalk","corpId" to "our-corp")
        reply(DING_GRANT,mapOf("accessToken" to "private-user-token","corpId" to "our-corp"))
        reply(DING_ME,mapOf("unionId" to "union","openId" to "personal","nick" to "Member"))
        reply(DING_APP,mapOf("accessToken" to "A+&=app"))
        for (internal in listOf(0,"0")) {
            reply(DING_MEMBER,ok("result" to mapOf("contact_type" to internal,"userid" to "CaseSensitive")))
            assertEquals(ExternalPrincipal("CaseSensitive","CaseSensitive","","Member"),login(p))
        }
        assertEquals(listOf(DING_GRANT,DING_ME,DING_APP,DING_MEMBER), requests.take(4).map { it.path })
        assertEquals(mapper.valueToTree(mapOf("clientId" to "application","clientSecret" to fixture.secret,
            "code" to code,"grantType" to "authorization_code")),requests.first().body)
        val me = requests.elementAt(1)
        assertEquals("private-user-token",me.dingToken)
        assertNull(me.bearer)
        val app = requests.elementAt(2)
        assertEquals(mapper.valueToTree(mapOf("appKey" to "application","appSecret" to fixture.secret)),app.body)
        val member = requests.elementAt(3)
        assertEquals(mapOf("access_token" to "A+&=app"),member.query)
        assertEquals(mapper.valueToTree(mapOf("unionid" to "union")),member.body)
        for (type in listOf(1,2,"1",false)) {
            reply(DING_MEMBER,ok("result" to mapOf("contact_type" to type,"userid" to "CaseSensitive")))
            refused(401) { login(p) }
        }
        reply(DING_MEMBER,ok("result" to mapOf("userid" to "no-type")))
        refused(401) { login(p) }
        reply(DING_MEMBER,mapOf("errcode" to 60121,"errmsg" to "untrusted-text"))
        refused(401) { login(p) }
        for (grant in listOf(mapOf("accessToken" to "ok","corpId" to "other"), mapOf("accessToken" to "ok"))) {
            requests.clear()
            reply(DING_GRANT,grant)
            refused(401) { login(p) }
            assertEquals(listOf(DING_GRANT),requests.map { it.path })
        }
    }

    @Test fun `WeCom uses its app token and lowercase enterprise member field and refuses external identities`() {
        val p = provider("wecom")
        reply(WECOM_APP,ok("access_token" to "A+&=app"))
        reply(WECOM_ME,ok("userid" to "M.User_1@corp","user_doc_ticket" to "unused"))
        assertEquals(ExternalPrincipal("m.user_1@corp","m.user_1@corp"),login(p))
        assertEquals(mapOf("corpid" to "ww-corp","corpsecret" to fixture.secret),requests.first().query)
        assertEquals(mapOf("access_token" to "A+&=app", "code" to code),requests.last().query)
        for (invalid in listOf(ok("openid" to "external"),ok("external_userid" to "external"),ok("UserId" to "legacy"),
            ok("userid" to "a".repeat(65)), ok("userid" to 123), ok("userid" to "u","openid" to "external"))) {
            reply(WECOM_ME,invalid)
            refused(401) { login(p) }
        }
        reply(WECOM_ME,mapOf("errcode" to 40029,"errmsg" to "untrusted-text"))
        refused(401) { login(p) }
        reply(WECOM_ME,mapOf("errcode" to 50001,"errmsg" to "untrusted-text"))
        refused(503) { login(p) }
        requests.clear()
        refused(401) { oauth.exchange(p, callback, verifier, "界".repeat(171)) }
        assertTrue(requests.isEmpty())
    }

    @Test fun `management checks application credentials only and QR callbacks retain the smaller login response limit`() {
        reply(FEISHU_APP,success("tenant_access_token" to "tenant"))
        reply(DING_APP,mapOf("accessToken" to "corporate"))
        reply(WECOM_APP,ok("access_token" to "corporate"))
        for (preset in listOf("feishu","dingtalk","wecom")) oauth.test(provider(preset))
        assertEquals(listOf(FEISHU_APP,DING_APP,WECOM_APP),requests.map { it.path })
        assertEquals(mapper.valueToTree(mapOf("app_id" to "application","app_secret" to fixture.secret)),requests.first().body)
        reply(FEISHU_APP,success("access_token" to "wrong credential type"))
        refused(503) { oauth.test(provider("feishu")) }
        reply(WECOM_ME,ok("userid" to "alice","padding" to "a".repeat(256 * 1024)))
        refused(503) { login(provider("wecom")) }
    }

    companion object {
        private const val FEISHU_APP = "/open-apis/auth/v3/tenant_access_token/internal"
        private const val FEISHU_GRANT = "/open-apis/authen/v2/oauth/token"
        private const val FEISHU_ME = "/open-apis/authen/v1/user_info"
        private const val DING_GRANT = "/v1.0/oauth2/userAccessToken"
        private const val DING_APP = "/v1.0/oauth2/accessToken"
        private const val DING_ME = "/v1.0/contact/users/me"
        private const val DING_MEMBER = "/topapi/user/getbyunionid"
        private const val WECOM_APP = "/cgi-bin/gettoken"
        private const val WECOM_ME = "/cgi-bin/auth/getuserinfo"
    }
}
