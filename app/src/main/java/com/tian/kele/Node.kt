package com.tian.kele

import java.security.MessageDigest

/**
 * One proxy node as imported from a subscription link.
 *
 * Only the fields kele understands are kept; the original link is not stored.
 * [id] is a stable hash of the connection fields so re-importing the same
 * subscription de-duplicates instead of piling up copies.
 */
data class Node(
    val name: String,
    /** vmess / vless / trojan / shadowsocks */
    val protocol: String,
    val server: String,
    val port: Int,
    val uuid: String = "",
    val password: String = "",
    /** shadowsocks cipher */
    val method: String = "",
    /** vmess alter id */
    val alterId: Int = 0,
    /** vmess security, e.g. auto / aes-128-gcm */
    val security: String = "",
    /** vless flow, e.g. xtls-rprx-vision */
    val flow: String = "",
    /** tcp / ws / grpc / http / httpupgrade / quic */
    val network: String = "tcp",
    /** Host header / http host / httpupgrade host */
    val host: String = "",
    /** ws / http / httpupgrade path */
    val path: String = "",
    /** grpc service name */
    val serviceName: String = "",
    val tls: Boolean = false,
    val sni: String = "",
    val alpn: List<String> = emptyList(),
    val insecure: Boolean = false,
    /** uTLS fingerprint, e.g. chrome */
    val fingerprint: String = "",
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    /** shadowsocks plugin name / options */
    val plugin: String = "",
    val pluginOpts: String = ""
) {
    val id: String by lazy {
        val canonical = listOf(
            protocol, server.lowercase(), port.toString(), uuid, password, method,
            alterId.toString(), security, flow, network, host, path, serviceName,
            tls.toString(), sni, alpn.joinToString(","), insecure.toString(),
            fingerprint, realityPublicKey, realityShortId, plugin, pluginOpts
        ).joinToString("\u0001")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        digest.joinToString("") { "%02x".format(it) }.substring(0, 24)
    }

    val displayName: String
        get() = name.ifBlank { "$protocol $server:$port" }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "protocol" to protocol,
        "server" to server,
        "port" to port,
        "uuid" to uuid,
        "password" to password,
        "method" to method,
        "alterId" to alterId,
        "security" to security,
        "flow" to flow,
        "network" to network,
        "host" to host,
        "path" to path,
        "serviceName" to serviceName,
        "tls" to tls,
        "sni" to sni,
        "alpn" to alpn,
        "insecure" to insecure,
        "fingerprint" to fingerprint,
        "realityPublicKey" to realityPublicKey,
        "realityShortId" to realityShortId,
        "plugin" to plugin,
        "pluginOpts" to pluginOpts
    )

    companion object {
        fun fromJsonMap(map: Map<String, Any?>): Node = Node(
            name = map.jsonString("name") ?: "",
            protocol = map.jsonString("protocol") ?: "",
            server = map.jsonString("server") ?: "",
            port = map.jsonInt("port") ?: 0,
            uuid = map.jsonString("uuid") ?: "",
            password = map.jsonString("password") ?: "",
            method = map.jsonString("method") ?: "",
            alterId = map.jsonInt("alterId") ?: 0,
            security = map.jsonString("security") ?: "",
            flow = map.jsonString("flow") ?: "",
            network = map.jsonString("network") ?: "tcp",
            host = map.jsonString("host") ?: "",
            path = map.jsonString("path") ?: "",
            serviceName = map.jsonString("serviceName") ?: "",
            tls = map.jsonBool("tls") ?: false,
            sni = map.jsonString("sni") ?: "",
            alpn = (map["alpn"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
            insecure = map.jsonBool("insecure") ?: false,
            fingerprint = map.jsonString("fingerprint") ?: "",
            realityPublicKey = map.jsonString("realityPublicKey") ?: "",
            realityShortId = map.jsonString("realityShortId") ?: "",
            plugin = map.jsonString("plugin") ?: "",
            pluginOpts = map.jsonString("pluginOpts") ?: ""
        )
    }
}
