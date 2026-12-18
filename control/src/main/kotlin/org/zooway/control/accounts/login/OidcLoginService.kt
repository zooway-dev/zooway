package org.zooway.control.accounts.login

import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.unauthorized
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

@Service
internal class OidcLoginService(private val network: IdentityNetworkClient, private val credential: (LoginProvider) -> String = LoginProvider::secret) {
    @Autowired constructor(network: IdentityNetworkClient, credentials: ManagedCredentials) :
        this(network, credential = { it.secret(credentials) })

    private data class Endpoints(val authorization: URI, val token: URI, val jwks: URI)

    fun authorization(provider: LoginProvider, redirectUri: String, state: String, nonce: String, challenge: String): String {
        val endpoints = discover(provider)
        val fields = mapOf("response_type" to "code", "client_id" to provider.config.path("clientId").asString(),
            "scope" to "openid profile email", "redirect_uri" to redirectUri, "state" to state, "nonce" to nonce,
            "code_challenge" to challenge, "code_challenge_method" to "S256")
        return authorizationUrl(endpoints.authorization, fields)
    }

    fun exchange(provider: LoginProvider, redirect: String, verifier: String, code: String, nonce: String): ExternalPrincipal {
        val endpoints = discover(provider)
        val client = provider.config.path("clientId").asString()
        val secret = credential(provider)
        val fields = mutableMapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect,
            "code_verifier" to verifier)
        if (secret.isEmpty()) fields["client_id"] = client
        val result = network.postForm(endpoints.token, fields, if (secret.isEmpty()) null else client to secret)
        val idToken = result.path("id_token").takeIf { it.isString }?.stringValue() ?: unauthorized()
        return OidcTokens.verify(idToken, network.getJson(endpoints.jwks), provider.config.path("issuer").asString(), client, nonce)
    }

    fun test(provider: LoginProvider) {
        val endpoints = discover(provider)
        if (!OidcTokens.supports(network.getJson(endpoints.jwks))) invalidMetadata()
        credential(provider)
    }

    private fun discover(provider: LoginProvider): Endpoints {
        val issuer = provider.config.path("issuer").asString("")
        if (provider.kind != "oidc" || provider.config.path("clientId").asString("").isBlank()) invalidMetadata()
        val issuerUri = network.endpoints.https(issuer)
        if (issuerUri.rawQuery != null || issuerUri.rawFragment != null) invalidMetadata()
        val metadata = network.getJson(network.endpoints.https(issuer.trimEnd('/') + "/.well-known/openid-configuration"))
        if (metadataText(metadata, "issuer") != issuer) invalidMetadata()
        requireSupported(metadata, "response_types_supported", "code")
        requireSupported(metadata, "code_challenge_methods_supported", "S256")
        requireSupported(metadata, "id_token_signing_alg_values_supported", "RS256")
        requireSupported(metadata, "token_endpoint_auth_methods_supported", if (provider.hasSecret) "client_secret_basic" else "none")
        fun endpoint(name: String): URI = try {
            network.endpoints.https(metadataText(metadata, name))
        } catch (failure: ResponseStatusException) {
            // This URL was supplied by the discovery document. Keep the same origin/address checks as operator input.
            if (failure.statusCode != HttpStatus.BAD_REQUEST) throw failure
            invalidMetadata()
        }
        return Endpoints(endpoint("authorization_endpoint"), endpoint("token_endpoint"), endpoint("jwks_uri"))
    }

    private fun metadataText(metadata: JsonNode, field: String): String = metadata.get(field)
        ?.takeIf { it.isString }?.stringValue() ?: invalidMetadata()

    private fun requireSupported(metadata: JsonNode, field: String, value: String) {
        val options = metadata.get(field) ?: return
        if (!options.isArray) invalidMetadata()
        var supported = false
        for (option in options) {
            val candidate = option.takeIf { it.isString }?.stringValue() ?: invalidMetadata()
            if (candidate == value) supported = true
        }
        if (!supported) invalidMetadata()
    }

    private fun authorizationUrl(endpoint: URI, fields: Map<String, String>): String {
        val existing = endpoint.rawQuery
        if (existing != null && existing.split('&').any { item ->
            val name = try { URLDecoder.decode(item.substringBefore('='), Charsets.UTF_8) }
            catch (_: IllegalArgumentException) { invalidMetadata() }
            name in fields
        })
            invalidMetadata()
        val parameters = fields.entries.joinToString("&") { it.key + "=" + URLEncoder.encode(it.value, Charsets.UTF_8) }
        return endpoint.toASCIIString() + (if (existing == null) "?" else "&") + parameters
    }

    private fun invalidMetadata(): Nothing = throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "The identity provider metadata is invalid.")
}
