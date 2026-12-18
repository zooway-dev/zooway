package org.zooway.control.directory.connector

import com.unboundid.asn1.ASN1OctetString
import com.unboundid.ldap.sdk.DN
import com.unboundid.ldap.sdk.DereferencePolicy
import com.unboundid.ldap.sdk.Filter
import com.unboundid.ldap.sdk.LDAPException
import com.unboundid.ldap.sdk.SearchRequest
import com.unboundid.ldap.sdk.SearchResultEntry
import com.unboundid.ldap.sdk.SearchScope
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.LdapDirectory
import org.zooway.control.accounts.idp.LdapSession
import org.zooway.control.accounts.idp.stableSubject
import org.zooway.control.accounts.idp.validLoginName
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

private fun incomplete(reason: String): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason)

@Component
internal class LdapDirectoryClient {
    fun read(session: LdapSession, options: LdapSyncConfig, onPage: () -> Unit): DirectorySnapshot {
        val directory = session.directory.copy(base = options.searchBase(session.directory.base))
        val root = SearchRequest(directory.base, SearchScope.BASE, DereferencePolicy.NEVER, 1, 3, false,
            Filter.createPresenceFilter("objectClass"), "objectClass")
        val base = session.search(root).searchEntries.singleOrNull() ?: incomplete("The LDAP scope is not readable.")
        val rows = LdapRows(directory, options.mappedDepartmentIds)
        val request = SearchRequest(directory.base, SearchScope.SUB, DereferencePolicy.NEVER, MAX_DIRECTORY_ENTRIES + 1, 3, false,
            rows.filter, "objectClass", directory.subject, directory.login, "ou", "mail", "displayName", "userAccountControl")
        var cookie = ASN1OctetString()
        do {
            request.setControls(SimplePagedResultsControl(options.pageSize, cookie, true))
            val page = session.search(request)
            val result = SimplePagedResultsControl.get(page) ?: incomplete("The LDAP server omitted the required paging control.")
            // RFC 2696 makes the result size an estimate and the cookie opaque. A continuing page must
            // contribute unseen entries; an empty terminal cookie completes even a short first page.
            if (page.entryCount > options.pageSize || page.entryCount == 0 && result.moreResultsToReturn())
                incomplete("The LDAP page exceeded its limit or made no progress.")
            page.searchEntries.forEach(rows::add)
            onPage()
            cookie = result.cookie
        } while (cookie.valueLength > 0)
        return rows.snapshot(base)
    }
}

private class LdapRows(private val directory: LdapDirectory, private val selected: Set<String>?) {
    private val ad = directory.subject == "objectGUID"
    private val people = mutableMapOf<DN, DirectoryPerson>()
    private val departments = mutableMapOf<DN, DirectoryGroup>()
    private val containers = mutableSetOf(directory.base)
    private val seen = mutableSetOf<DN>()
    private val ids = mutableSetOf<String>()
    private val logins = mutableSetOf<String>()
    private val personClass = if (ad) Filter.createANDFilter(
        Filter.createEqualityFilter("objectClass", "user"), Filter.createNOTFilter(Filter.createEqualityFilter("objectClass", "computer")))
        else Filter.createEqualityFilter("objectClass", "person")
    val filter: Filter = Filter.createORFilter(listOf(personClass) +
        listOf("organizationalUnit", "domain", "domainDNS", "container", "builtinDomain", "organization", "locality").map {
            Filter.createEqualityFilter("objectClass", it)
        })

    fun add(entry: SearchResultEntry) {
        if (entry.dn.length > 1024) incomplete("The LDAP object DN is too long.")
        val dn = entry.parsedDN
        if (!dn.isDescendantOf(directory.base, true) || !seen.add(dn) || seen.size > MAX_DIRECTORY_ENTRIES)
            incomplete("The LDAP result repeated an object, exceeded 20000 entries or left its configured scope.")
        if (entry.hasObjectClass("organizationalUnit")) {
            val name = entry.singleValue("ou")?.takeIf { it.isNotBlank() && it.length <= 120 && it.none(Char::isISOControl) }
                ?: incomplete("A directory department is missing its readable name.")
            val id = subject(entry)
            departments[dn] = DirectoryGroup(id, name.trim(), scope = id)
            containers.add(dn)
        } else if (entry.hasObjectClass(if (ad) "user" else "person")) {
            people[dn] = person(entry)
        } else {
            containers.add(dn)
        }
    }

    private fun subject(entry: SearchResultEntry): String {
        val id = stableSubject(entry, directory.subject)
        if (!ids.add(id)) incomplete("The LDAP result repeated a stable object ID.")
        return id
    }

    private fun person(entry: SearchResultEntry): DirectoryPerson {
        val username = entry.singleValue(directory.login)?.takeIf(::validLoginName)
            ?: incomplete("A directory user is missing a unique, readable login.")
        if (!logins.add(username.lowercase())) incomplete("Two directory users share a login. Choose a unique login attribute.")
        val principal = ExternalPrincipal.fromProviderProfile(subject(entry), username, entry.singleValue("mail"), entry.singleValue("displayName"))
        val flags = if (ad || entry.hasObjectClass("user") || entry.hasAttribute("userAccountControl")) {
            entry.singleValue("userAccountControl")?.toLongOrNull()?.takeIf { it in 0..0xffffffffL }
                ?: incomplete("The AD userAccountControl attribute is missing or unreadable.")
        } else 0L
        return DirectoryPerson(principal.subject, username, principal.displayName, principal.email, active = flags and 2L == 0L)
    }

    private fun SearchResultEntry.singleValue(attribute: String): String? =
        getAttribute(attribute)?.takeIf { it.size() == 1 }?.value

    fun snapshot(base: SearchResultEntry): DirectorySnapshot {
        if (base.hasObjectClass("organizationalUnit") && directory.base !in departments ||
            seen.any { it != directory.base && it.parent !in containers })
            incomplete("The LDAP search could not see an ancestor of a returned object.")
        val groups = departments.filterValues { selected == null || it.externalId in selected }.map { (dn, group) ->
            group.copy(parentId = parentDepartment(dn, selected))
        }
        val users = people.map { (dn, person) ->
            val immediate = parentDepartment(dn, null)
            val member = immediate.isNotEmpty() && (selected == null || immediate in selected)
            person.copy(groups = if (member) setOf(immediate) else emptySet(), scope = immediate.ifEmpty { "default" })
        }
        val scopes = setOf("default") + departments.values.map { it.externalId }
        return DirectorySnapshot(users, groups, scopes, unreadMappedDepartments = selected.orEmpty() - scopes)
    }

    private fun parentDepartment(dn: DN, allowed: Set<String>?): String {
        if (dn == directory.base) return ""
        var parent = dn.parent
        while (parent != null) {
            val id = departments[parent]?.externalId
            if (id != null && (allowed == null || id in allowed)) return id
            if (parent == directory.base) break
            parent = parent.parent
        }
        return ""
    }
}

// DN normalization and subtree checks use the same LDAP parser on configuration and on each pull.
internal fun ldapBaseChanged(config: JsonNode, provider: JsonNode, previous: JsonNode?): Boolean {
    val options = validateLdapSyncConfig(config)
    if (options.baseDn != null) {
        val base = provider.path("baseDn").takeIf { it.isString }?.stringValue()
        if (base.isNullOrBlank()) badInput("Configure the LDAP identity provider search base first.")
        options.searchBase(DN(base))
    }
    return previous != null && validateLdapSyncConfig(previous).baseDn != options.baseDn
}

internal data class LdapSyncConfig(val pageSize: Int, val mappedDepartmentIds: Set<String>?, val baseDn: DN?) {
    fun searchBase(providerBase: DN): DN {
        val base = baseDn ?: return providerBase
        if (!base.isDescendantOf(providerBase, true)) badInput("Directory search base must be inside the login provider's baseDn.")
        return base
    }
}

internal fun validateLdapSyncConfig(config: JsonNode): LdapSyncConfig {
    if (!config.isObject || config.propertyNames().any { it !in setOf("pageSize","mappedDepartmentIds","baseDn") })
        badInput("Unknown or invalid LDAP sync configuration.")
    val base = config["baseDn"]?.takeUnless { it.isNull }?.let {
        if (!it.isString || it.stringValue().length > 1024 || it.stringValue().any(Char::isISOControl))
            badInput("Invalid directory search base.")
        val dn = it.stringValue()
        if (dn == "") null else try { DN(dn).also { parsed -> if (parsed.isNullDN) badInput("Invalid directory search base.") } }
        catch (_: LDAPException) { badInput("Invalid directory search base.") }
    }
    val size = config["pageSize"]?.takeUnless { it.isNull }?.let {
        if (!it.isIntegralNumber || !it.canConvertToInt() || it.intValue() !in 1..1000) badInput("pageSize must be 1 to 1000.")
        it.intValue()
    } ?: 200
    val ids = config["mappedDepartmentIds"]?.takeUnless { it.isNull } ?: return LdapSyncConfig(size, null, base)
    if (ids.isString && ids.stringValue() == "all") return LdapSyncConfig(size, null, base)
    if (!ids.isArray || ids.size() > MAX_DIRECTORY_ENTRIES) badInput("mappedDepartmentIds must be a bounded list of stable OU IDs.")
    val selected = mutableSetOf<String>()
    for (node in ids) {
        val value = node.takeIf { it.isString }?.stringValue() ?: badInput("Invalid mapped department ID.")
        val id = try { UUID.fromString(value) } catch (_: IllegalArgumentException) { badInput("Invalid mapped department ID.") }
        if (!id.toString().equals(value, ignoreCase = true) || id == UUID(0, 0) || !selected.add(id.toString()))
            badInput("Supply each stable mapped department UUID once.")
    }
    return LdapSyncConfig(size, selected, base)
}
