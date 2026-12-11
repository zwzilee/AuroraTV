package com.example.auroratv

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** App-facing controller for the in-process Android VpnService/libbox tunnel. */
class TrojanProxyController(context: Context? = null) {
    private val appContext = (context ?: resolveApplicationContext()).applicationContext
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private var activeName: String? = null
    private var closed = false

    /** The Activity must launch this intent and call connect after RESULT_OK. */
    fun prepareIntent(): Intent? = VpnService.prepare(appContext)

    fun connect(selected: TaiwanSubscription.TrojanNode, callback: (Result<Boolean>) -> Unit) {
        executor.execute {
            try {
                synchronized(lock) { check(!closed) { "Trojan 控制器已关闭" } }
                require(selected.name.isNotBlank()) { "Trojan 节点名称为空" }
                require(selected.server.isNotBlank()) { "Trojan 服务器为空" }
                require(selected.password.isNotBlank()) { "Trojan 密码为空" }
                require(selected.port in 1..65535) { "Trojan 端口无效" }
                if (prepareIntent() != null) throw IllegalStateException("需要先完成 Android VPN 授权")
                if (isConnected() && activeNodeName() == selected.name) {
                    callback(Result.success(true))
                    return@execute
                }
                if (isConnected()) {
                    appContext.stopService(Intent(appContext, TrojanVpnService::class.java))
                    if (!awaitRunning(false, DISCONNECT_TIMEOUT_MS)) {
                        throw IllegalStateException("旧的 Trojan VPN 服务未能停止")
                    }
                }
                val config = TaiwanSubscription.toSingBoxConfig(selected, appContext.packageName)
                val intent = Intent(appContext, TrojanVpnService::class.java)
                    .putExtra(TrojanVpnService.EXTRA_CONFIG, config)
                if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent) else appContext.startService(intent)
                if (!awaitRunning(true, CONNECT_TIMEOUT_MS)) {
                    throw IllegalStateException(
                        TrojanVpnService.lastError ?: "libbox 未能建立真实 TUN 服务",
                    )
                }
                synchronized(lock) { activeName = selected.name }
                callback(Result.success(true))
            } catch (error: Throwable) {
                callback(Result.failure(error))
            }
        }
    }

    fun disconnect(callback: (Result<Boolean>) -> Unit = {}) {
        executor.execute {
            try {
                if (!TrojanVpnService.running) {
                    synchronized(lock) { activeName = null }
                    callback(Result.success(true))
                    return@execute
                }
                appContext.stopService(Intent(appContext, TrojanVpnService::class.java))
                if (!awaitRunning(false, DISCONNECT_TIMEOUT_MS)) {
                    throw IllegalStateException("Trojan VPN 服务未能停止")
                }
                synchronized(lock) { activeName = null }
                callback(Result.success(true))
            } catch (error: Throwable) {
                callback(Result.failure(error))
            }
        }
    }

    fun isConnected(): Boolean = TrojanVpnService.running

    fun activeNodeName(): String? = synchronized(lock) {
        activeName?.takeIf { TrojanVpnService.running }
    }

    fun close() {
        val shouldClose = synchronized(lock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (shouldClose) disconnect { executor.shutdownNow() }
    }

    private fun awaitRunning(expected: Boolean, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (TrojanVpnService.running == expected) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return TrojanVpnService.running == expected
    }

    private fun resolveApplicationContext(): Context {
        val application = runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .invoke(null) as? android.app.Application
        }.getOrNull()
        return application ?: throw IllegalStateException("应用上下文尚未初始化")
    }

    companion object {
        private const val POLL_INTERVAL_MS = 100L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_TIMEOUT_MS = 5_000L
    }
}
