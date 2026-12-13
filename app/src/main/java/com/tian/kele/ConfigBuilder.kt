package com.tian.kele

/**
 * Builds the sing-box configuration JSON for one selected node.
 *
 * Routing modes:
 *  - split （分流）: private IPs, geosite-cn domains and geoip-cn addresses go
 *    direct; everything else goes through the proxy. The cn rule-sets are
 *    the official SagerNet sing-geoip / sing-geosite binary rule-sets,
 *    bundled in the APK and copied to app storage, so first connect does not
 *    depend on downloading them.
 *  - global （全局）: everything except private IPs goes through the proxy.
 *
 * DNS: remote DoH through the proxy for proxied names, a domestic UDP
 * resolver direct for cn names (split mode) and for resolving the proxy
 * server's own domain name (bootstrap, must not depend on the tunnel).
 */
object ConfigBuilder {

    fun build(node: Node, splitMode: Boolean, rulesDir: String, cachePath: String): String {
        val config = linkedMapOf<String, Any?>(
            "log" to linkedMapOf(
                "level" to "info",
                "timestamp" to true
            ),
            "dns" to dnsConfig(splitMode),
            "inbounds" to listOf(
                linkedMapOf<String, Any?>(
                    "type" to "tun",
                    "tag" to "tun-in",
                    "address" to listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"),
                    "mtu" to 9000,
                    "auto_route" to true,
                    "strict_route" to true,
                    "stack" to "mixed"
                )
            ),
            "outbounds" to listOf(
                proxyOutbound(node),
                linkedMapOf<String, Any?>("type" to "direct", "tag" to "direct")
            ),
            "route" to routeConfig(splitMode, rulesDir),
            "experimental" to linkedMapOf(
                "cache_file" to linkedMapOf<String, Any?>(
                    "enabled" to true,
                    "path" to cachePath
                )
            )
        )
        return Json.stringify(config)
    }

    private fun dnsConfig(splitMode: Boolean): Map<String, Any?> {
        val rules = ArrayList<Map<String, Any?>>()
        if (splitMode) {
            rules.add(
                linkedMapOf(
                    "rule_set" to listOf("geosite-cn"),
                    "server" to "dns-direct"
                )
            )
        }
        return linkedMapOf(
            "servers" to listOf(
                linkedMapOf<String, Any?>(
                    "type" to "https",
                    "tag" to "dns-remote",
                    "server" to "1.1.1.1",
                    "detour" to "proxy"
                ),
                linkedMapOf<String, Any?>(
                    "type" to "udp",
                    "tag" to "dns-direct",
                    "server" to "223.5.5.5"
                )
            ),
            "rules" to rules,
            "final" to "dns-remote",
            "strategy" to "prefer_ipv4"
        )
    }

    private fun routeConfig(splitMode: Boolean, rulesDir: String): Map<String, Any?> {
        val rules = ArrayList<Map<String, Any?>>()
        rules.add(linkedMapOf("action" to "sniff"))
        rules.add(linkedMapOf("protocol" to "dns", "action" to "hijack-dns"))
        rules.add(linkedMapOf("ip_is_private" to true, "outbound" to "direct"))
        if (splitMode) {
            rules.add(
                linkedMapOf(
                    "rule_set" to listOf("geosite-cn", "geoip-cn"),
                    "outbound" to "direct"
                )
            )
        }
        val config = linkedMapOf<String, Any?>(
            "rules" to rules,
            "final" to "proxy",
            "auto_detect_interface" to true,
            "default_domain_resolver" to "dns-direct"
        )
        if (splitMode) {
            config["rule_set"] = listOf(
                linkedMapOf<String, Any?>(
                    "type" to "local",
                    "tag" to "geoip-cn",
                    "format" to "binary",
                    "path" to "$rulesDir/geoip-cn.srs"
                ),
                linkedMapOf<String, Any?>(
                    "type" to "local",
                    "tag" to "geosite-cn",
                    "format" to "binary",
                    "path" to "$rulesDir/geosite-cn.srs"
                )
            )
        }
        return config
    }

    private fun proxyOutbound(node: Node): Map<String, Any?> {
        val outbound = linkedMapOf<String, Any?>(
            "type" to node.protocol,
            "tag" to "proxy",
            "server" to node.server,
            "server_port" to node.port
        )
        when (node.protocol) {
            "vmess" -> {
                outbound["uuid"] = node.uuid
                outbound["security"] = node.security.ifBlank { "auto" }
                outbound["alter_id"] = node.alterId
            }
            "vless" -> {
                outbound["uuid"] = node.uuid
                if (node.flow.isNotBlank()) outbound["flow"] = node.flow
            }
            "trojan" -> outbound["password"] = node.password
            "shadowsocks" -> {
                outbound["method"] = node.method
                outbound["password"] = node.password
                if (node.plugin.isNotBlank()) {
                    outbound["plugin"] = node.plugin
                    if (node.pluginOpts.isNotBlank()) outbound["plugin_opts"] = node.pluginOpts
                }
            }
        }
        tlsConfig(node)?.let { outbound["tls"] = it }
        transportConfig(node)?.let { outbound["transport"] = it }
        return outbound
    }

    private fun tlsConfig(node: Node): Map<String, Any?>? {
        val reality = node.realityPublicKey.isNotBlank()
        // Trojan always runs over TLS unless the link explicitly said otherwise
        // (parser sets tls=true by default for trojan).
        if (!node.tls && !reality) return null
        val tls = linkedMapOf<String, Any?>("enabled" to true)
        val serverName = node.sni.ifBlank { node.host }.ifBlank {
            if (isIpAddress(node.server)) "" else node.server
        }
        if (serverName.isNotBlank()) tls["server_name"] = serverName
        if (node.insecure) tls["insecure"] = true
        if (node.alpn.isNotEmpty()) tls["alpn"] = node.alpn
        if (node.fingerprint.isNotBlank()) {
            tls["utls"] = linkedMapOf<String, Any?>(
                "enabled" to true,
                "fingerprint" to node.fingerprint
            )
        }
        if (reality) {
            val realityMap = linkedMapOf<String, Any?>(
                "enabled" to true,
                "public_key" to node.realityPublicKey
            )
            if (node.realityShortId.isNotBlank()) realityMap["short_id"] = node.realityShortId
            tls["reality"] = realityMap
        }
        return tls
    }

    private fun transportConfig(node: Node): Map<String, Any?>? = when (node.network) {
        "tcp", "" -> null
        "ws" -> {
            val transport = linkedMapOf<String, Any?>("type" to "ws")
            if (node.path.isNotBlank()) transport["path"] = node.path
            if (node.host.isNotBlank()) {
                transport["headers"] = linkedMapOf("Host" to node.host)
            }
            transport
        }
        "grpc" -> {
            val transport = linkedMapOf<String, Any?>("type" to "grpc")
            val serviceName = node.serviceName.ifBlank { node.path }
            if (serviceName.isNotBlank()) transport["service_name"] = serviceName
            transport
        }
        "http" -> {
            val transport = linkedMapOf<String, Any?>("type" to "http")
            if (node.host.isNotBlank()) transport["host"] = listOf(node.host)
            if (node.path.isNotBlank()) transport["path"] = node.path
            transport
        }
        "httpupgrade" -> {
            val transport = linkedMapOf<String, Any?>("type" to "httpupgrade")
            if (node.host.isNotBlank()) transport["host"] = node.host
            if (node.path.isNotBlank()) transport["path"] = node.path
            transport
        }
        "quic" -> linkedMapOf("type" to "quic")
        else -> null
    }

    private fun isIpAddress(host: String): Boolean {
        if (host.contains(':')) return true // IPv6 literal
        val parts = host.split('.')
        return parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }
    }
}
