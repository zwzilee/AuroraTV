package com.example.auroratv

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** App-facing controller for the isolated Android VpnService/libbox process. */
class TrojanProxyController(context: Context) {
    private val appContext = context.applicationContext
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val state = VpnStateChannel.Client(appContext)
    private val lock = Any()
    private var closed = false

    init { state.attach() }

    /** The Activity must launch this intent and call connect after RESULT_OK. */
    fun prepareIntent(): Intent? = VpnService.prepare(appContext)

    /** True when Android's active network is a VPN owned outside Aurora. */
    fun hasActiveExternalVpn(): Boolean {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val active = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(active) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        return !state.isAvailable() || !state.snapshot().running
    }

    fun connect(selected: TaiwanSubscription.TrojanNode, callback: (Result<Boolean>) -> Unit) =
        connect(listOf(selected), callback)

    /** Tries Taiwan nodes in subscription order, reporting a password-free final diagnostic. */
    fun connect(nodes: List<TaiwanSubscription.TrojanNode>, callback: (Result<Boolean>) -> Unit) {
        submit(callback) {
            require(nodes.isNotEmpty()) { "订阅中没有可用的台湾 Trojan 节点" }
            awaitStatusChannel()
            if (hasActiveExternalVpn()) error("检测到其他 VPN 正在连接；请先断开该 VPN")
            if (prepareIntent() != null) error("需要先完成 Android VPN 授权")

            val failures = mutableListOf<String>()
            for (selected in nodes) {
                var startRequested = false
                try {
                    validateNode(selected)
                    val current = state.snapshot()
                    if (current.running && current.node == selected.name) return@submit true
                    if (current.running || current.error != null) stopService()
                    state.reset()
                    val config = TaiwanSubscription.toSingBoxConfig(selected, appContext.packageName)
                    val request = java.util.UUID.randomUUID().toString()
                    val intent = VpnStateChannel.vpnIntent(appContext)
                        .putExtra(TrojanVpnService.EXTRA_CONFIG, config)
                        .putExtra(VpnStateChannel.EXTRA_NODE, selected.name)
                        .putExtra(VpnStateChannel.EXTRA_REQUEST, request)
                    if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent)
                    else appContext.startService(intent)
                    startRequested = true
                    state.attach()
                    val snapshot = awaitState(expected = true, CONNECT_TIMEOUT_MS, request)
                    if (isClosed()) return@submit false
                    if (snapshot?.running == true) return@submit true
                    failures += "${selected.name}: ${snapshot?.error ?: "连接超时"}"
                    stopService()
                } catch (error: Throwable) {
                    if (isClosed()) return@submit false
                    failures += "${selected.name}: ${diagnostic(error)}"
                    if (startRequested && !isClosed()) stopService()
                }
            }
            error("台湾节点均连接失败（${failures.joinToString("；")}）")
        }
    }

    fun disconnect(callback: (Result<Boolean>) -> Unit = {}) {
        submit(callback) {
            stopService()
            true
        }
    }

    fun isConnected(): Boolean = state.snapshot().running

    fun activeNodeName(): String? = state.snapshot().node

    /** Detaches this Activity's Binder client; the foreground VPN service remains running. */
    fun close() {
        val shouldClose = synchronized(lock) {
            if (closed) false else { closed = true; true }
        }
        if (!shouldClose) return
        state.close()
        executor.shutdown()
    }

    private fun validateNode(node: TaiwanSubscription.TrojanNode) {
        require(node.name.isNotBlank()) { "Trojan 节点名称为空" }
        require(node.server.isNotBlank()) { "Trojan 服务器为空" }
        require(node.port in 1..65535) { "Trojan 端口无效" }
        require(node.password.isNotBlank()) { "Trojan 节点凭据为空" }
    }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun awaitStatusChannel() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STATUS_BIND_TIMEOUT_MS)
        while (System.nanoTime() < deadline) {
            state.attach()
            if (state.isAvailable()) return
            Thread.sleep(POLL_INTERVAL_MS)
        }
        error("VPN 状态服务未响应")
    }

    private fun submit(callback: (Result<Boolean>) -> Unit, operation: () -> Boolean) {
        val accepted = synchronized(lock) { !closed }
        if (!accepted) {
            callback(Result.failure(IllegalStateException("Trojan 控制器已关闭")))
            return
        }
        try {
            executor.execute {
                val result = runCatching {
                    synchronized(lock) { check(!closed) { "Trojan 控制器已关闭" } }
                    operation()
                }
                runCatching { callback(result) }
            }
        } catch (_: RejectedExecutionException) {
            callback(Result.failure(IllegalStateException("Trojan 控制器已关闭")))
        }
    }

    private fun stopService() {
        val request = java.util.UUID.randomUUID().toString()
        val intent = VpnStateChannel.vpnIntent(appContext)
            .setAction(VpnStateChannel.ACTION_STOP)
            .putExtra(VpnStateChannel.EXTRA_REQUEST, request)
        if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent)
        else appContext.startService(intent)
        val stopped = awaitState(expected = false, DISCONNECT_TIMEOUT_MS, request)
        if (stopped == null || stopped.running || stopped.request != request) error("Trojan VPN 服务未确认断开")
    }

    private fun awaitState(expected: Boolean, timeoutMs: Long, request: String? = null): VpnStateChannel.Snapshot? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (isClosed()) return null
            val snapshot = state.snapshot()
            if (!state.isAvailable()) {
                if (snapshot.error != null) return snapshot
                Thread.sleep(POLL_INTERVAL_MS)
                continue
            }
            if (VpnLifecyclePolicy.matchesRequest(request, snapshot.request) &&
                (snapshot.error != null || snapshot.running == expected)) return snapshot
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return null
    }

    private fun diagnostic(error: Throwable): String = when (error) {
        is IllegalArgumentException -> "配置参数无效"
        is SecurityException -> "系统拒绝启动 VPN"
        else -> "${error::class.java.simpleName.ifBlank { "启动错误" }}"
    }

    companion object {
        private const val POLL_INTERVAL_MS = 100L
        private const val STATUS_BIND_TIMEOUT_MS = 2_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val DISCONNECT_TIMEOUT_MS = 5_000L
    }
}
