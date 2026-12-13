package com.tian.kele

import java.util.Base64

/**
 * JVM self-test for the subscription parser and config builder, using only
 * made-up fake nodes. Run with:
 *   kotlinc Json.kt Node.kt SubscriptionParser.kt ConfigBuilder.kt ParserTest.kt -include-runtime -d test.jar
 *   java -jar test.jar
 */
private var failures = 0

private fun check(name: String, condition: Boolean, detail: String = "") {
    if (condition) {
        println("PASS $name")
    } else {
        failures++
        println("FAIL $name $detail")
    }
}

private fun b64(text: String): String =
    Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

fun main() {
    // --- vmess + ws (the user's main node type) ---
    val vmessJson = """{"v":"2","ps":"fake-vmess-ws","add":"vmess.example.com","port":"443",""" +
        """"id":"11111111-2222-3333-4444-555555555555","aid":"0","scy":"auto","net":"ws",""" +
        """"type":"none","host":"cdn.example.com","path":"/ws-path","tls":"tls","sni":"sni.example.com"}"""
    val vmessLink = "vmess://" + b64(vmessJson)
    val vmess = SubscriptionParser.parseLink(vmessLink)
    check("vmess protocol", vmess.protocol == "vmess")
    check("vmess server/port", vmess.server == "vmess.example.com" && vmess.port == 443, "$vmess")
    check("vmess ws host/path", vmess.network == "ws" && vmess.host == "cdn.example.com" && vmess.path == "/ws-path")
    check("vmess tls/sni", vmess.tls && vmess.sni == "sni.example.com")
    check("vmess name", vmess.name == "fake-vmess-ws")

    // --- vmess plain tcp, numeric port ---
    val vmessTcpJson = """{"ps":"fake-vmess-tcp","add":"192.0.2.10","port":10086,""" +
        """"id":"11111111-2222-3333-4444-555555555555","aid":0,"net":"tcp","type":"none","tls":""}"""
    val vmessTcp = SubscriptionParser.parseLink("vmess://" + b64(vmessTcpJson))
    check("vmess tcp", vmessTcp.network == "tcp" && !vmessTcp.tls && vmessTcp.port == 10086)

    // --- vless + ws + tls ---
    val vless = SubscriptionParser.parseLink(
        "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@vless.example.com:8443" +
            "?type=ws&security=tls&host=ws.example.com&path=%2Fvless-ws&sni=vless.example.com&fp=chrome#fake-vless"
    )
    check("vless protocol", vless.protocol == "vless")
    check("vless ws", vless.network == "ws" && vless.host == "ws.example.com" && vless.path == "/vless-ws")
    check("vless tls/fp", vless.tls && vless.fingerprint == "chrome" && vless.sni == "vless.example.com")
    check("vless name", vless.name == "fake-vless")

    // --- vless reality + vision ---
    val reality = SubscriptionParser.parseLink(
        "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@reality.example.com:443" +
            "?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=FAKEPUBLICKEY&sid=0123abcd&sni=www.example.com&fp=chrome#fake-reality"
    )
    check("vless reality", reality.realityPublicKey == "FAKEPUBLICKEY" && reality.realityShortId == "0123abcd")
    check("vless flow", reality.flow == "xtls-rprx-vision" && reality.tls)

    // --- trojan ---
    val trojan = SubscriptionParser.parseLink(
        "trojan://fake-password@trojan.example.com:443?sni=trojan.example.com&allowInsecure=1#fake-trojan"
    )
    check("trojan", trojan.protocol == "trojan" && trojan.password == "fake-password" && trojan.tls && trojan.insecure)

    // --- shadowsocks SIP002 ---
    val ssUserInfo = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("aes-256-gcm:fake-ss-password".toByteArray(Charsets.UTF_8))
    val ss = SubscriptionParser.parseLink("ss://$ssUserInfo@ss.example.com:8388#fake-ss")
    check("ss sip002", ss.protocol == "shadowsocks" && ss.method == "aes-256-gcm" &&
        ss.password == "fake-ss-password" && ss.port == 8388)

    // --- shadowsocks legacy ---
    val ssLegacy = SubscriptionParser.parseLink(
        "ss://" + b64("chacha20-ietf-poly1305:fake-pw@192.0.2.20:1080") + "#fake-ss-legacy"
    )
    check("ss legacy", ssLegacy.method == "chacha20-ietf-poly1305" && ssLegacy.server == "192.0.2.20")

    // --- whole base64 subscription ---
    val subscription = b64(listOf(vmessLink, "trojan://fake-password@trojan.example.com:443#t2").joinToString("\n"))
    val parsedSub = SubscriptionParser.parse(subscription)
    check("base64 subscription", parsedSub.nodes.size == 2 && parsedSub.errors.isEmpty(), "${parsedSub.errors}")

    // --- plain lines with one bad line ---
    val mixed = SubscriptionParser.parse(
        vmessLink + "\nnot-a-link\nvless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@v.example.com:443#ok"
    )
    check("mixed lines", mixed.nodes.size == 2 && mixed.errors.size == 1, "nodes=${mixed.nodes.size} errors=${mixed.errors}")

    // --- garbage input ---
    val garbage = SubscriptionParser.parse("hello world this is not a subscription")
    check("garbage rejected", garbage.nodes.isEmpty() && garbage.errors.isNotEmpty())

    // --- dedupe ---
    val dup = SubscriptionParser.parse(vmessLink + "\n" + vmessLink)
    check("dedupe", dup.nodes.size == 1)

    // --- config building: vmess ws split mode ---
    val config = ConfigBuilder.build(vmess, splitMode = true, rulesDir = "/data/rules", cachePath = "/data/cache.db")
    val configJson = Json.parse(config).asJsonObject()
    val outbounds = configJson["outbounds"] as List<*>
    val proxy = (outbounds[0] as Map<*, *>).let { @Suppress("UNCHECKED_CAST") (it as Map<String, Any?>) }
    check("config outbound type", proxy["type"] == "vmess" && proxy["server"] == "vmess.example.com")
    val transport = proxy["transport"] as Map<*, *>
    check("config ws transport", transport["type"] == "ws" && transport["path"] == "/ws-path")
    val route = configJson["route"].asJsonObject()
    check("config split rule-set", (route["rule_set"] as List<*>).size == 2)
    check("config final proxy", route["final"] == "proxy")

    // --- config building: global mode has no rule-set ---
    val globalConfig = Json.parse(
        ConfigBuilder.build(reality, splitMode = false, rulesDir = "/data/rules", cachePath = "/data/cache.db")
    ).asJsonObject()
    val globalRoute = globalConfig["route"].asJsonObject()
    check("config global no rule-set", globalRoute["rule_set"] == null)
    val globalProxy = ((globalConfig["outbounds"] as List<*>)[0] as Map<*, *>)
    val globalTls = globalProxy["tls"] as Map<*, *>
    check("config reality tls", (globalTls["reality"] as Map<*, *>)["public_key"] == "FAKEPUBLICKEY")

    // --- node JSON round-trip (persistence) ---
    val roundTripped = Node.fromJsonMap(vmess.toJsonMap())
    check("node round-trip", roundTripped == vmess && roundTripped.id == vmess.id)

    if (failures > 0) {
        println("$failures test(s) FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL TESTS PASSED")
}
