package org.zooway.control.directory.connector

import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.checkSecretReference
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.directoryFailure
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal interface CloudDirectory {
    val kind: String
    fun read(call: DirectoryHttpCall): DirectorySnapshot
}

@Service
internal class DirectoryHttpService(private val callFor: (DirectorySource, () -> Unit) -> DirectoryHttpCall) {
    @Autowired constructor(network: IdentityNetworkClient) : this({ source, page ->
        checkSecretReference(source.secretEnv)
        val secret = System.getenv(source.secretEnv)?.takeIf(String::isNotBlank)
            ?: directoryFailure("The directory application credential is unavailable.")
        DirectoryHttpCall(source.kind,cloudDirectoryConfig(source.kind,source.config),secret,network,page)
    })

    fun open(source: DirectorySource, onPage: () -> Unit): DirectoryHttpCall = callFor(source, onPage)
}

/** Each run owns its credentials, page budget and lease callback. Only code-selected vendor origins may receive them. */
internal class DirectoryHttpCall(private val kind: String, val config: CloudDirectoryConfig, val secret: String,
    private val network: IdentityNetworkClient, private val onPage: () -> Unit,
    private val testOrigin: URI? = null) {
    private var requests = 0
    fun get(url: String, query: Map<String,String> = emptyMap(), headers: Map<String,String> = emptyMap()): JsonNode =
        exchange(url,query,headers,null)
    fun post(url: String, body: Map<String,Any>, query: Map<String,String> = emptyMap(), headers: Map<String,String> = emptyMap()): JsonNode =
        exchange(url,query,headers,body)

    private fun exchange(url: String, query: Map<String,String>, headers: Map<String,String>, body: Map<String,Any>?): JsonNode {
        val uri = URI.create(url)
        val validHost = when (kind) {
            "feishu" -> uri.host == "open.feishu.cn" || uri.host == "accounts.feishu.cn"
            "dingtalk" -> uri.host == "api.dingtalk.com" || uri.host == "oapi.dingtalk.com"
            "wecom" -> uri.host == "qyapi.weixin.qq.com"
            else -> false
        }
        if (!validHost || uri.scheme != "https" || uri.port != -1 || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.normalize() != uri)
            directoryFailure("Unexpected directory endpoint.")
        if (++requests > 12 * MAX_DIRECTORY_ENTRIES) directoryFailure("Directory request budget exceeded.")
        val parameters = query.entries.joinToString("&") { encode(it.key) + "=" + encode(it.value) }
        val base = (testOrigin?.toASCIIString() ?: ("https://" + uri.host)) + uri.rawPath
        val target = URI.create(if (parameters.isEmpty()) base else base + "?" + parameters)
        val result = network.directoryJson(target,headers,body)
        onPage()
        return result
    }

    fun checked(throttled: (JsonNode) -> Boolean, request: () -> JsonNode): JsonNode {
        for (attempt in 0..2) {
            try {
                val result = request()
                if (!throttled(result)) return result
            } catch (failure: ResponseStatusException) {
                if (failure.statusCode.value() != 429) throw failure
            }
            if (attempt < 2) {
                onPage()
                Thread.sleep(250L shl attempt)
            }
        }
        directoryFailure("Directory provider rate limit persisted; retry on the next run.")
    }
    private fun encode(value: String): String = URLEncoder.encode(value,UTF_8).replace("+","%20")
}
