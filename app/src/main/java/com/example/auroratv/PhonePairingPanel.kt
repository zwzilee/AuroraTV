package com.example.auroratv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import java.net.Inet4Address
import java.net.URI
import java.util.concurrent.Executors

/** A visible-only pairing endpoint shared by the login and add-server screens. */
class PhonePairingPanel(
    private val activity: Activity,
    private val onAccepted: (Profile) -> Unit
) : AutoCloseable {
    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }
    private val qr = ImageView(activity).apply {
        setBackgroundColor(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = "使用手机扫描以配置服务器"
    }
    private val status = label("连接同一 Wi-Fi 后扫码", 15)
    private val address = label("", 13)
    val refreshButton = button("刷新二维码")
    private val executor = Executors.newSingleThreadExecutor()
    private var server: PhonePairingServer? = null
    private var confirmation: AlertDialog? = null
    private var pending: ((PhonePairingServer.PairingDecision) -> Unit)? = null
    private var generation = 0L
    private var active = false
    private var closed = false

    init {
        view.addView(label("手机扫码", 23), params(-1, 38))
        view.addView(qr, params(210, 210))
        view.addView(status, params(-1, -2).apply { topMargin = dp(10) })
        view.addView(address, params(-1, -2).apply { topMargin = dp(6) })
        view.addView(refreshButton, params(-1, 48).apply { topMargin = dp(12) })
        refreshButton.setOnClickListener { stop(); start() }
    }

    fun start() {
        if (active || closed) return
        active = true
        val ticket = ++generation
        status.text = "正在生成二维码…"
        executor.execute {
            var candidate: PhonePairingServer? = null
            try {
                candidate = PhonePairingServer.forAddress(findLanAddress(), PhonePairingServer.PairingHandler { request, respond ->
                    activity.runOnUiThread {
                        if (!current(ticket)) respond(PhonePairingServer.PairingDecision.Cancelled)
                        else confirm(ticket, request, respond)
                    }
                })
                val endpoint = candidate
                val info = endpoint.start()
                val matrix = MultiFormatWriter().encode(info.url, BarcodeFormat.QR_CODE, 420, 420)
                val pixels = IntArray(420 * 420) { index -> if (matrix[index % 420, index / 420]) Color.BLACK else Color.WHITE }
                val bitmap = Bitmap.createBitmap(pixels, 420, 420, Bitmap.Config.ARGB_8888)
                activity.runOnUiThread {
                    if (current(ticket)) {
                        server = endpoint
                        qr.setImageBitmap(bitmap)
                        address.text = info.url.substringBefore('#')
                        status.text = "同一局域网 · 五分钟有效\n手机填写后，在电视上确认"
                    } else executorCleanup(endpoint)
                }
            } catch (_: Exception) {
                candidate?.stop()
                activity.runOnUiThread {
                    if (current(ticket)) {
                        status.text = "请连接 Wi-Fi 或有线局域网\n连接后选择刷新二维码"
                        address.text = "也可直接在右侧输入"
                    }
                }
            }
        }
    }

    fun stop() {
        active = false
        generation++
        pending?.invoke(PhonePairingServer.PairingDecision.Cancelled)
        pending = null
        confirmation?.dismiss()
        confirmation = null
        val old = server
        server = null
        qr.setImageDrawable(null)
        if (old != null) executorCleanup(old)
    }

    override fun close() {
        if (closed) return
        stop()
        closed = true
        executor.shutdown()
    }

    private fun executorCleanup(endpoint: PhonePairingServer) {
        if (!executor.isShutdown) executor.execute { endpoint.stop() }
        else Thread({ endpoint.stop() }, "pairing-cleanup").apply { isDaemon = true }.start()
    }

    private fun current(ticket: Long) = active && !closed && generation == ticket && !activity.isFinishing && !activity.isDestroyed

    private fun confirm(ticket: Long, request: PhonePairingServer.PairingRequest, respond: (PhonePairingServer.PairingDecision) -> Unit) {
        pending = respond
        confirmation = AlertDialog.Builder(activity)
            .setTitle("确认服务器配置")
            .setMessage("服务器：${request.serverUrl}\n用户名：${request.username}\n\n确认后回填右侧；密码仍在电视上输入。")
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ ->
                pending = null
                confirmation = null
                status.text = "已取消，请刷新二维码重试"
                respond(PhonePairingServer.PairingDecision.Cancelled)
            }
            .setPositiveButton("确认使用") { _, _ ->
                pending = null
                confirmation = null
                if (!current(ticket)) respond(PhonePairingServer.PairingDecision.Cancelled)
                else try {
                    val profiles = ServerProfiles(activity)
                    val saved = profiles.save(Profile("", request.username, request.serverUrl, request.username))
                    profiles.select(saved.id)
                    onAccepted(saved)
                    status.text = "已回填右侧，请确认并登录"
                    respond(PhonePairingServer.PairingDecision.Accepted(saved))
                } catch (_: Exception) {
                    status.text = "保存失败，可在右侧手动输入"
                    respond(PhonePairingServer.PairingDecision.Rejected("保存失败"))
                }
            }.show()
    }

    private fun findLanAddress(): Inet4Address {
        val manager = activity.getSystemService(ConnectivityManager::class.java)
        val networks = manager.allNetworks.sortedBy { if (it == manager.activeNetwork) 0 else 1 }
        for (network in networks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val links = manager.getLinkProperties(network) ?: continue
            val ip = links.linkAddresses.map { it.address }.firstOrNull { PhonePairingServer.isPrivateLanIpv4(it) }
            if (ip is Inet4Address) return ip
        }
        throw IllegalStateException("未连接局域网")
    }

    private fun label(value: String, size: Int) = TextView(activity).apply {
        text = value; textSize = size.toFloat(); setTextColor(Color.rgb(193, 205, 224)); gravity = Gravity.CENTER
    }
    private fun button(value: String) = Button(activity).apply {
        id = View.generateViewId(); text = value; textSize = 17f; isAllCaps = false; isFocusable = true
        setTextColor(Color.WHITE); FocusBackground.apply(this, dp(10).toFloat())
    }
    private fun params(width: Int, height: Int) = LinearLayout.LayoutParams(if (width < 0) width else dp(width), if (height < 0) height else dp(height))
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}

/** Right column, also used when adding a second server from settings. */
class ServerLoginForm(
    private val activity: Activity,
    private val onLoggedIn: (EmbyApi, Profile) -> Unit
) : AutoCloseable {
    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(10), dp(12), dp(10))
    }
    val urlField = input("服务器 URL，例如 https://emby.example.com/路径", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
    private val portField = input("端口（HTTPS 默认 443）", android.text.InputType.TYPE_CLASS_NUMBER)
    private val userField = input("用户名", android.text.InputType.TYPE_CLASS_TEXT)
    private val passwordField = input("密码（允许留空）", android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val status = TextView(activity).apply { text = "支持路径地址；密码可留空"; textSize = 15f; setTextColor(Color.rgb(169, 181, 199)) }
    val loginButton = Button(activity).apply {
        id = View.generateViewId(); text = "登录并进入媒体库"; textSize = 18f; isAllCaps = false; isFocusable = true
        setTextColor(Color.WHITE); FocusBackground.apply(this, dp(10).toFloat())
    }
    private val executor = Executors.newSingleThreadExecutor()
    private var closed = false

    init {
        view.addView(TextView(activity).apply { text = "服务器配置"; textSize = 23f; setTextColor(Color.WHITE) }, layout(38))
        for (field in listOf(urlField, portField, userField, passwordField)) view.addView(field, layout(48).apply { bottomMargin = dp(8) })
        view.addView(status, layout(52))
        view.addView(loginButton, layout(54))
        val fields = listOf(urlField, portField, userField, passwordField, loginButton)
        fields.forEachIndexed { index, field ->
            if (index > 0) field.nextFocusUpId = fields[index - 1].id
            if (index < fields.lastIndex) field.nextFocusDownId = fields[index + 1].id
        }
        loginButton.setOnClickListener { login() }
    }

    fun fill(url: String, username: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        urlField.setText(url)
        portField.setText(if (uri != null && uri.port > 0) uri.port.toString() else if (uri?.scheme.equals("http", true)) "80" else "443")
        userField.setText(username)
    }

    fun connectFocus(leftButton: View) {
        leftButton.nextFocusRightId = urlField.id
        listOf(urlField, portField, userField, passwordField, loginButton).forEach { it.nextFocusLeftId = leftButton.id }
    }

    private fun login() {
        // Snapshot widget values on the UI thread before dispatching network work.
        val raw = urlField.text.toString().trim()
        val port = portField.text.toString().trim()
        val username = userField.text.toString().trim()
        val secret = passwordField.text.toString()
        val base = try {
            val uri = URI(ServerProfiles.validateServerUrl(raw))
            val number = if (port.isBlank()) uri.port else port.toInt().also { require(it in 1..65535) }
            ServerProfiles.validateServerUrl(URI(uri.scheme, null, uri.host, number, uri.path, null, null).toASCIIString())
        } catch (_: Exception) { status.text = "请输入有效服务器 URL 和端口（1–65535）"; return }
        if (username.isBlank()) { status.text = "请填写用户名"; return }
        loginButton.isEnabled = false
        status.text = "正在连接 Emby…"
        executor.execute {
            try {
                val client = EmbyApi(base)
                val display = client.authenticate(username, secret)
                val profiles = ServerProfiles(activity)
                val saved = profiles.save(Profile("", display, base, username, client.accessToken, client.userId))
                profiles.select(saved.id)
                activity.runOnUiThread {
                    if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                        passwordField.text.clear()
                        loginButton.isEnabled = true
                        onLoggedIn(client, saved)
                    }
                }
            } catch (_: Throwable) {
                activity.runOnUiThread {
                    if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                        loginButton.isEnabled = true
                        status.text = "登录失败，请检查地址、端口、账号和网络后重试"
                    }
                }
            }
        }
    }

    override fun close() { closed = true; passwordField.text.clear(); executor.shutdownNow() }
    private fun input(hintValue: String, kind: Int) = EditText(activity).apply {
        id = View.generateViewId(); hint = hintValue; inputType = kind; textSize = 17f; setSingleLine(true)
        setTextColor(Color.WHITE); setHintTextColor(Color.rgb(169, 181, 199)); setPadding(dp(14), 0, dp(14), 0)
        FocusBackground.apply(this, dp(10).toFloat())
    }
    private fun layout(height: Int) = LinearLayout.LayoutParams(-1, dp(height))
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
