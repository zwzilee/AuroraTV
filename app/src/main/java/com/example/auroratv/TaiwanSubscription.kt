package com.example.auroratv

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Downloads and parses a Clash-style subscription without evaluating YAML tags or expressions. */
object TaiwanSubscription {
    const val DEFAULT_URL = "https://sublink.qwwp.cc.cd/share/df5nao8"
    const val TUN_IPV4 = "172.19.0.1/30"
    const val TUN_IPV6 = "fdfe:dcba:9876::1/126"
    const val PUBLIC_DNS = "1.1.1.1"

    data class TrojanNode(
        val name: String,
        val server: String,
        val port: Int,
        val password: String,
        val sni: String?,
        val skipCertVerify: Boolean,
        val udp: Boolean,
        val network: String
    )

    fun fetch(url: String = DEFAULT_URL): List<TrojanNode> {
        val parsed = URL(url)
        require(parsed.protocol.equals("https", true) || parsed.protocol.equals("http", true)) { "订阅地址协议无效" }
        val connection = (parsed.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "text/yaml, application/yaml, application/json, text/plain")
            setRequestProperty("User-Agent", "AuroraTV/1.0")
        }
        return try {
            val status = connection.responseCode
            if (status !in 200..299) throw IllegalStateException("订阅 HTTP $status")
            val body = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                buildString {
                    var total = 0
                    reader.forEachLine { line ->
                        total += line.length + 1
                        if (total > MAX_BODY_BYTES) throw IllegalStateException("订阅内容过大")
                        appendLine(line)
                    }
                }
            }
            selectTaiwan(parse(body))
        } finally {
            connection.disconnect()
        }
    }

    fun selectTaiwan(nodes: List<TrojanNode>): List<TrojanNode> = nodes
        .filter { it.name.contains("台湾") && it.server.isNotBlank() && it.password.isNotBlank() }
        .sortedWith(compareBy<TrojanNode> { taiwanNumber(it.name) }.thenBy { it.name })

    /** Returns the complete sing-box service configuration consumed by TrojanVpnService. */
    fun toSingBoxConfig(node: TrojanNode, packageName: String? = null): String {
        requireNode(node)
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", node.sni?.takeIf { it.isNotBlank() } ?: node.server)
            .put("insecure", node.skipCertVerify)
        val trojan = JSONObject()
            .put("type", "trojan")
            .put("tag", "proxy")
            .put("server", node.server)
            .put("server_port", node.port)
            .put("password", node.password)
            .put("tls", tls)
        val inbounds = JSONArray().put(JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("interface_name", "aurora-tun")
            .put("address", JSONArray()
                .put(TUN_IPV4)
                .put(TUN_IPV6))
            .put("mtu", 1500)
            .put("auto_route", true)
            .put("strict_route", true)
            .put("stack", "system"))
        val routeRules = JSONArray()
            .put(JSONObject().put("port", 53).put("action", "hijack-dns"))
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(JSONObject().put("ip_cidr", JSONArray()
                .put("10.0.0.0/8")
                .put("172.16.0.0/12")
                .put("192.168.0.0/16")
                .put("100.64.0.0/10")
                .put("169.254.0.0/16")
                .put("::1/128")
                .put("fc00::/7")
                .put("fe80::/10"))
                .put("outbound", "direct"))
        val route = JSONObject()
            .put("auto_detect_interface", true)
            .put("default_domain_resolver", "public")
            .put("final", "proxy")
            .put("rules", routeRules)
        return JSONObject()
            .put("log", JSONObject().put("level", "error"))
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "udp")
                .put("tag", "public")
                .put("server", PUBLIC_DNS)
                .put("server_port", 53))))
            .put("inbounds", inbounds)
            .put("outbounds", JSONArray()
                .put(trojan)
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", route)
            // The per-app boundary is enforced by VpnService.Builder.addAllowedApplication.
            .toString()
    }

    /** Kept package-private for deterministic unit tests without a network. */
    internal fun parseForTest(body: String): List<TrojanNode> = parse(body)

    private fun parse(body: String): List<TrojanNode> {
        val text = body.trim()
        if (text.isEmpty()) return emptyList()
        if (text.startsWith("{") || text.startsWith("[")) {
            return parseJson(text)
        }
        return parseYamlRecords(body)
    }

    private fun parseJson(body: String): List<TrojanNode> {
        val result = mutableListOf<TrojanNode>()
        fun visit(value: Any?) {
            when (value) {
                is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index))
                is JSONObject -> {
                    val type = value.optString("type")
                    if (type.equals("trojan", true)) itemToNode(value)?.let(result::add)
                    else value.opt("proxies")?.let(::visit)
                }
            }
        }
        visit(if (body.startsWith("[")) JSONArray(body) else JSONObject(body))
        return result
    }

    /** Safe SnakeYAML data loading; arbitrary tags and unbounded alias expansion stay disabled. */
    private fun parseYamlRecords(body: String): List<TrojanNode> {
        val options = org.yaml.snakeyaml.LoaderOptions().apply {
            setAllowDuplicateKeys(false)
            setMaxAliasesForCollections(16)
            setCodePointLimit(MAX_BODY_BYTES)
        }
        val root = org.yaml.snakeyaml.Yaml(org.yaml.snakeyaml.constructor.SafeConstructor(options)).load<Any?>(body)
        val records = when (root) {
            is Map<*, *> -> root["proxies"] as? List<*> ?: emptyList<Any?>()
            is List<*> -> root
            else -> emptyList()
        }
        return records.mapNotNull { value ->
            val map = value as? Map<*, *> ?: return@mapNotNull null
            val normalized = map.entries.associate { (key, item) -> key.toString() to scalarString(item) }
            if (normalized["type"].orEmpty().equals("trojan", true)) mapToNode(normalized) else null
        }
    }

    private fun scalarString(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> ""
    }

    private fun mapToNode(map: Map<String, String>): TrojanNode? {
        val name = map["name"].orEmpty()
        val server = map["server"].orEmpty()
        val password = map["password"].orEmpty()
        val port = map["port"]?.toIntOrNull() ?: 0
        if (name.isBlank() || server.isBlank() || password.isBlank() || port !in 1..65535) return null
        return TrojanNode(name, server, port, password,
            map["sni"]?.takeIf { it.isNotBlank() },
            map["skip-cert-verify"]?.toBooleanStrictOrNull() ?: false,
            map["udp"]?.toBooleanStrictOrNull() ?: true,
            map["network"]?.lowercase(Locale.ROOT) ?: "tcp")
    }

    private fun itemToNode(item: JSONObject): TrojanNode? = mapToNode(mapOf(
        "name" to item.optString("name"),
        "server" to item.optString("server"),
        "password" to item.optString("password"),
        "port" to item.optInt("port", 0).toString(),
        "sni" to item.optString("sni"),
        "skip-cert-verify" to item.optBoolean("skip-cert-verify", false).toString(),
        "udp" to item.optBoolean("udp", true).toString(),
        "network" to item.optString("network", "tcp")
    ))

    private fun requireNode(node: TrojanNode) {
        require(node.server.isNotBlank()) { "Trojan server 为空" }
        require(node.password.isNotBlank()) { "Trojan 密码为空" }
        require(node.port in 1..65535) { "Trojan 端口无效" }
    }

    private fun taiwanNumber(name: String): Int = Regex("(\\d+)").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE

    private const val MAX_BODY_BYTES = 512 * 1024
}
