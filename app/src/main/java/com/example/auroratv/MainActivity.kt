package com.example.auroratv

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val io = Executors.newFixedThreadPool(3)
    private lateinit var root: FrameLayout
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var vpn: VpnController
    private lateinit var trojan: TrojanProxyController
    private var api: EmbyApi? = null
    private var pendingVpnConfig: String? = null
    private var vpnStatusView: TextView? = null
    private var trojanStatusView: TextView? = null
    private var trojanMessage = "内置节点：未连接"
    private var builtinConnectInFlight = false
    private var homeVisible = false
    private var lastScreen: (() -> Unit)? = null

    private val bg = Color.rgb(9, 13, 20)
    private val text = Color.rgb(243, 246, 252)
    private val muted = Color.rgb(169, 181, 199)
    private val accent = Color.rgb(138, 180, 248)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        prefs = getSharedPreferences("aurora", MODE_PRIVATE)
        vpn = VpnController(this)
        trojan = TrojanProxyController(this)
        root = FrameLayout(this).apply { setBackgroundColor(bg) }
        setContentView(root)
        connectBuiltinTaiwanNode()
        val profile = runCatching { ServerProfiles(this).selected() }.getOrNull()
        val savedServer = profile?.url ?: prefs.getString(KEY_SERVER, null)
        val savedToken = profile?.token?.takeIf { it.isNotBlank() }
        if (!savedServer.isNullOrBlank() && !savedToken.isNullOrBlank()) {
            api = EmbyApi(savedServer).apply {
                accessToken = savedToken
                userId = profile?.userId?.ifBlank { prefs.getString(KEY_USER_ID, "") ?: "" }
                    ?: (prefs.getString(KEY_USER_ID, "") ?: "")
                userName = profile?.username?.ifBlank { prefs.getString(KEY_USER_NAME, "") ?: "" }
                    ?: (prefs.getString(KEY_USER_NAME, "") ?: "")
            }
            showHome()
        } else showLogin()
    }

    private var pairingPanel: PhonePairingPanel? = null
    private var loginForm: ServerLoginForm? = null
    private var activityVisible = false

    override fun onStart() {
        super.onStart()
        activityVisible = true
        pairingPanel?.start()
    }

    override fun onStop() {
        activityVisible = false
        pairingPanel?.stop()
        super.onStop()
    }

    private fun closeLoginPanel() {
        pairingPanel?.close()
        pairingPanel = null
        loginForm?.close()
        loginForm = null
    }

    private fun showLogin() {
        homeVisible = false
        closeLoginPanel()
        val screen = LinearLayout(this).vertical().apply {
            setPadding(dp(36), dp(20), dp(36), dp(16))
        }
        screen.addView(label("添加 Emby 服务器", 28, text, true), lp(true, 44))
        val columns = LinearLayout(this).horizontal()
        val form = ServerLoginForm(this) { client, saved ->
            prefs.edit().putString(KEY_SERVER, saved.url).remove(KEY_TOKEN)
                .putString(KEY_USER_ID, client.userId).putString(KEY_USER_NAME, saved.username).apply()
            api = client
            showHome()
        }
        val panel = PhonePairingPanel(this) { profile ->
            prefs.edit().putString(KEY_SERVER, profile.url).putString(KEY_USER_NAME, profile.username).apply()
            form.fill(profile.url, profile.username)
            form.urlField.requestFocus()
        }
        loginForm = form
        pairingPanel = panel
        val selected = runCatching { ServerProfiles(this).selected() }.getOrNull()
        form.fill(selected?.url ?: prefs.getString(KEY_SERVER, "").orEmpty(), selected?.username ?: prefs.getString(KEY_USER_NAME, "").orEmpty())
        form.connectFocus(panel.refreshButton)
        columns.addView(panel.view, LinearLayout.LayoutParams(0, -2, 0.42f))
        columns.addView(form.view, LinearLayout.LayoutParams(0, -2, 0.58f))
        screen.addView(columns, lp(true, -2))
        replace(ScrollView(this).apply { addView(screen) })
        form.urlField.requestFocus()
        if (activityVisible) panel.start()
    }
    private fun showHome() {
        closeLoginPanel()
        homeVisible = true
        val client = api ?: run { showLogin(); return }
        val screen = LinearLayout(this).vertical().apply { setPadding(dp(54), dp(30), dp(54), dp(24)) }
        val header = LinearLayout(this).horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("Aurora TV", 30, text, true), LinearLayout.LayoutParams(0, -2, 1f))
        val vpnState = label(if (vpn.isConnected()) "VPN 已连接" else "VPN 未连接", 16, if (vpn.isConnected()) accent else muted)
        trojanStatusView = label(trojanStatus(), 15, if (trojan.isConnected()) accent else muted)
        header.addView(vpnState, lp(false, 52, 130).withMargins(0, 0, 12, 0))
        header.addView(trojanStatusView, lp(false, 52, 170).withMargins(0, 0, 12, 0))
        header.addView(action("设置", Color.rgb(34, 45, 61)).apply { setOnClickListener { showSettings() } }, lp(false, 52, 150))
        screen.addView(header)
        screen.addView(label("你好，${client.userName}", 18, muted).withMargins(0, 6, 0, 24))
        val scroll = ScrollView(this)
        val content = LinearLayout(this).vertical()
        content.addView(label("媒体库", 24, text, true).withMargins(0, 0, 0, 10))
        val row = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val cards = LinearLayout(this).horizontal()
        row.addView(cards)
        content.addView(row, lp(match = true, height = 286))
        content.addView(label("加载中…", 18, muted).withMargins(0, 24, 0, 0))
        scroll.addView(content)
        screen.addView(scroll, lp(match = true, height = 0, weight = 1f))
        replace(screen)
        io.execute {
            try {
                val libraries = client.libraries()
                val items = if (libraries.isNotEmpty()) client.items(libraries.first().id) else client.items()
                runOnUiThread {
                    content.getChildAt(1)?.let { (it as? HorizontalScrollView)?.let { hsv ->
                        val cardRow = hsv.getChildAt(0) as? LinearLayout ?: return@let
                        cardRow.removeAllViews()
                        items.take(12).forEach { media -> cardRow.addView(mediaCard(client, media)) }
                    } }
                    (content.getChildAt(2) as? TextView)?.text = if (items.isEmpty()) "媒体库暂无可播放内容" else "${items.size} 个媒体项目 · 选择卡片开始播放"
                }
            } catch (error: Throwable) {
                runOnUiThread { (content.getChildAt(2) as? TextView)?.text = error.message ?: "媒体库加载失败" }
            }
        }
        lastScreen = { showHome() }
    }

    private fun mediaCard(client: EmbyApi, item: EmbyApi.MediaItem): View {
        val card = LinearLayout(this).vertical().apply {
            isFocusable = true
            isClickable = true
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = "${item.name}，${item.type}"
            setOnClickListener {
                io.execute {
                    try {
                        val url = client.playbackUrl(item)
                        runOnUiThread { startActivity(Intent(this@MainActivity, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_URL, url)) }
                    } catch (error: Throwable) { runOnUiThread { toast(error.message ?: "获取播放地址失败") } }
                }
            }
        }
        FocusBackground.apply(card, dp(12).toFloat())
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.rgb(31, 42, 57)) }
        card.addView(poster, lp(false, 205, 145))
        card.addView(label(item.name, 16, text, true).withMargins(4, 9, 4, 0), lp(false, 48, 145))
        val imageUrl = client.imageUrl(item.id, item.imageTag, 360)
        if (imageUrl != null) io.execute {
            try { val bytes = client.imageBytes(imageUrl); val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size); runOnUiThread { poster.setImageBitmap(bitmap) } } catch (_: Throwable) { }
        }
        return card.withMargins(0, 0, 14, 0)
    }

    private fun trojanStatus(): String = trojanMessage

    private fun connectBuiltinTaiwanNode(force: Boolean = false) {
        if (builtinConnectInFlight || (trojan.isConnected() && !force)) return
        val permission = trojan.prepareIntent()
        if (permission != null) {
            trojanMessage = "内置节点：等待系统 VPN 确认"
            trojanStatusView?.text = trojanMessage
            startActivityForResult(permission, TROJAN_VPN_REQUEST)
            return
        }
        builtinConnectInFlight = true
        trojanMessage = "内置节点：正在读取订阅…"
        trojanStatusView?.text = trojanMessage
        io.execute {
            try {
                val selected = TaiwanSubscription.fetch().firstOrNull()
                    ?: throw IllegalStateException("订阅中没有可用台湾 Trojan 节点")
                runOnUiThread {
                    trojanMessage = "内置节点：正在连接 ${selected.name}…"
                    trojanStatusView?.text = trojanMessage
                }
                trojan.connect(selected) { result ->
                    runOnUiThread {
                        builtinConnectInFlight = false
                        trojanMessage = if (result.isSuccess) "内置节点：隧道已启动 ${selected.name}" else "内置节点：${result.exceptionOrNull()?.message ?: "连接失败"}"
                        trojanStatusView?.text = trojanMessage
                        if (result.isSuccess && homeVisible && !isFinishing && !isDestroyed) showHome()
                    }
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    builtinConnectInFlight = false
                    trojanMessage = "内置节点：${error.message ?: "订阅读取失败"}"
                    trojanStatusView?.text = trojanMessage
                }
            }
        }
    }

    override fun onDestroy() {
        closeLoginPanel()
        trojan.close()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun showSettings() {
        closeLoginPanel()
        homeVisible = false
        val screen = LinearLayout(this).vertical().apply { setPadding(dp(70), dp(38), dp(70), dp(28)) }
        val header = LinearLayout(this).horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("设置", 30, text, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(action("返回", Color.rgb(34, 45, 61)).apply { setOnClickListener { lastScreen?.invoke() ?: showHome() } }, lp(false, 54, 150))
        screen.addView(header)
        screen.addView(label("手机扫码配置服务器", 23, accent, true).withMargins(0, 24, 0, 6))
        screen.addView(action("显示扫码配对二维码", Color.rgb(34, 45, 61)).apply {
            setOnClickListener { startActivityForResult(Intent(this@MainActivity, PairingActivity::class.java), PAIR_REQUEST) }
        }, lp(match = false, height = 54, width = 300).withMargins(0, 0, 0, 18))
        screen.addView(label("内置台湾节点", 23, accent, true).withMargins(0, 0, 0, 6))
        screen.addView(label(trojanStatus(), 17, muted).apply { trojanStatusView = this }, lp(match = true, height = 36))
        screen.addView(action("刷新订阅并连接台湾节点", Color.rgb(34, 45, 61)).apply {
            setOnClickListener { connectBuiltinTaiwanNode(force = true) }
        }, lp(match = false, height = 54, width = 300).withMargins(0, 0, 0, 18))
        screen.addView(label("WireGuard VPN", 23, accent, true).withMargins(0, 0, 0, 8))
        val config = EditText(this).apply {
            hint = "粘贴 WireGuard .conf（PrivateKey、Address、Peer）"
            setHintTextColor(muted)
            setTextColor(this@MainActivity.text)
            textSize = 17f
            gravity = Gravity.TOP
            setPadding(dp(18), dp(14), dp(18), dp(14))
            minLines = 6
            maxLines = 10
            setBackgroundColor(Color.rgb(20, 28, 40))
            setText(prefs.getString(KEY_VPN_CONFIG, "") ?: "")
        }
        screen.addView(config, lp(match = true, height = 0, weight = 1f).withMargins(0, 0, 0, 14))
        val vpnStatus = label(if (vpn.isConnected()) "隧道状态：已连接" else "隧道状态：未连接", 17, muted)
        vpnStatusView = vpnStatus
        screen.addView(vpnStatus, lp(match = true, height = 36))
        val buttons = LinearLayout(this).horizontal()
        val saveConnect = action("保存并连接", accent).apply {
            setOnClickListener {
                val value = config.text.toString().trim()
                if (value.isBlank()) { vpnStatus.text = "请粘贴 WireGuard 配置"; return@setOnClickListener }
                prefs.edit().putString(KEY_VPN_CONFIG, value).apply()
                pendingVpnConfig = value
                val prepare = vpn.prepareIntent()
                if (prepare != null) startActivityForResult(prepare, VPN_REQUEST) else connectVpn(value, vpnStatus)
            }
        }
        val disconnect = action("断开", Color.rgb(34, 45, 61)).apply { setOnClickListener { vpn.disconnect { result -> runOnUiThread { vpnStatus.text = if (result.isSuccess) "隧道状态：未连接" else result.exceptionOrNull()?.message ?: "断开失败" } } } }
        buttons.addView(saveConnect, lp(false, 58, 210).withMargins(0, 0, 12, 0)); buttons.addView(disconnect, lp(false, 58, 150))
        screen.addView(buttons)
        screen.addView(label("WireGuard 配置只保存在本机应用存储中。连接前 Android 会显示系统 VPN 确认页。", 15, muted).withMargins(0, 18, 0, 0))
        replace(screen)
        saveConnect.requestFocus()
    }

    private fun connectVpn(value: String, status: TextView) {
        status.text = "正在连接 VPN…"
        vpn.connect(value) { result -> runOnUiThread { status.text = if (result.isSuccess) "隧道状态：已连接" else "连接失败：${result.exceptionOrNull()?.message ?: "未知错误"}" } }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VPN_REQUEST && resultCode == RESULT_OK) pendingVpnConfig?.let { value -> showSettings(); vpnStatusView?.let { connectVpn(value, it) } }
        if (requestCode == TROJAN_VPN_REQUEST) {
            if (resultCode == RESULT_OK) connectBuiltinTaiwanNode()
            else {
                builtinConnectInFlight = false
                trojanMessage = "内置节点：未获得 VPN 授权"
                trojanStatusView?.text = trojanMessage
            }
        }
        if (requestCode == PAIR_REQUEST && resultCode == RESULT_OK) {
            val profile = runCatching {
                val profiles = ServerProfiles(this)
                data?.getStringExtra(PairingActivity.EXTRA_PROFILE_ID)?.let { profiles.select(it) }
                profiles.selected()
            }.getOrNull()
            if (profile != null) {
                prefs.edit().putString(KEY_SERVER, profile.url).putString(KEY_USER_NAME, profile.username).apply()
                if (profile.token.isNotBlank()) {
                    api = EmbyApi(profile.url).apply {
                        accessToken = profile.token
                        userId = profile.userId
                        userName = profile.username
                    }
                    showHome()
                } else showLogin()
            } else showLogin()
        }
    }

    private fun replace(view: View) { root.removeAllViews(); root.addView(view, FrameLayout.LayoutParams(-1, -1)); view.isFocusableInTouchMode = true }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply { text = value; setTextColor(color); textSize = size.toFloat(); if (bold) typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER_VERTICAL }
    private fun input(hintText: String) = EditText(this).apply { hint = hintText; setHintTextColor(muted); setTextColor(this@MainActivity.text); textSize = 18f; setSingleLine(true); setPadding(dp(18), 0, dp(18), 0); setBackgroundColor(Color.rgb(20, 28, 40)) }
    private fun action(value: String, color: Int) = Button(this).apply { text = value; textSize = 18f; setTextColor(if (color == accent) Color.rgb(8, 18, 31) else this@MainActivity.text); isAllCaps = false; setBackgroundColor(color); isFocusable = true; minHeight = 0; stateListAnimator = null }
    private fun LinearLayout.vertical() = apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.horizontal() = apply { orientation = LinearLayout.HORIZONTAL }
    private fun size(value: Int): Int = if (value < 0) value else dp(value)
    private fun lp(match: Boolean, height: Int, width: Int = -1, weight: Float = 0f) = LinearLayout.LayoutParams(if (match) -1 else size(width), size(height), weight)
    private fun View.withMargins(l: Int, t: Int, r: Int, b: Int): View { (layoutParams as? ViewGroup.MarginLayoutParams)?.setMargins(dp(l), dp(t), dp(r), dp(b)); return this }
    private fun ViewGroup.LayoutParams.withMargins(l: Int, t: Int, r: Int, b: Int): ViewGroup.LayoutParams { (this as? ViewGroup.MarginLayoutParams)?.setMargins(dp(l), dp(t), dp(r), dp(b)); return this }

    companion object {
        private const val VPN_REQUEST = 700
        private const val PAIR_REQUEST = 701
        private const val TROJAN_VPN_REQUEST = 702
        private const val KEY_SERVER = "server"
        private const val KEY_TOKEN = "token"
        private const val KEY_USER_ID = "userId"
        private const val KEY_USER_NAME = "userName"
        private const val KEY_VPN_CONFIG = "vpnConfig"
    }
}
