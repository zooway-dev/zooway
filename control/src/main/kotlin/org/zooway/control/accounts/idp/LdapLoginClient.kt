package org.zooway.control.accounts.idp

import org.zooway.common.i18n.uiText
import com.unboundid.ldap.sdk.*
import com.unboundid.util.ssl.SSLSocketVerifier
import org.zooway.common.id.UuidV7
import org.zooway.control.http.badInput
import org.zooway.control.http.unauthorized
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.apache.hc.client5.http.ssl.HttpsSupport
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal data class LdapDirectory(val uri: URI, val bindDn: DN, val base: DN, val login: String, val subject: String)

// UnboundID's hostname verifier accepts numeric loopback addresses regardless of the certificate's names.
// This SDK hook runs after TLS chain validation and before connect returns to the service bind.
private val ldapTlsIdentity = object : SSLSocketVerifier() {
    private val names = HttpsSupport.getDefaultHostnameVerifier()
    override fun verifySSLSocket(host: String, port: Int, sslSocket: SSLSocket) {
        if (!names.verify(host, sslSocket.session)) throw LDAPException(ResultCode.CONNECT_ERROR, "The LDAP TLS peer name does not match.")
    }
}

internal fun ldapDirectory(config: JsonNode, endpoints: IdentityEndpoints): LdapDirectory {
    fun value(name: String, default: String = ""): String {
        val node = config[name]?.takeUnless { it.isNull } ?: return default
        if (!node.isString) badInput("LDAP provider settings must be strings.")
        return node.asString()
    }
    fun dn(name: String): DN {
        val raw = value(name)
        if (raw.isBlank() || raw.length > 1024 || raw.any(Char::isISOControl)) badInput("Configure a non-empty LDAP DN.")
        return try { DN(raw) } catch (_: LDAPException) { badInput("Invalid LDAP DN.") }
    }
    val uri = endpoints.ldaps(value("url"))
    if (uri.rawPath !in setOf("", "/") || uri.rawQuery != null) badInput("Configure the LDAP base DN separately from its origin.")
    val login = value("loginAttribute", "uid")
    val subject = value("subjectAttribute", "entryUUID")
    if (login !in setOf("uid", "sAMAccountName", "userPrincipalName") || subject !in setOf("entryUUID", "objectGUID"))
        badInput("Unsupported LDAP identity attribute.")
    return LdapDirectory(uri, dn("bindDn"), dn("baseDn"), login, subject)
}

@Component
internal class LdapLoginClient(
    private val endpoints: IdentityEndpoints,
    private val tls: SSLSocketFactory,
    private val secret: (LoginProvider) -> String
) {
    @Autowired constructor(endpoints: IdentityEndpoints) : this(endpoints, SSLContext.getDefault().socketFactory, LoginProvider::secret)

    fun authenticate(provider: LoginProvider, username: String, password: String): ExternalPrincipal {
        if (password.isEmpty() || !validLoginName(username)) invalidCredentials()
        return withService(provider) { it.authenticate(username, password) }
    }

    fun test(provider: LoginProvider) {
        withService(provider) { session ->
            val directory = session.directory
            val base = SearchRequest(directory.base, SearchScope.BASE, DereferencePolicy.NEVER, 1, 3, false,
                Filter.createPresenceFilter("objectClass"), SearchRequest.NO_ATTRIBUTES)
            if (session.search(base).entryCount != 1) unavailable()
            // A fresh login value exercises the same subtree and naming contexts without listing the directory's users.
            val login = Filter.createEqualityFilter(directory.login, UuidV7.create().toString())
            session.search(SearchRequest(directory.base, SearchScope.SUB, DereferencePolicy.NEVER, 1, 3, false,
                login, SearchRequest.NO_ATTRIBUTES))
        }
    }

    fun <T> withService(provider: LoginProvider, action: (LdapSession) -> T): T {
        try {
            val directory = ldapDirectory(provider.config, endpoints)
            val password = secret(provider).takeIf { it.isNotBlank() } ?: unavailable()
            return connect(directory.uri).use { connection ->
                connection.bind(directory.bindDn.toString(), password)
                action(LdapSession(connection, directory))
            }
        } catch (_: LDAPException) {
            // LDAP exceptions can contain server addresses, DNs or credential diagnostics. Public callers get one bounded failure.
            unavailable()
        } catch (_: UnknownHostException) {
            unavailable()
        }
    }

    private fun connect(uri: URI): LDAPConnection {
        val options = LDAPConnectionOptions().apply {
            setSSLSocketVerifier(ldapTlsIdentity)
            setFollowReferrals(false)
            setBindWithDNRequiresPassword(true)
            setResponseTimeoutMillis(3000)
            setMaxMessageSize(256 * 1024)
        }
        val addresses = addresses(uri)
        val port = uri.port.takeIf { it != -1 } ?: 636
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        for (address in addresses) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())
            if (remaining < 1) break
            val connection = LDAPConnection(tls, options)
            try {
                connection.connect(uri.host.removeSurrounding("[", "]"), address, port, remaining.toInt())
                return connection
            } catch (_: LDAPException) { connection.close() }
        }
        unavailable()
    }

    fun addresses(uri: URI): List<InetAddress> {
        val host = endpoints.ldaps(uri.toASCIIString()).host.removeSurrounding("[", "]")
        return endpoints.checkedAddresses(InetAddress.getAllByName(host))
    }
}

/** Valid only while the service bind is open. Neither the socket nor its credentials escape the caller's scope. */
internal class LdapSession(private val connection: LDAPConnection, val directory: LdapDirectory) {
    fun authenticate(username: String, password: String): ExternalPrincipal {
        // The SDK encodes the assertion as a literal LDAP equality value, including RFC 4515 metacharacters.
        val request = SearchRequest(directory.base, SearchScope.SUB, DereferencePolicy.NEVER, 2, 3, false,
            Filter.createEqualityFilter(directory.login, username), directory.subject, directory.login, "mail", "displayName")
        val entry = uniqueUser(request)
        try {
            connection.bind(entry.dn, password)
        } catch (e: LDAPException) {
            if (e.resultCode == ResultCode.INVALID_CREDENTIALS || e.resultCode == ResultCode.INAPPROPRIATE_AUTHENTICATION) invalidCredentials()
            throw e
        }
        // A DN may be renamed or reassigned between search and bind. Require the same immutable ID after authentication.
        val subject = stableSubject(entry, directory.subject)
        val bound = connection.getEntry(entry.dn, directory.subject) ?: invalidCredentials()
        if (subject != stableSubject(bound, directory.subject)) invalidCredentials()
        val account = entry.getAttributeValue(directory.login)?.takeIf(::validLoginName) ?: invalidCredentials()
        return ExternalPrincipal.fromProviderProfile(subject, account, entry.getAttributeValue("mail"), entry.getAttributeValue("displayName"))
    }

    fun search(request: SearchRequest): SearchResult {
        val result = try { connection.search(request) } catch (e: LDAPSearchException) {
            if (e.referenceCount != 0 || e.resultCode == ResultCode.REFERRAL) referral()
            throw e
        }
        if (result.referenceCount != 0) referral()
        return result
    }

    private fun referral(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
        "LDAP subtree search returned a referral. Scope baseDn to one OU on LDAPS 636, or configure an AD Global Catalog on LDAPS 3269.")

    private fun uniqueUser(request: SearchRequest): SearchResultEntry {
        val result = try { connection.search(request) } catch (e: LDAPSearchException) {
            if (e.resultCode == ResultCode.SIZE_LIMIT_EXCEEDED) invalidCredentials()
            throw e
        }
        if (result.referenceCount != 0) unavailable()
        return result.searchEntries.singleOrNull() ?: invalidCredentials()
    }
}

internal fun validLoginName(value: String) = value.length in 1..254 && value.isNotBlank() && value.none(Char::isISOControl)

internal fun stableSubject(entry: SearchResultEntry, attribute: String): String {
    val value = entry.getAttribute(attribute)?.takeIf { it.size() == 1 } ?: unavailable()
    val id = if (attribute == "objectGUID") {
        val bytes = value.valueByteArray.takeIf { it.size == 16 } ?: unavailable()
        val guid = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val high = ((guid.int.toLong() and 0xffffffffL) shl 32) or ((guid.short.toLong() and 0xffffL) shl 16) or (guid.short.toLong() and 0xffffL)
        UUID(high, guid.order(ByteOrder.BIG_ENDIAN).long)
    } else {
        val text = value.value
        val parsed = try { UUID.fromString(text) } catch (_: IllegalArgumentException) { unavailable() }
        if (!parsed.toString().equals(text, ignoreCase = true)) unavailable()
        parsed
    }
    if (id == UUID(0, 0)) unavailable()
    return id.toString()
}

private fun invalidCredentials(): Nothing = unauthorized(uiText("auth.ldapFailed"))

private fun unavailable(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
    "The LDAP directory or its required attributes are unavailable.")
