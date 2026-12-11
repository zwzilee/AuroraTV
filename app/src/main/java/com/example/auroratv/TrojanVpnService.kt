package com.example.auroratv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.NetworkInterface as JNetworkInterface
import java.util.concurrent.Executors

/** Android VpnService adapter for the embedded sing-box/libbox core. */
class TrojanVpnService : VpnService(), CommandServerHandler {
    private val executor = Executors.newSingleThreadExecutor()
    private val stateLock = Any()
    private val monitorLock = Any()
    private var commandServer: CommandServer? = null
    private var platform: Platform? = null
    private var activeConfig: String? = null
    private var activeNodeName: String? = null
    private var destroyed = false
    private var libboxInitialized = false
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultNetworkManager: ConnectivityManager? = null
    private var defaultNetworkListener: InterfaceUpdateListener? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(stateLock) { destroyed = false }
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, notification("正在启动台湾节点"))
    }

    /** Native code is initialized only here, in the separate :vpn process. */
    private fun ensureLibbox() {
        if (libboxInitialized) return
        val base = java.io.File(filesDir, "libbox").apply { mkdirs() }
        val work = java.io.File(base, "work").apply { mkdirs() }
        val temp = java.io.File(cacheDir, "libbox").apply { mkdirs() }
        Libbox.setLocale(java.util.Locale.getDefault().toLanguageTag())
        Libbox.setDefaultAppId(packageName)
        Libbox.setup(SetupOptions().apply {
            setBasePath(base.absolutePath)
            setWorkingPath(work.absolutePath)
            setTempPath(temp.absolutePath)
            setFixAndroidStack(true)
            setLogMaxLines(100)
            setDebug(false)
        })
        libboxInitialized = true
    }

    private fun enqueue(task: () -> Unit) {
        try { executor.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) {
            publishState(false, lastError)
        }
    }

    private fun publishState(isRunning: Boolean, error: String? = lastError) {
        running = isRunning
        lastError = error
        VpnStateChannel.publish(VpnStateChannel.Snapshot(isRunning, error, activeNodeName))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = intent?.getStringExtra(EXTRA_CONFIG)
        if (config.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        activeConfig = config
        activeNodeName = intent.getStringExtra(VpnStateChannel.EXTRA_NODE)
        publishState(false, null)
        enqueue { startCore(config) }
        return START_STICKY
    }

    private fun startCore(config: String) {
        stopCore()
        var server: CommandServer? = null
        try {
            synchronized(stateLock) {
                check(!destroyed) { "VPN 服务已销毁" }
                ensureLibbox()
                val adapter = Platform(this)
                server = CommandServer(this, adapter)
                commandServer = server
                platform = adapter
                lastError = null
            }
            server!!.checkConfig(config)
            server!!.start()
            server!!.startOrReloadService(config, io.nekohasekai.libbox.OverrideOptions())
            synchronized(stateLock) {
                if (commandServer !== server || destroyed) {
                    throw IllegalStateException("VPN 服务在启动期间已停止")
                }
                publishState(true, null)
            }
            updateNotification("台湾节点隧道已启动")
        } catch (error: Throwable) {
            val message = sanitizeError(error)
            Log.e(TAG, "libbox start failed: $message")
            synchronized(stateLock) {
                publishState(false, message)
                if (commandServer === server) {
                    commandServer = null
                    platform = null
                }
            }
            runCatching { server?.closeService() }
            runCatching { server?.close() }
            stopSelf()
        }
    }

    private fun stopCore() {
        val server = synchronized(stateLock) {
            publishState(false, lastError)
            commandServer.also {
                commandServer = null
                platform = null
            }
        }
        closeDefaultInterfaceMonitor()
        runCatching { server?.closeService() }
        runCatching { server?.close() }
    }

    override fun onDestroy() {
        synchronized(stateLock) { destroyed = true }
        publishState(false, lastError)
        enqueue { stopCore() }
        executor.shutdown()
        super.onDestroy()
    }

    override fun onRevoke() {
        synchronized(stateLock) { destroyed = true }
        publishState(false, lastError)
        enqueue { stopCore(); stopSelf() }
        super.onRevoke()
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun serviceReload() {
        val config = activeConfig ?: return
        enqueue { startCore(config) }
    }

    override fun serviceStop() {
        synchronized(stateLock) { destroyed = true }
        publishState(false, lastError)
        enqueue { stopCore(); stopSelf() }
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) = Unit

    override fun writeDebugMessage(message: String?) = Unit

    private fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener == null) return
        closeDefaultInterfaceMonitor()
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = publishDefaultInterface(manager, network)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                publishDefaultInterface(manager, network, capabilities)
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                publishDefaultInterface(manager, network, manager.getNetworkCapabilities(network), linkProperties)
            override fun onLost(network: Network) {
                val current = manager.activeNetwork ?: return
                publishDefaultInterface(manager, current)
            }
        }
        try {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                callback,
            )
            synchronized(monitorLock) {
                defaultNetworkManager = manager
                defaultNetworkCallback = callback
                defaultNetworkListener = listener
            }
            manager.activeNetwork?.let { publishDefaultInterface(manager, it) }
        } catch (error: Throwable) {
            runCatching { manager.unregisterNetworkCallback(callback) }
            throw error
        }
    }

    private fun closeDefaultInterfaceMonitor() {
        val (manager, callback) = synchronized(monitorLock) {
            val result = defaultNetworkManager to defaultNetworkCallback
            defaultNetworkManager = null
            defaultNetworkCallback = null
            defaultNetworkListener = null
            result
        }
        if (manager != null && callback != null) runCatching { manager.unregisterNetworkCallback(callback) }
    }

    private fun publishDefaultInterface(
        manager: ConnectivityManager,
        network: Network,
        capabilities: NetworkCapabilities? = manager.getNetworkCapabilities(network),
        properties: LinkProperties? = manager.getLinkProperties(network),
    ) {
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
        val name = properties?.interfaceName ?: return
        val index = runCatching { JNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        if (index < 0) return
        val listener = synchronized(monitorLock) { defaultNetworkListener } ?: return
        val expensive = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        // Android has no direct Low Data Mode equivalent; constrained is false.
        runCatching { listener.updateDefaultInterface(name, index, expensive, false) }
    }

    private fun sanitizeError(error: Throwable): String = "VPN 内核启动失败（${error::class.java.simpleName}）"

    private fun notification(text: String): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_launcher)
        .setContentTitle("Aurora TV")
        .setContentText(text)
        .setOngoing(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(text))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Aurora TV VPN", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private class Platform(private val vpn: TrojanVpnService) : PlatformInterface {
        override fun autoDetectInterfaceControl(fd: Int) {
            if (!vpn.protect(fd)) throw IllegalStateException("无法保护上游连接")
        }

        override fun clearDNSCache() = Unit

        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) = vpn.closeDefaultInterfaceMonitor()

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String?,
            sourcePort: Int,
            destinationAddress: String?,
            destinationPort: Int,
        ): ConnectionOwner = throw UnsupportedOperationException("Aurora TV 未启用进程识别")

        override fun getInterfaces(): NetworkInterfaceIterator = InterfaceIterator(readInterfaces().iterator())

        override fun includeAllNetworks(): Boolean = false

        override fun localDNSTransport(): LocalDNSTransport? = null

        override fun openTun(options: TunOptions): Int {
            val builder = vpn.Builder()
                .setSession("Aurora TV")
                .setMtu(options.getMTU().takeIf { it > 0 } ?: 1500)
                .addAddress("172.19.0.1", 30)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .setBlocking(false)
            builder.addAllowedApplication(vpn.packageName)
            val descriptor = builder.establish() ?: throw IllegalStateException("系统未建立 TUN")
            // detachFd transfers ownership to sing-tun/libbox; no ParcelFileDescriptor is retained.
            return descriptor.detachFd()
        }

        override fun readWIFIState(): WIFIState? = null

        override fun sendNotification(notification: io.nekohasekai.libbox.Notification) = Unit

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) = vpn.startDefaultInterfaceMonitor(listener)

        override fun systemCertificates(): StringIterator = EmptyStrings

        override fun underNetworkExtension(): Boolean = false

        override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

        override fun useProcFS(): Boolean = false

        private fun readInterfaces(): List<io.nekohasekai.libbox.NetworkInterface> {
            val result = mutableListOf<io.nekohasekai.libbox.NetworkInterface>()
            val all = runCatching { JNetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return result
            while (all.hasMoreElements()) {
                val source = all.nextElement()
                if (!runCatching { source.isUp }.getOrDefault(false)) continue
                val item = io.nekohasekai.libbox.NetworkInterface().apply {
                    name = source.name
                    index = source.index
                    setMTU(runCatching { source.mtu }.getOrDefault(1500))
                    addresses = StringArray(source.interfaceAddresses.mapNotNull { address ->
                        address.address.hostAddress?.let { "$it/${address.networkPrefixLength}" }
                    })
                    setDNSServer(EmptyStrings)
                    metered = false
                    type = Libbox.InterfaceTypeOther
                    flags = 0
                }
                result += item
            }
            return result
        }
    }

    private class InterfaceIterator(private val iterator: Iterator<io.nekohasekai.libbox.NetworkInterface>) : NetworkInterfaceIterator {
        override fun hasNext(): Boolean = iterator.hasNext()
        override fun next(): io.nekohasekai.libbox.NetworkInterface = iterator.next()
    }

    private class StringArray(values: List<String>) : StringIterator {
        private val items = values.toList()
        private var index = 0
        override fun len(): Int = items.size
        override fun hasNext(): Boolean = index < items.size
        override fun next(): String = items[index++]
    }

    private object EmptyStrings : StringIterator {
        override fun len(): Int = 0
        override fun hasNext(): Boolean = false
        override fun next(): String = throw NoSuchElementException()
    }

    companion object {
        const val EXTRA_CONFIG = "sing_box_config"
        private const val TAG = "AuroraTrojanVpn"
        private const val CHANNEL_ID = "aurora-trojan-vpn"
        private const val NOTIFICATION_ID = 1401
        @Volatile var running: Boolean = false
            private set
        @Volatile var lastError: String? = null
            private set
    }
}
