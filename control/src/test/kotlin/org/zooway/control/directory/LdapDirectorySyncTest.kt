package org.zooway.control.directory

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchResult
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor
import com.unboundid.ldap.sdk.Attribute
import com.unboundid.ldap.sdk.Control
import com.unboundid.ldap.sdk.Entry
import com.unboundid.ldap.sdk.LDAPResult
import com.unboundid.ldap.sdk.Modification
import com.unboundid.ldap.sdk.ModificationType
import com.unboundid.ldap.sdk.ResultCode
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl
import org.zooway.control.accounts.LdapsFixture
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.ldapGuid
import org.zooway.control.directory.connector.LdapDirectoryClient
import org.zooway.control.directory.connector.validateLdapSyncConfig
import org.zooway.control.directory.sync.LdapDirectoryService
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
internal class LdapDirectorySyncTest {
    private val json = JsonMapper.shared()
    private val bindPassword = UUID.randomUUID().toString()
    private val userPassword = UUID.randomUUID().toString()
    private val base = "ou=sync,${LdapsFixture.BASE}"
    private val rootId = UUID.randomUUID()
    private val faults = DirectoryVisibility()
    private lateinit var fixture: LdapsFixture
    private lateinit var network: IdentityNetworkClient
    private lateinit var provider: LoginProvider
    private lateinit var reader: LdapDirectoryService

    private class DirectoryVisibility : InMemoryOperationInterceptor() {
        @Volatile var hidden = ""
        @Volatile var hideAll = false
        @Volatile var respond: ((InMemoryInterceptedSearchResult, Int) -> Unit)? = null
        val pages = AtomicInteger()
        override fun processSearchEntry(entry: InMemoryInterceptedSearchEntry) {
            if (hideAll || entry.searchEntry.dn.equals(hidden, ignoreCase = true)) entry.setSearchEntry(null)
        }
        override fun processSearchResult(result: InMemoryInterceptedSearchResult) {
            val control = result.request.getControl(SimplePagedResultsControl.PAGED_RESULTS_OID) ?: return
            check(control.isCritical)
            val page = pages.incrementAndGet()
            respond?.invoke(result, page)
        }
    }

    @BeforeAll fun open(@TempDir dir: Path) {
        fixture = LdapsFixture(dir, bindPassword, userPassword, interceptor = faults)
        network = IdentityNetworkClient(MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", fixture.url)
            .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES", "127.0.0.1,::1"))
        val login = LdapLoginClient(network.endpoints, fixture.clientTls.socketFactory) { bindPassword }
        reader = LdapDirectoryService(login, LdapDirectoryClient()) { provider }
    }

    @BeforeEach fun populate() {
        provider = LoginProvider("corp", "Staff", "ldap", true, true, false, false, "", "",
            json.createObjectNode().put("url", fixture.url).put("bindDn", LdapsFixture.BIND_DN).put("baseDn", base), Instant.EPOCH)
        department("sync", LdapsFixture.BASE, rootId)
        faults.respond = null
        faults.hidden = ""
        faults.hideAll = false
        faults.pages.set(0)
    }

    @AfterEach fun clear() { fixture.directory.deleteSubtree(base) }
    @AfterAll fun close() { network.close(); fixture.close() }

    private fun source(page: Int = 2, mapped: List<UUID>? = null): DirectorySource {
        val config = json.createObjectNode().put("pageSize", page)
        if (mapped != null) config.putArray("mappedDepartmentIds").also { list -> mapped.forEach { list.add(it.toString()) } }
        return DirectorySource("staff", "ldap", "corp", true, true, 1L, "", config, BigDecimal("0.3"), 5)
    }

    private fun department(name: String, parent: String, id: UUID = UUID.randomUUID()): String {
        val dn = "ou=$name,$parent"
        fixture.directory.add(Entry(dn, Attribute("objectClass", "top", "organizationalUnit"), Attribute("ou", name),
            Attribute("entryUUID", id.toString()), Attribute("objectGUID", ldapGuid(id))))
        return dn
    }

    private fun failed(action: () -> Unit): ResponseStatusException =
        assertThrows(ResponseStatusException::class.java, action).also { assertEquals(503, it.statusCode.value()) }

    @Test fun `pages through terminal cookie and only maps the selected OUs keeping the actual personnel scope`() {
        val skipped = UUID.randomUUID()
        val selected = UUID.randomUUID()
        val middle = department("unmapped", base, skipped)
        val leaf = department("mapped", middle, selected)
        fixture.user("one", "one", userPassword, parent = leaf)
        fixture.user("two", "two", userPassword, parent = middle)
        var completed = 0
        val all = reader.read(source(2, listOf(rootId, selected))) { completed++ }
        assertEquals(3, completed)
        assertEquals(3, faults.pages.get())
        assertEquals(setOf(rootId.toString(), selected.toString()), all.groups.map { it.externalId }.toSet())
        assertEquals(rootId.toString(), all.groups.single { it.name == "mapped" }.parentId)
        val users = all.users.associateBy { it.username }
        assertEquals(setOf(selected.toString()), users.getValue("one").groups)
        assertEquals(skipped.toString(), users.getValue("two").scope)
        assertTrue(users.getValue("two").groups.isEmpty())
        assertTrue(skipped.toString() in all.scopes)
        assertTrue(reader.read(source(500, emptyList())).let { it.users.size == 2 && it.groups.isEmpty() && it.users.all { u -> u.groups.isEmpty() } })
    }

    @Test fun `sources sharing a login provider can manage disjoint subtrees including employees without billing teams`() {
        val east = department("east",base)
        val west = department("west",base)
        fixture.user("east-user","east-user",userPassword,parent=east)
        fixture.user("west-user","west-user",userPassword,parent=west)
        fun scoped(dn: String) = source().copy(config=json.createObjectNode().put("baseDn",dn).apply { putArray("mappedDepartmentIds") })
        val snapshot = reader.read(scoped(east))
        assertEquals(listOf("east-user"),snapshot.users.map { it.username })
        assertTrue(snapshot.groups.isEmpty() && snapshot.users.single().groups.isEmpty())
        assertEquals(listOf("west-user"),reader.read(scoped(west)).users.map { it.username })
        val pages = faults.pages.get()
        assertEquals(400,assertThrows(ResponseStatusException::class.java) { reader.read(scoped(LdapsFixture.BASE)) }.statusCode.value())
        assertEquals(pages,faults.pages.get())
    }

    @Test fun `LDAP deletion and a silent ACL omission give the same absence without manufacturing a departure`() {
        val uid = UUID.randomUUID().toString()
        fixture.user("visible", "visible", userPassword, parent = base)
        fixture.user("former", "former", userPassword, uid, base)
        assertEquals(uid, reader.read(source()).users.single { it.username == "former" }.subject)
        val former = "cn=former,$base"
        faults.hidden = former
        val hidden = reader.read(source(500))
        assertEquals(listOf("visible"), hidden.users.map { it.username })
        assertTrue(hidden.users.single().active)
        faults.hidden = ""
        fixture.directory.delete(former)
        assertEquals(hidden, reader.read(source(500)))
    }

    @Test fun `invisible ancestors fail the read and a complete read reports absent explicit mappings for the source ownership check`() {
        val id = UUID.randomUUID()
        val ou = department("secret", base, id)
        fixture.user("child", "child", userPassword, parent = ou)
        faults.hidden = ou
        failed { reader.read(source(500)) }
        fixture.directory.delete("cn=child,$ou")
        val snapshot = reader.read(source(500, listOf(id)))
        assertEquals(setOf(id.toString()),snapshot.unreadMappedDepartments)
        faults.hidden = base
        failed { reader.read(source(500)) }
    }

    @Test fun `missing control and server error on a later page and lease loss expose no partial snapshot`() {
        repeat(4) { fixture.user("u$it", "u$it", userPassword, parent = base) }
        for (code in listOf(ResultCode.SUCCESS, ResultCode.INSUFFICIENT_ACCESS_RIGHTS)) {
            faults.pages.set(0)
            faults.respond = { search, page -> if (page == 2) search.result = LDAPResult(search.messageID, code) }
            var accepted = 0
            failed { reader.read(source(2)) { accepted++ } }
            assertEquals(1, accepted)
            assertEquals(2, faults.pages.get())
        }
        faults.respond = null
        faults.pages.set(0)
        assertThrows(IllegalStateException::class.java) { reader.read(source(2)) { error("lease no longer held") } }
        assertEquals(1, faults.pages.get())
    }

    @Test fun `a duplicate stable ID and a search result reference each fail to publish a snapshot`() {
        val id = UUID.randomUUID().toString()
        fixture.user("x", "x", userPassword, id, base)
        fixture.user("y", "y", userPassword, id, base)
        failed { reader.read(source(1)) }
        fixture.directory.delete("cn=y,$base")
        fixture.directory.add(Entry("ou=remote,$base", Attribute("objectClass", "top", "referral"),
            Attribute("ou", "remote"), Attribute("ref", fixture.url + "/" + LdapsFixture.BASE)))
        failed { reader.read(source(2)) }
    }

    @Test fun `a server replaying an earlier continuation or an empty nonterminal page is rejected`() {
        repeat(4) { fixture.user("u$it", "u$it", userPassword, parent = base) }
        var first: Control? = null
        faults.respond = { search, page ->
            if (page == 1) first = search.result.getResponseControl(SimplePagedResultsControl.PAGED_RESULTS_OID)
            if (page == 2) search.result = LDAPResult(search.messageID, ResultCode.SUCCESS, null, null,
                emptyArray<String>(), arrayOf(requireNotNull(first)))
        }
        var accepted = 0
        failed { reader.read(source(1)) { accepted++ } }
        assertEquals(2, accepted)
        assertEquals(3, faults.pages.get())
        faults.respond = null
        faults.pages.set(0)
        failed { reader.read(source(1)) { faults.hideAll = true } }
        assertEquals(2, faults.pages.get())
    }

    @Test fun `AD uses objectGUID and only the explicit disabled bit while a hidden control attribute fails the run`() {
        provider = provider.copy(config = provider.config.deepCopy().let { copy ->
            (copy as tools.jackson.databind.node.ObjectNode).put("subjectAttribute", "objectGUID").put("loginAttribute", "sAMAccountName")
        })
        val active = UUID.randomUUID()
        val disabled = UUID.randomUUID()
        for ((name, id, flags) in listOf(Triple("active", active, "66048"), Triple("disabled", disabled, "514"))) {
            fixture.directory.add(Entry("cn=$name,$base", Attribute("objectClass", "top", "person", "user"),
                Attribute("cn", name), Attribute("sAMAccountName", name), Attribute("objectGUID", ldapGuid(id)),
                Attribute("userAccountControl", flags)))
        }
        fixture.directory.add(Entry("cn=desktop,$base", Attribute("objectClass", "top", "person", "user", "computer"),
            Attribute("cn", "desktop"), Attribute("sAMAccountName", "desktop")))
        val users = reader.read(source(1)).users.associate { it.subject to it.active }
        assertEquals(mapOf(active.toString() to true, disabled.toString() to false), users)
        fixture.directory.modify("cn=disabled,$base", Modification(ModificationType.DELETE, "userAccountControl"))
        failed { reader.read(source()) }
    }

    @Test fun `invalid selection and page size fail before bind and provider version must match`() {
        val binds = fixture.binds.get()
        val wrong = json.createObjectNode().put("pageSize", 0)
        val invalid = listOf(wrong, json.createObjectNode().put("pageSize", "2"), json.createObjectNode().put("url", fixture.url),
            json.createObjectNode().put("mappedDepartmentIds", "unknown"), source(mapped = listOf(rootId, rootId)).config)
        assertNull(validateLdapSyncConfig(json.createObjectNode().put("mappedDepartmentIds", "all")).mappedDepartmentIds)
        for (config in invalid) {
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { reader.read(source().copy(config = config)) }.statusCode.value())
        }
        failed { reader.read(source().copy(providerVersion = Instant.now())) }
        provider = provider.copy(enabled = false)
        failed { reader.read(source()) }
        assertEquals(binds, fixture.binds.get())
    }
}
