package com.example.auroratv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/** TV-side QR pairing screen. The phone never supplies a credential; login remains on TV. */
class PairingActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var addressView: TextView
    private lateinit var statusView: TextView
    private lateinit var qrView: ImageView
    private var server: PhonePairingServer? = null
    private var confirmation: AlertDialog? = null
    private var pendingResponse: ((PhonePairingServer.PairingDecision) -> Unit)? = null
    private var generation = 0L
    private var visible = false
    private val finishing = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 13, 20)
        window.navigationBarColor = Color.rgb(9, 13, 20)
        buildView()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        if (!finishing.get()) startPairingServer()
    }

    override fun onStop() {
        visible = false
        stopPairingServer()
        super.onStop()
    }

    private fun buildView() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(48), dp(30), dp(48), dp(24))
            setBackgroundColor(Color.rgb(9, 13, 20))
        }
        root.addView(text("手机扫码新增 Emby 服务器", 30, Color.rgb(243, 246, 252), true), lp(-1, 52))
        root.addView(text("用手机浏览器打开二维码，填写服务器 URL 和用户名。密码只在电视上登录。", 17, Color.rgb(169, 181, 199)).apply {
            gravity = Gravity.CENTER
        }, lp(-1, 55))
        qrView = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "手机扫码地址二维码"
        }
        root.addView(qrView, lp(260, 260).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addressView = text("正在启动配对服务…", 18, Color.rgb(138, 180, 248)).apply {
            gravity = Gravity.CENTER
            isFocusable = true
        }
        root.addView(addressView, lp(-1, 48))
        statusView = text("等待手机提交配置", 17, Color.rgb(169, 181, 199)).apply { gravity = Gravity.CENTER }
        root.addView(statusView, lp(-1, 40))
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val refresh = action("刷新二维码").apply {
            contentDescription = "刷新二维码"
            setOnClickListener { restartPairingServer() }
        }
        val cancel = action("取消").apply {
            contentDescription = "取消手机配对"
            setOnClickListener { finishCancelled() }
        }
        buttons.addView(refresh, lp(190, 58).apply { setMargins(0, 0, dp(14), 0) })
        buttons.addView(cancel, lp(150, 58))
        root.addView(buttons, lp(-1, 70))
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(9, 13, 20)); addView(root) })
        refresh.requestFocus()
    }

    private fun startPairingServer() {
        val currentGeneration = ++generation
        try {
            val pairingServer = PhonePairingServer.forAddress(findLanAddress(), PhonePairingServer.PairingHandler { request, respond ->
                runOnUiThread {
                    if (!isCurrent(currentGeneration)) {
                        respond(PhonePairingServer.PairingDecision.Cancelled)
                        return@runOnUiThread
                    }
                    statusView.text = "手机已提交配置，等待电视确认"
                    pendingResponse = respond
                    confirmation = AlertDialog.Builder(this)
                        .setTitle("确认新增 Emby 服务器")
                        .setMessage("服务器：${request.serverUrl}\n用户名：${request.username}\n\n确认后保存配置，并返回电视登录。")
                        .setCancelable(false)
                        .setNegativeButton("取消") { _, _ ->
                            pendingResponse = null
                            confirmation = null
                            if (isCurrent(currentGeneration)) statusView.text = "已取消本次配置，请刷新二维码重试"
                            respond(PhonePairingServer.PairingDecision.Cancelled)
                        }
                        .setPositiveButton("确认保存") { _, _ ->
                            pendingResponse = null
                            confirmation = null
                            if (!isCurrent(currentGeneration)) {
                                respond(PhonePairingServer.PairingDecision.Cancelled)
                            } else {
                                try {
                                    val profiles = ServerProfiles(this)
                                    val saved = profiles.save(Profile("", request.username, request.serverUrl, request.username))
                                    profiles.select(saved.id)
                                    statusView.text = "已保存，正在返回电视登录"
                                    respond(PhonePairingServer.PairingDecision.Accepted(saved))
                                    setResult(RESULT_OK, Intent().putExtra(EXTRA_PROFILE_ID, saved.id))
                                    finishing.set(true)
                                    window.decorView.postDelayed({ if (!isFinishing) finish() }, 150L)
                                } catch (error: Exception) {
                                    statusView.text = error.message ?: "保存失败"
                                    respond(PhonePairingServer.PairingDecision.Rejected(error.message ?: "保存失败"))
                                }
                            }
                        }
                        .show()
                }
            })
            server = pairingServer
            val info = pairingServer.start()
            addressView.text = info.url.substringBefore('#')
            qrView.setImageBitmap(makeQr(info.url))
            statusView.text = "等待手机提交配置（5 分钟内有效）"
        } catch (error: Exception) {
            stopPairingServer()
            addressView.text = error.message ?: "找不到局域网 IPv4 地址"
            statusView.text = "请连接到私有局域网后重试"
        }
    }

    private fun isCurrent(requestGeneration: Long): Boolean =
        visible && !isFinishing && !isDestroyed && !finishing.get() && generation == requestGeneration

    private fun stopPairingServer() {
        generation++
        pendingResponse?.invoke(PhonePairingServer.PairingDecision.Cancelled)
        pendingResponse = null
        confirmation?.dismiss()
        confirmation = null
        server?.stop()
        server = null
        qrView.setImageDrawable(null)
    }

    private fun restartPairingServer() {
        if (!visible || finishing.get()) return
        stopPairingServer()
        startPairingServer()
    }

    private fun finishCancelled() {
        if (finishing.compareAndSet(false, true)) {
            stopPairingServer()
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onDestroy() {
        stopPairingServer()
        super.onDestroy()
    }

    private fun findLanAddress(): Inet4Address {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val networks = connectivity.allNetworks.sortedBy { if (it == connectivity.activeNetwork) 0 else 1 }
        for (network in networks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val links = connectivity.getLinkProperties(network) ?: continue
            val address = links.linkAddresses.map { it.address }.firstOrNull { PhonePairingServer.isPrivateLanIpv4(it) }
            if (address is Inet4Address) return address
        }
        throw IOException("未找到 Wi-Fi 或以太网的私有 IPv4 地址")
    }

    private fun makeQr(value: String): Bitmap {
        val matrix = MultiFormatWriter().encode(value, BarcodeFormat.QR_CODE, QR_SIZE, QR_SIZE)
        val pixels = IntArray(QR_SIZE * QR_SIZE)
        for (y in 0 until QR_SIZE) for (x in 0 until QR_SIZE) {
            pixels[y * QR_SIZE + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, QR_SIZE, QR_SIZE, Bitmap.Config.ARGB_8888)
    }

    private fun action(value: String) = Button(this).apply {
        text = value
        textSize = 18f
        isAllCaps = false
        setTextColor(Color.rgb(243, 246, 252))
        setBackgroundColor(Color.rgb(34, 45, 61))
        isFocusable = true
        stateListAnimator = null
        minHeight = 0
    }

    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun lp(width: Int, height: Int) = LinearLayout.LayoutParams(if (width < 0) width else dp(width), if (height < 0) height else dp(height))
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_PROFILE_ID = "profile_id"
        private const val QR_SIZE = 640
    }
}
