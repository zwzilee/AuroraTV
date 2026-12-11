package com.example.auroratv

import android.content.Context
import android.content.Intent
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
    private var activeName: String? = null
    private var closed = false

    init { state.attach() }

    /** The Activity must launch this intent and call connect after RESULT_OK. */
    fun prepareIntent(): Intent? = VpnService.prepare(appContext)

    fun connect(selected: TaiwanSubscription.TrojanNode, callback: (Result<Boolean>) -> Unit) {
        submit(callback) {
            require(selected.name.isNotBlank()) { "Trojan 节点名称为空" }
            require(selected.server.isNotBlank()) { "Trojan 服务器为空" }
            require(selected.port in 1..65535) { "Trojan 端口无效" }
            if (prepareIntent() != null) error("需要先完成 Android VPN 授权")
            val current = state.snapshot()
            if (current.running && current.node == selected.name) return@submit true
            if (current.running) stopService()
            state.reset()
            val config = TaiwanSubscription.toSingBoxConfig(selected, appContext.packageName)
            val intent = VpnStateChannel.vpnIntent(appContext)
                .putExtra(TrojanVpnService.EXTRA_CONFIG, config)
                .putExtra(VpnStateChannel.EXTRA_NODE, selected.name)
            if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent) else appContext.startService(intent)
            state.attach()
            awaitState(expected = true, CONNECT_TIMEOUT_MS)?.let { snapshot ->
                if (snapshot.running) {
                    synchronized(lock) { activeName = selected.name }
                    return@submit true
                }
                error(snapshot.error ?: "VPN 核心未能建立 TUN 服务")
            }
            error(state.snapshot().error ?: "VPN 核心连接超时")
        }
    }

    fun disconnect(callback: (Result<Boolean>) -> Unit = {}) {
        submit(callback) {
            stopService()
            synchronized(lock) { activeName = null }
            true
        }
    }

    fun isConnected(): Boolean = state.snapshot().running

    fun activeNodeName(): String? = state.snapshot().node ?: synchronized(lock) { activeName }

    fun close() {
        val shouldClose = synchronized(lock) {
            if (closed) false else { closed = true; true }
        }
        if (!shouldClose) return
        try {
            executor.execute {
                runCatching { stopService() }
                state.close()
            }
            executor.shutdown()
        } catch (_: RejectedExecutionException) {
            state.close()
        }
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
        val current = state.snapshot()
        if (!current.running) return
        appContext.stopService(VpnStateChannel.vpnIntent(appContext))
        val stopped = awaitState(expected = false, DISCONNECT_TIMEOUT_MS)
        if (stopped == null || stopped.running) error("Trojan VPN 服务未能停止")
        state.reset()
    }

    private fun awaitState(expected: Boolean, timeoutMs: Long): VpnStateChannel.Snapshot? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val snapshot = state.snapshot()
            if (snapshot.running == expected || snapshot.error != null) return snapshot
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return null
    }

    companion object {
        private const val POLL_INTERVAL_MS = 100L
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val DISCONNECT_TIMEOUT_MS = 5_000L
    }
}
