package com.example.auroratv

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A deliberately small, local-only HTTP server used only while pairing is visible on TV. */
class PhonePairingServer(
    private val handler: PairingHandler,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val configuredAddress: Inet4Address? = null,
    private val allowLoopback: Boolean = false
) : AutoCloseable {
    data class PairingRequest(val serverUrl: String, val username: String)

    sealed class PairingDecision {
        data class Accepted(val profile: Profile) : PairingDecision()
        data class Rejected(val message: String) : PairingDecision()
        data object Cancelled : PairingDecision()
    }

    fun interface PairingHandler {
        fun onPairingRequested(request: PairingRequest, respond: (PairingDecision) -> Unit)
    }

    data class PairingInfo(val url: String, val address: Inet4Address, val port: Int)

    private val running = AtomicBoolean(false)
    private val random = SecureRandom()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val rate = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private var serverSocket: ServerSocket? = null
    private var token: String? = null
    private var expiresAt: Long = 0L
    private var acceptExecutor: java.util.concurrent.ExecutorService? = null
    private var requestExecutor: java.util.concurrent.ExecutorService? = null
    private var info: PairingInfo? = null

    @Synchronized
    fun start(): PairingInfo {
        check(!running.get()) { "Pairing server already started" }
        val address = configuredAddress ?: findPrivateLanAddress()
        val socket = ServerSocket(0, 16, address).apply { soTimeout = ACCEPT_TIMEOUT_MS }
        val newToken = randomToken()
        serverSocket = socket
        token = newToken
        expiresAt = clock() + TOKEN_LIFETIME_MS
        running.set(true)
        val pairingInfo = PairingInfo(
            url = "http://${address.hostAddress}:${socket.localPort}/pair#${newToken}",
            address = address,
            port = socket.localPort
        )
        info = pairingInfo
        acceptExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "phone-pairing-accept").apply { isDaemon = true }
        }
        requestExecutor = Executors.newFixedThreadPool(MAX_CLIENT_THREADS) { runnable ->
            Thread(runnable, "phone-pairing-http").apply { isDaemon = true }
        }
        acceptExecutor!!.execute { acceptLoop(socket) }
        return pairingInfo
    }

    @Synchronized
    fun currentInfo(): PairingInfo? = info

    @Synchronized
    override fun close() {
        stop()
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        token = null
        expiresAt = 0L
        info = null
        try { serverSocket?.close() } catch (_: IOException) { }
        clients.forEach { socket -> try { socket.close() } catch (_: IOException) { } }
        clients.clear()
        acceptExecutor?.shutdownNow()
        requestExecutor?.shutdownNow()
        try { acceptExecutor?.awaitTermination(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { requestExecutor?.awaitTermination(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        acceptExecutor = null
        requestExecutor = null
        serverSocket = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            try {
                val client = socket.accept()
                if (!running.get()) {
                    client.close()
                    break
                }
                clients.add(client)
                requestExecutor?.execute { handleClient(client) }
            } catch (_: java.net.SocketTimeoutException) {
                // The timeout lets the loop observe stop() without leaving a blocking accept.
            } catch (_: SocketException) {
                if (running.get()) continue
                break
            } catch (_: IOException) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            clients.remove(client)
            try {
                client.soTimeout = IO_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val output = BufferedOutputStream(client.getOutputStream())
                val requestLine = readLineLimited(input, MAX_LINE_BYTES)
                    ?: return writeResponse(output, 400, "请求不完整")
                val parts = requestLine.split(' ', limit = 3)
                if (parts.size != 3 || parts[2] !in HTTP_VERSIONS) return writeResponse(output, 400, "请求格式错误")
                val method = parts[0]
                val target = parts[1]
                val headers = readHeaders(input)
                    ?: return writeResponse(output, 431, "请求头过大")
                val peer = client.inetAddress
                if (!isPrivateLanIpv4(peer) && !(allowLoopback && peer.isLoopbackAddress)) {
                    return writeResponse(output, 403, "仅支持局域网配对")
                }
                if (!allowRate(peer)) return writeResponse(output, 429, "请求过于频繁")
                if (!hostAllowed(headers["host"])) return writeResponse(output, 400, "Host 不匹配")
                if (!originAllowed(headers["origin"])) return writeResponse(output, 403, "Origin 不匹配")

                when {
                    method == "GET" && target == "/pair" -> writeResponse(output, 200, pairingHtml())
                    method == "POST" && target == "/pair" -> handlePost(input, output, headers)
                    else -> writeResponse(output, 404, "Not Found")
                }
            } catch (_: java.net.SocketTimeoutException) {
                try { writeResponse(BufferedOutputStream(client.getOutputStream()), 408, "请求超时") } catch (_: IOException) { }
            } catch (_: IOException) {
                // The peer may close the browser connection while the TV is stopping the page.
            } finally {
                clients.remove(client)
            }
        }
    }

    private fun handlePost(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        headers: Map<String, String>
    ) {
        val contentType = headers["content-type"]?.lowercase(Locale.ROOT) ?: ""
        if (!contentType.startsWith("application/x-www-form-urlencoded")) {
            return writeResponse(output, 415, "只接受表单数据")
        }
        val length = headers["content-length"]?.toIntOrNull()
            ?: return writeResponse(output, 411, "缺少 Content-Length")
        if (length !in 1..MAX_BODY_BYTES) return writeResponse(output, 413, "表单过大")
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count <= 0) return writeResponse(output, 400, "请求体不完整")
            offset += count
        }
        val suppliedToken = headers["x-pairing-token"]
            ?: return writeResponse(output, 403, "配对令牌缺失")
        val fields = parseForm(String(body, StandardCharsets.UTF_8))
        val serverUrl = fields["server_url"]?.trim().orEmpty()
        val username = fields["username"]?.trim().orEmpty()
        if (serverUrl.length !in 1..MAX_URL_CHARS || username.length !in 1..MAX_USERNAME_CHARS) {
            return writeResponse(output, 400, "输入长度不符合要求")
        }
        val normalizedUrl = try {
            ServerProfiles.validateServerUrl(serverUrl)
        } catch (error: IllegalArgumentException) {
            return writeResponse(output, 400, error.message ?: "服务器 URL 无效")
        }
        if (username.isBlank()) return writeResponse(output, 400, "用户名不能为空")
        if (!consumeToken(suppliedToken)) return writeResponse(output, 403, "配对令牌已失效")

        val result = AtomicReference<PairingDecision?>(null)
        val latch = CountDownLatch(1)
        val responded = AtomicBoolean(false)
        val respond: (PairingDecision) -> Unit = { decision ->
            if (responded.compareAndSet(false, true)) {
                result.set(decision)
                latch.countDown()
            }
        }
        try {
            handler.onPairingRequested(PairingRequest(normalizedUrl, username), respond)
        } catch (error: Throwable) {
            respond(PairingDecision.Rejected(error.message ?: "电视无法处理配对请求"))
        }
        try {
            if (!latch.await(CONFIRMATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return writeResponse(output, 408, "电视确认超时，请刷新二维码")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return writeResponse(output, 503, "配对服务已关闭")
        }
        when (val decision = result.get()) {
            is PairingDecision.Accepted -> writeResponse(output, 200, "{\"ok\":true}", JSON_CONTENT_TYPE)
            is PairingDecision.Rejected -> writeResponse(output, 400, jsonError(decision.message), JSON_CONTENT_TYPE)
            PairingDecision.Cancelled, null -> writeResponse(output, 409, jsonError("电视取消了配对"), JSON_CONTENT_TYPE)
        }
    }

    private fun consumeToken(candidate: String): Boolean = synchronized(this) {
        val current = token
        if (current.isNullOrBlank() || clock() > expiresAt || candidate.length != current.length) return@synchronized false
        var difference = 0
        for (i in current.indices) difference = difference or (current[i].code xor candidate[i].code)
        if (difference != 0) return@synchronized false
        token = null
        true
    }

    private fun hostAllowed(hostHeader: String?): Boolean {
        val expected = "${info?.address?.hostAddress}:${info?.port}".lowercase(Locale.ROOT)
        return hostHeader?.trim()?.lowercase(Locale.ROOT) == expected
    }

    private fun originAllowed(origin: String?): Boolean {
        if (origin.isNullOrBlank()) return true
        val expected = "http://${info?.address?.hostAddress}:${info?.port}"
        return origin.trim() == expected
    }

    private fun allowRate(peer: InetAddress): Boolean {
        val now = clock()
        val key = peer.hostAddress ?: peer.toString()
        val entries = rate.computeIfAbsent(key) { ArrayDeque() }
        synchronized(entries) {
            while (entries.isNotEmpty() && now - entries.first() > RATE_WINDOW_MS) entries.removeFirst()
            if (entries.size >= MAX_REQUESTS_PER_WINDOW) return false
            entries.addLast(now)
            return true
        }
    }

    private fun readHeaders(input: BufferedInputStream): Map<String, String>? {
        val headers = LinkedHashMap<String, String>()
        var total = 0
        while (true) {
            val line = readLineLimited(input, MAX_LINE_BYTES) ?: return null
            total += line.toByteArray(StandardCharsets.ISO_8859_1).size
            if (total > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) return headers
            val separator = line.indexOf(':')
            if (separator <= 0 || headers.size >= MAX_HEADER_COUNT) return null
            val name = line.substring(0, separator).trim().lowercase(Locale.ROOT)
            val value = line.substring(separator + 1).trim()
            if (name.isEmpty() || headers.put(name, value) != null) return null
        }
    }

    private fun readLineLimited(input: BufferedInputStream, limit: Int): String? {
        val bytes = ByteArrayOutputStream()
        var previous = -1
        while (bytes.size() <= limit) {
            val current = input.read()
            if (current < 0) return if (bytes.size() == 0) null else throw IOException("请求行不完整")
            if (previous == '\r'.code && current == '\n'.code) {
                val raw = bytes.toByteArray()
                return String(raw, 0, raw.size - 1, StandardCharsets.ISO_8859_1)
            }
            bytes.write(current)
            previous = current
        }
        throw IOException("请求头过大")
    }

    private fun parseForm(body: String): Map<String, String> = body.split('&').take(MAX_FORM_FIELDS).associate { pair ->
        val separator = pair.indexOf('=')
        val rawKey = if (separator >= 0) pair.substring(0, separator) else pair
        val rawValue = if (separator >= 0) pair.substring(separator + 1) else ""
        URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) to URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
    }

    private fun pairingHtml(): String {
        val pageUrl = info?.url.orEmpty().substringBefore('#')
        return """
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <meta name="referrer" content="no-referrer"><title>新增 Emby 服务器</title>
            <style>body{font-family:system-ui,sans-serif;max-width:36rem;margin:2rem auto;padding:0 1rem;color:#172033}label{display:block;margin:1rem 0 .35rem;font-weight:600}input,button{box-sizing:border-box;width:100%;padding:.8rem;font-size:1rem;border:1px solid #aab4c4;border-radius:.35rem}button{margin-top:1.2rem;background:#246bce;color:#fff;border:0;font-weight:700}small{color:#526070}#status{min-height:1.5rem;margin-top:1rem}</style></head>
            <body><h1>新增 Emby 服务器</h1><p>电视正在等待新增服务器配置。</p>
            <form id="pair"><label for="server_url">Emby 服务器 URL</label><input id="server_url" name="server_url" type="url" maxlength="2048" required placeholder="https://emby.example.com">
            <label for="username">用户名</label><input id="username" name="username" maxlength="128" required autocomplete="username">
            <small>这里只发送服务器 URL 和用户名；密码请只在电视上登录。</small><button type="submit">发送到电视</button><div id="status" role="status"></div></form>
            <script>(function(){const form=document.getElementById('pair'),status=document.getElementById('status'),token=location.hash.slice(1);history.replaceState(null,'',location.pathname);form.addEventListener('submit',async function(event){event.preventDefault();status.textContent='等待电视确认…';try{const response=await fetch('""" + escapeHtml(pageUrl) + """',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded','X-Pairing-Token':token},body:new URLSearchParams(new FormData(form))});const data=await response.json().catch(()=>({ok:false,message:'电视返回了无效响应'}));status.textContent=data.ok?'已发送，电视已保存配置。':(data.message||'电视未接受配置。');if(data.ok)form.querySelector('button').disabled=true;}catch(_){status.textContent='无法连接电视配对服务，请检查局域网连接。'}});})();</script></body></html>
        """.trimIndent()
    }

    private fun jsonError(message: String): String = "{\"ok\":false,\"message\":\"${jsonEscape(message)}\"}"

    private fun writeResponse(
        output: BufferedOutputStream,
        status: Int,
        body: String,
        contentType: String = HTML_CONTENT_TYPE
    ) {
        val payload = body.toByteArray(StandardCharsets.UTF_8)
        val reason = STATUS_TEXT[status] ?: "Error"
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(payload)
        output.flush()
    }

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val TOKEN_BYTES = 16
        private const val TOKEN_LIFETIME_MS = 5 * 60 * 1000L
        private const val ACCEPT_TIMEOUT_MS = 1_000
        private const val IO_TIMEOUT_MS = 5_000
        private const val CONFIRMATION_TIMEOUT_MS = 150_000L
        private const val MAX_CLIENT_THREADS = 4
        private const val MAX_LINE_BYTES = 4_096
        private const val MAX_HEADER_BYTES = 8_192
        private const val MAX_HEADER_COUNT = 32
        private const val MAX_BODY_BYTES = 4_096
        private const val MAX_URL_CHARS = 2_048
        private const val MAX_USERNAME_CHARS = 128
        private const val MAX_FORM_FIELDS = 8
        private const val MAX_REQUESTS_PER_WINDOW = 12
        private const val RATE_WINDOW_MS = 60_000L
        private const val HTML_CONTENT_TYPE = "text/html"
        private const val JSON_CONTENT_TYPE = "application/json"
        private val HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")

        fun forAddress(address: Inet4Address, handler: PairingHandler): PhonePairingServer =
            PhonePairingServer(handler, configuredAddress = address)

        internal fun forTestLoopback(
            handler: PairingHandler,
            clock: () -> Long = { System.currentTimeMillis() }
        ): PhonePairingServer = PhonePairingServer(
            handler = handler,
            clock = clock,
            configuredAddress = InetAddress.getByName("127.0.0.1") as Inet4Address,
            allowLoopback = true
        )

        private val STATUS_TEXT = mapOf(
            200 to "OK", 400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found",
            408 to "Request Timeout", 411 to "Length Required", 413 to "Payload Too Large",
            415 to "Unsupported Media Type", 429 to "Too Many Requests", 431 to "Request Header Fields Too Large",
            409 to "Conflict", 503 to "Service Unavailable"
        )

        internal fun isPrivateLanIpv4(address: InetAddress): Boolean {
            if (address !is Inet4Address) return false
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            return first == 10 || first == 192 && second == 168 || first == 172 && second in 16..31
        }

        private fun findPrivateLanAddress(): Inet4Address {
            val candidates = mutableListOf<Inet4Address>()
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (networkInterface in interfaces) {
                if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) continue
                for (address in networkInterface.inetAddresses.toList()) {
                    if (isPrivateLanIpv4(address)) candidates += address as Inet4Address
                }
            }
            return candidates.firstOrNull { !it.isLinkLocalAddress } ?: candidates.firstOrNull()
                ?: throw IOException("未找到可用的私有 IPv4 局域网地址")
        }

        private fun escapeHtml(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

        private fun jsonEscape(value: String): String = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
    }
}
