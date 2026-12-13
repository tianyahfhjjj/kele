package com.tian.kele

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Parses subscription content pasted by the user.
 *
 * Accepted input:
 *  - a base64 blob (standard or URL-safe, with or without padding) that
 *    decodes to one share link per line;
 *  - plain text with one share link per line.
 *
 * Supported links: vmess:// (base64 JSON), vless://, trojan://, ss://
 * (SIP002 and the legacy fully-base64 form). Anything else is reported as a
 * per-line error instead of failing the whole import.
 */
object SubscriptionParser {

    data class Result(
        val nodes: List<Node>,
        val errors: List<String>
    )

    fun parse(rawInput: String): Result {
        val input = rawInput.trim()
        if (input.isEmpty()) return Result(emptyList(), listOf("内容为空，请先粘贴订阅内容"))

        val lines = extractLinkLines(input)
            ?: return Result(
                emptyList(),
                listOf("识别不了这段内容：它既不是 base64 订阅，也没有 vmess:// / vless:// / trojan:// / ss:// 链接")
            )

        val nodes = ArrayList<Node>()
        val errors = ArrayList<String>()
        lines.forEachIndexed { index, line ->
            val link = line.trim()
            if (link.isEmpty()) return@forEachIndexed
            try {
                nodes.add(parseLink(link))
            } catch (e: Exception) {
                errors.add("第 ${index + 1} 行解析失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
        if (nodes.isEmpty() && errors.isEmpty()) {
            errors.add("没有找到可用的节点链接")
        }
        // De-duplicate identical nodes, keep first occurrence order.
        val deduped = nodes.distinctBy { it.id }
        return Result(deduped, errors)
    }

    private fun extractLinkLines(input: String): List<String>? {
        if (input.contains("://")) return input.lines()
        val decoded = decodeBase64(input.replace(Regex("\\s+"), "")) ?: return null
        val text = decoded.toString(Charsets.UTF_8)
        return if (text.contains("://")) text.lines() else null
    }

    fun parseLink(link: String): Node {
        val schemeEnd = link.indexOf("://")
        require(schemeEnd > 0) { "链接缺少协议头" }
        return when (val scheme = link.substring(0, schemeEnd).lowercase()) {
            "vmess" -> parseVmess(link.substring(schemeEnd + 3))
            "vless" -> parseVlessOrTrojan(link.substring(schemeEnd + 3), isVless = true)
            "trojan" -> parseVlessOrTrojan(link.substring(schemeEnd + 3), isVless = false)
            "ss" -> parseShadowsocks(link.substring(schemeEnd + 3))
            else -> throw IllegalArgumentException("不支持的协议：$scheme")
        }
    }

    // ---------------------------------------------------------------- vmess

    private fun parseVmess(body: String): Node {
        val payload = body.substringBefore('#').substringBefore('?').trim()
        val decoded = decodeBase64(payload)
            ?: throw IllegalArgumentException("vmess 链接的 base64 内容解不开")
        val json = try {
            Json.parse(decoded.toString(Charsets.UTF_8)).asJsonObject()
        } catch (e: Exception) {
            throw IllegalArgumentException("vmess 链接里不是合法 JSON：${e.message}")
        }
        val server = json.jsonString("add")?.trim().orEmpty()
        val port = json.jsonInt("port") ?: 0
        val uuid = json.jsonString("id")?.trim().orEmpty()
        require(server.isNotEmpty()) { "vmess 节点缺少服务器地址 (add)" }
        require(port in 1..65535) { "vmess 节点端口非法：$port" }
        require(uuid.isNotEmpty()) { "vmess 节点缺少 uuid (id)" }

        val net = (json.jsonString("net") ?: "tcp").trim().lowercase()
        val headerType = (json.jsonString("type") ?: "none").trim().lowercase()
        var network = when (net) {
            "tcp", "" -> "tcp"
            "ws", "websocket" -> "ws"
            "grpc" -> "grpc"
            "h2", "http" -> "http"
            "httpupgrade" -> "httpupgrade"
            "quic" -> "quic"
            "kcp", "mkcp" -> throw IllegalArgumentException("vmess mKCP 传输 sing-box 不支持")
            else -> throw IllegalArgumentException("vmess 不支持的传输方式：$net")
        }
        // VMess over TCP with an HTTP header camouflage maps to the http transport.
        if (network == "tcp" && headerType == "http") network = "http"

        val tlsField = (json.jsonString("tls") ?: "").trim().lowercase()
        val host = json.jsonString("host")?.trim().orEmpty()
        val path = json.jsonString("path")?.trim().orEmpty()
        return Node(
            name = json.jsonString("ps")?.trim().orEmpty(),
            protocol = "vmess",
            server = server,
            port = port,
            uuid = uuid,
            alterId = json.jsonInt("aid") ?: 0,
            security = (json.jsonString("scy") ?: "auto").trim().lowercase().ifBlank { "auto" },
            network = network,
            host = host,
            path = path,
            serviceName = if (network == "grpc") path else "",
            tls = tlsField == "tls" || tlsField == "reality",
            sni = json.jsonString("sni")?.trim().orEmpty(),
            alpn = splitList(json.jsonString("alpn")),
            fingerprint = json.jsonString("fp")?.trim().orEmpty()
        )
    }

    // --------------------------------------------------------- vless/trojan

    private fun parseVlessOrTrojan(body: String, isVless: Boolean): Node {
        val parts = splitLink(body)
        val credential = percentDecode(parts.userInfo)
        val protocolName = if (isVless) "vless" else "trojan"
        require(credential.isNotEmpty()) {
            if (isVless) "vless 节点缺少 uuid" else "trojan 节点缺少密码"
        }
        val query = parts.query
        val security = (query["security"] ?: if (isVless) "none" else "tls").lowercase()
        val network = normalizeNetwork(query["type"] ?: "tcp", protocolName)
        val host = query["host"] ?: ""
        val path = query["path"] ?: ""
        return Node(
            name = parts.name,
            protocol = protocolName,
            server = parts.host,
            port = parts.port,
            uuid = if (isVless) credential else "",
            password = if (isVless) "" else credential,
            flow = if (isVless) (query["flow"] ?: "") else "",
            network = network,
            host = host,
            path = path,
            serviceName = query["serviceName"] ?: query["servicename"] ?: "",
            tls = security == "tls" || security == "reality",
            sni = query["sni"] ?: query["peer"] ?: "",
            alpn = splitList(query["alpn"]),
            insecure = truthy(query["allowInsecure"]) || truthy(query["insecure"]),
            fingerprint = query["fp"] ?: "",
            realityPublicKey = query["pbk"] ?: "",
            realityShortId = query["sid"] ?: ""
        )
    }

    // ------------------------------------------------------------ shadowsocks

    private fun parseShadowsocks(body: String): Node {
        val nameSplit = body.split('#', limit = 2)
        val name = if (nameSplit.size > 1) percentDecode(nameSplit[1]) else ""
        val rest = nameSplit[0]
        val querySplit = rest.split('?', limit = 2)
        val main = querySplit[0]
        val query = if (querySplit.size > 1) parseQuery(querySplit[1]) else emptyMap()

        var method: String
        var password: String
        var hostPort: String
        if (main.contains('@')) {
            // SIP002: base64(method:password)@host:port  (userinfo may also be plain)
            val at = main.lastIndexOf('@')
            val userInfo = main.substring(0, at)
            hostPort = main.substring(at + 1)
            val decoded = decodeBase64(percentDecode(userInfo))?.toString(Charsets.UTF_8)
            val credentials = if (decoded != null && decoded.contains(':')) decoded
            else percentDecode(userInfo)
            val colon = credentials.indexOf(':')
            require(colon > 0) { "ss 节点缺少加密方式或密码" }
            method = credentials.substring(0, colon)
            password = credentials.substring(colon + 1)
        } else {
            // Legacy: base64(method:password@host:port)
            val decoded = decodeBase64(main)?.toString(Charsets.UTF_8)
                ?: throw IllegalArgumentException("ss 链接的 base64 内容解不开")
            val at = decoded.lastIndexOf('@')
            require(at > 0) { "ss 节点格式不对，缺少 @" }
            val credentials = decoded.substring(0, at)
            hostPort = decoded.substring(at + 1)
            val colon = credentials.indexOf(':')
            require(colon > 0) { "ss 节点缺少加密方式或密码" }
            method = credentials.substring(0, colon)
            password = credentials.substring(colon + 1)
        }
        val (host, port) = parseHostPort(hostPort)
        require(method.isNotBlank()) { "ss 节点缺少加密方式" }
        require(password.isNotEmpty()) { "ss 节点缺少密码" }

        var plugin = ""
        var pluginOpts = ""
        val pluginParam = query["plugin"]
        if (!pluginParam.isNullOrBlank()) {
            val semi = pluginParam.indexOf(';')
            if (semi >= 0) {
                plugin = pluginParam.substring(0, semi)
                pluginOpts = pluginParam.substring(semi + 1)
            } else {
                plugin = pluginParam
            }
        }
        return Node(
            name = name,
            protocol = "shadowsocks",
            server = host,
            port = port,
            password = password,
            method = method.trim().lowercase(),
            plugin = plugin.trim(),
            pluginOpts = pluginOpts.trim()
        )
    }

    // ---------------------------------------------------------------- helpers

    private data class LinkParts(
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val name: String
    )

    /** Splits `userinfo@host:port?query#name` (the part after `scheme://`). */
    private fun splitLink(body: String): LinkParts {
        val nameSplit = body.split('#', limit = 2)
        val name = if (nameSplit.size > 1) percentDecode(nameSplit[1]) else ""
        val querySplit = nameSplit[0].split('?', limit = 2)
        val query = if (querySplit.size > 1) parseQuery(querySplit[1]) else emptyMap()
        val authority = querySplit[0].substringBefore('/')
        val at = authority.lastIndexOf('@')
        require(at > 0) { "链接缺少 @，格式不对" }
        val userInfo = authority.substring(0, at)
        val (host, port) = parseHostPort(authority.substring(at + 1))
        return LinkParts(userInfo, host, port, query, name)
    }

    private fun parseHostPort(hostPort: String): Pair<String, Int> {
        val trimmed = hostPort.trim().trimEnd('/')
        val host: String
        val portText: String
        if (trimmed.startsWith("[")) {
            // IPv6 literal: [::1]:443
            val close = trimmed.indexOf(']')
            require(close > 0) { "IPv6 地址缺少 ]" }
            host = trimmed.substring(1, close)
            val rest = trimmed.substring(close + 1)
            require(rest.startsWith(":")) { "链接缺少端口" }
            portText = rest.substring(1)
        } else {
            val colon = trimmed.lastIndexOf(':')
            require(colon > 0) { "链接缺少端口" }
            host = trimmed.substring(0, colon)
            portText = trimmed.substring(colon + 1)
        }
        val port = portText.toIntOrNull() ?: throw IllegalArgumentException("端口不是数字：$portText")
        require(host.isNotBlank()) { "链接缺少服务器地址" }
        require(port in 1..65535) { "端口非法：$port" }
        return percentDecode(host) to port
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                map[percentDecode(pair.substring(0, eq))] = percentDecode(pair.substring(eq + 1))
            } else {
                map[percentDecode(pair)] = ""
            }
        }
        return map
    }

    private fun normalizeNetwork(raw: String, protocolName: String): String =
        when (val net = raw.trim().lowercase()) {
            "tcp", "" -> "tcp"
            "ws", "websocket" -> "ws"
            "grpc" -> "grpc"
            "h2", "http" -> "http"
            "httpupgrade" -> "httpupgrade"
            "quic" -> "quic"
            "kcp", "mkcp" -> throw IllegalArgumentException("$protocolName mKCP 传输 sing-box 不支持")
            "xhttp", "splithttp" -> throw IllegalArgumentException("$protocolName XHTTP 传输 sing-box 官方版本不支持")
            else -> throw IllegalArgumentException("$protocolName 不支持的传输方式：$net")
        }

    private fun splitList(raw: String?): List<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    private fun truthy(raw: String?): Boolean =
        raw != null && raw.trim().lowercase() in setOf("1", "true", "yes")

    /** Decodes standard or URL-safe base64, padding optional. Null on failure. */
    fun decodeBase64(text: String): ByteArray? {
        val cleaned = text.trim().replace('-', '+').replace('_', '/')
        if (cleaned.isEmpty()) return null
        val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        return try {
            Base64.getDecoder().decode(padded)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    fun percentDecode(text: String): String {
        if (!text.contains('%') && !text.contains('+')) return text
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '%' && i + 2 < text.length -> {
                    val hex = text.substring(i + 1, i + 3)
                    val value = hex.toIntOrNull(16)
                    if (value != null) {
                        bytes.write(value)
                        i += 3
                    } else {
                        bytes.write(ch.code)
                        i++
                    }
                }
                // In share links '+' is a literal plus in most fields; only
                // treat it as space inside names where it cannot be data.
                else -> {
                    bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
                    i++
                }
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }
}
