package org.zooway.control.accounts

import com.unboundid.ldap.sdk.Attribute
import com.unboundid.ldap.sdk.Entry
import com.unboundid.ldap.sdk.Modification
import com.unboundid.ldap.sdk.ModificationType
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.LoginProvider
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import javax.net.ssl.SSLContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class LdapLoginTest {
    private val bindPassword = UUID.randomUUID().toString()
    private val userPassword = UUID.randomUUID().toString()
    private lateinit var ldap: LdapsFixture
    private lateinit var network: IdentityNetworkClient
    private lateinit var login: LdapLoginClient

    @BeforeAll fun start(@TempDir dir: Path) {
        ldap = LdapsFixture(dir, bindPassword, userPassword)
        val ip = ldap.url.replace("localhost", "127.0.0.1")
        network = IdentityNetworkClient(MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", "${ldap.url},$ip")
            .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES", "127.0.0.1,::1"))
        login = LdapLoginClient(network.endpoints, ldap.clientTls.socketFactory) { bindPassword }
    }

    @AfterAll fun stop() {
        if (::network.isInitialized) network.close()
        if (::ldap.isInitialized) ldap.close()
    }

    private fun provider(vararg fields: Pair<String, String>): LoginProvider {
        val config = JsonMapper.shared().createObjectNode().put("url", ldap.url).put("baseDn", LdapsFixture.BASE)
            .put("bindDn", LdapsFixture.BIND_DN)
        fields.forEach { (name, value) -> config.put(name, value) }
        return LoginProvider("corp", "Directory", "ldap", true, true, true, false, "", "", config, Instant.EPOCH)
    }

    private fun refused(code: Int, action: () -> Unit) {
        val failure = assertThrows(ResponseStatusException::class.java, action)
        assertEquals(code, failure.statusCode.value())
        if (code == 401) assertEquals("企业账号或密码不正确，请核对后重试。", failure.reason)
    }

    @Test fun `literal special characters bind one user and account rename preserves the same immutable subject`() {
        val literal = "staff (east)*\\ops"
        val id = UUID.randomUUID().toString()
        ldap.user("special", literal, userPassword, id.uppercase())
        login.test(provider())
        val before = login.authenticate(provider(), literal, userPassword)
        assertEquals(ExternalPrincipal(id, literal, "staff@example.test", "Directory staff"), before)
        refused(401) { login.authenticate(provider(), "staff*", userPassword) }
        ldap.directory.modifyDN("cn=special,${LdapsFixture.BASE}", "cn=renamed", true)
        ldap.directory.modify("cn=renamed,${LdapsFixture.BASE}", Modification(ModificationType.REPLACE, "uid", "renamed-login"))
        assertEquals(id, login.authenticate(provider(), "renamed-login", userPassword).subject)
    }

    @Test fun `empty credentials unknown and ambiguous names never establish a user login`() {
        val before = ldap.binds.get()
        refused(401) { login.authenticate(provider(), LdapsFixture.USER, "") }
        refused(401) { login.authenticate(provider(), "", userPassword) }
        refused(503) { LdapLoginClient(network.endpoints, ldap.clientTls.socketFactory) { "" }.test(provider()) }
        refused(400) { login.test(provider("bindDn" to " ")) }
        assertEquals(before, ldap.binds.get())
        refused(401) { login.authenticate(provider(), "not-in-directory", userPassword) }
        refused(401) { login.authenticate(provider(), LdapsFixture.USER, "wrong") }
        refused(503) { LdapLoginClient(network.endpoints, ldap.clientTls.socketFactory) { "wrong" }.test(provider()) }
        ldap.user("same1", "ambiguous", userPassword)
        ldap.user("same2", "ambiguous", userPassword)
        ldap.user("same3", "ambiguous", userPassword)
        val searched = ldap.binds.get()
        refused(401) { login.authenticate(provider(), "ambiguous", userPassword) }
        assertEquals(searched + 1, ldap.binds.get())
    }

    @Test fun `trusted certificate chain and matched configured hostname are required before sending a bind`() {
        login.test(provider())
        val before = ldap.binds.get()
        refused(503) { LdapLoginClient(network.endpoints, SSLContext.getDefault().socketFactory) { bindPassword }.test(provider()) }
        assertEquals(before, ldap.binds.get())
        refused(503) { login.test(provider("url" to ldap.url.replace("localhost", "127.0.0.1"))) }
        assertEquals(before, ldap.binds.get())
        refused(400) { login.test(provider("url" to ldap.url.replace("ldaps:", "ldap:"))) }
        assertEquals(before, ldap.binds.get())
    }

    @Test fun `login name length is bounded before bind and optional profiles cannot reject a valid directory user`() {
        val name = "u".repeat(254)
        val subject = UUID.randomUUID().toString()
        ldap.user("profile", name, userPassword, subject)
        val before = ldap.binds.get()
        refused(401) { login.authenticate(provider(), name + "x", userPassword) }
        refused(401) { login.authenticate(provider(), name + "xy", userPassword) }
        assertEquals(before, ldap.binds.get())
        for ((mail, display) in listOf("a@@b" to "x".repeat(121), "a".repeat(254) + "@b" to "bad\nname",
                "N/A" to "", "user name@example.test" to "")) {
            ldap.directory.modify("cn=profile,${LdapsFixture.BASE}", Modification(ModificationType.REPLACE, "mail", mail),
                Modification(ModificationType.REPLACE, "displayName", display))
            assertEquals(ExternalPrincipal(subject, name), login.authenticate(provider(), name, userPassword))
        }
    }

    @Test fun `a searchable subtree still requires visibility of its base object for the management test`() {
        val base = LdapsFixture.HIDDEN_BASE
        ldap.directory.add(Entry(base, Attribute("objectClass", "top", "organizationalUnit"), Attribute("ou", "hidden")))
        try {
            ldap.user("visible", "visible", userPassword, parent = base)
            val source = provider("baseDn" to base)
            assertEquals("visible", login.authenticate(source, "visible", userPassword).username)
            refused(503) { login.test(source) }
        } finally { ldap.directory.deleteSubtree(base) }
    }

    @Test fun `management tests the login subtree and rejects referrals without connecting to their target`() {
        val base = "ou=people,${LdapsFixture.BASE}"
        ldap.directory.add(Entry(base, Attribute("objectClass", "top", "organizationalUnit"), Attribute("ou", "people")))
        try {
            repeat(4) { ldap.user("p$it", "person$it", userPassword, parent = base) }
            val source = provider("baseDn" to base)
            login.test(source)
            assertEquals("person0", login.authenticate(source, "person0", userPassword).username)
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { target ->
                target.soTimeout = 250
                ldap.directory.add(Entry("ou=other,$base", Attribute("objectClass", "top", "referral"),
                    Attribute("ou", "other"), Attribute("ref", "ldaps://localhost:${target.localPort}/$base")))
                for (affected in listOf(source, provider("baseDn" to "ou=other,$base"))) {
                    val error = assertThrows(ResponseStatusException::class.java) { login.test(affected) }
                    assertEquals(503, error.statusCode.value())
                    assertTrue(listOf("referral", "636", "3269").all { it in error.reason.orEmpty() })
                }
                refused(503) { login.authenticate(source, "person0", userPassword) }
                assertThrows(SocketTimeoutException::class.java) { target.accept().close() }
            }
        } finally { ldap.directory.deleteSubtree(base) }
    }

    @Test fun `AD binary objectGUID and OpenLDAP entryUUID alone can bind identities`() {
        val dn = "cn=user,${LdapsFixture.BASE}"
        val guid = HexFormat.of().parseHex("33221100554477668899aabbccddeeff")
        ldap.directory.modify(dn, Modification(ModificationType.REPLACE, "objectGUID", guid))
        for ((attribute, username) in mapOf("sAMAccountName" to LdapsFixture.USER, "userPrincipalName" to "${LdapsFixture.USER}@example.test")) {
            val principal = login.authenticate(provider("loginAttribute" to attribute, "subjectAttribute" to "objectGUID"), username, userPassword)
            assertEquals("00112233-4455-6677-8899-aabbccddeeff", principal.subject)
        }
        ldap.user("incomplete", "no-subject", userPassword, null)
        refused(503) { login.authenticate(provider(), "no-subject", userPassword) }
        ldap.directory.modify("cn=incomplete,${LdapsFixture.BASE}", Modification(ModificationType.REPLACE, "entryUUID", "1-2-3-4-5"))
        refused(503) { login.authenticate(provider(), "no-subject", userPassword) }
        refused(400) { login.test(provider("subjectAttribute" to "mail")) }
    }

    @Test fun `a reassigned DN between the service search and user bind cannot authenticate the former identity`() {
        ldap.user("race", "reassigned", userPassword)
        val dn = "cn=race,${LdapsFixture.BASE}"
        ldap.beforeRaceBind.set { ldap.directory.modify(dn, Modification(ModificationType.REPLACE, "entryUUID", UUID.randomUUID().toString())) }
        refused(401) { login.authenticate(provider(), "reassigned", userPassword) }
        assertNull(ldap.beforeRaceBind.get())
    }
}
