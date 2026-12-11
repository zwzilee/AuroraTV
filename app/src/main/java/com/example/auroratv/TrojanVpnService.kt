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
    private val lifecycle = VpnLifecyclePolicy()
    private var tunDescriptor: android.os.ParcelFileDescriptor? = null
    private var commandServer: CommandServer? = null
    private var platform: Platform? = null
    private var activeConfig: String? = null
    private var activeNodeName: String? = null
    private var activeRequest: String? = null
    private var destroyed = false
    private var libboxInitialized = false
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultNetworkManager: ConnectivityManager? = null
    private var defaultNetworkListener: InterfaceUpdateListener? = null
    private val candidateNetworks = linkedMapOf<Network, NetworkCapabilities>()
    private var selectedUnderlyingNetwork: Network? = null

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
        VpnStateChannel.publish(VpnStateChannel.Snapshot(isRunning, error, activeNodeName, activeRequest))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == VpnStateChannel.ACTION_STOP) {
            val request = intent.getStringExtra(VpnStateChannel.EXTRA_REQUEST)
            lifecycle.stop()
            enqueue {
                stopCore(clearNode = true)
                activeRequest = request
                publishState(false, null)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        val config = intent?.getStringExtra(EXTRA_CONFIG)
        if (config.isNullOrBlank()) {
            lastError = "启动请求缺少 VPN 配置"
            publishState(false, lastError)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        activeConfig = config
        activeNodeName = intent.getStringExtra(VpnStateChannel.EXTRA_NODE)
        activeRequest = intent.getStringExtra(VpnStateChannel.EXTRA_REQUEST)
        publishState(false, null)
        val generation = lifecycle.start()
        enqueue { if (lifecycle.isCurrent(generation)) startCore(config, generation) }
        return START_NOT_STICKY
    }

    private fun startCore(config: String, generation: Long) {
        stopCore(clearNode = false)
        var server: CommandServer? = null
        var stage = "初始化内核"
        try {
            synchronized(stateLock) {
                check(!destroyed && lifecycle.isCurrent(generation)) { "VPN 服务已停止" }
                ensureLibbox()
                val adapter = Platform(this)
                server = CommandServer(this, adapter)
                commandServer = server
                platform = adapter
                lastError = null
            }
            stage = "检查配置"
            server!!.checkConfig(config)
            stage = "启动命令服务"
            server!!.start()
            stage = "建立 TUN 与代理核心"
            server!!.startOrReloadService(config, io.nekohasekai.libbox.OverrideOptions())
            synchronized(stateLock) {
                if (commandServer !== server || destroyed || !lifecycle.isCurrent(generation)) {
                    throw IllegalStateException("VPN 服务在启动期间已停止")
                }
                publishState(true, null)
            }
            updateNotification("台湾节点隧道已启动")
        } catch (error: Throwable) {
            val message = sanitizeError(error, stage)
            Log.e(TAG, "$message (${error::class.java.simpleName})")
            synchronized(stateLock) {
                if (commandServer === server) {
                    commandServer = null
                    platform = null
                }
            }
            runCatching { server?.closeService() }
            runCatching { server?.close() }
            closeTunDescriptor()
            synchronized(stateLock) { publishState(false, message) }
            stopSelf()
        }
    }

    private fun stopCore(clearNode: Boolean = false) {
        val server = synchronized(stateLock) {
            commandServer.also {
                commandServer = null
                platform = null
            }
        }
        closeDefaultInterfaceMonitor()
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        closeTunDescriptor()
        synchronized(stateLock) {
            if (clearNode) {
                activeConfig = null
                activeNodeName = null
                activeRequest = null
                publishState(false, lastError)
            } else {
                publishState(false, lastError)
            }
        }
    }

    override fun onDestroy() {
        synchronized(stateLock) { destroyed = true }
        lifecycle.stop()
        enqueue { stopCore(clearNode = true) }
        executor.shutdown()
        super.onDestroy()
    }

    override fun onRevoke() {
        synchronized(stateLock) { destroyed = true }
        lifecycle.stop()
        enqueue { stopCore(clearNode = true); stopSelf() }
        super.onRevoke()
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun serviceReload() {
        val config = activeConfig ?: return
        val generation = lifecycle.start()
        enqueue { if (lifecycle.isCurrent(generation)) startCore(config, generation) }
    }

    override fun serviceStop() {
        lifecycle.stop()
        enqueue {
            stopCore(clearNode = true)
            updateNotification("VPN 已断开")
        }
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) = Unit

    override fun writeDebugMessage(message: String?) = Unit

    private fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener == null) return
        closeDefaultInterfaceMonitor()
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                manager.getNetworkCapabilities(network)?.let { updateCandidate(network, it) }
                publishBestUnderlying(manager)
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                updateCandidate(network, capabilities)
                publishBestUnderlying(manager)
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = publishBestUnderlying(manager)
            override fun onLost(network: Network) {
                synchronized(monitorLock) { candidateNetworks.remove(network) }
                publishBestUnderlying(manager)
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
            manager.allNetworks.forEach { network ->
                manager.getNetworkCapabilities(network)?.let { updateCandidate(network, it) }
            }
            publishBestUnderlying(manager)
        } catch (error: Throwable) {
            runCatching { manager.unregisterNetworkCallback(callback) }
            throw error
        }
    }

    private fun updateCandidate(network: Network, capabilities: NetworkCapabilities) {
        synchronized(monitorLock) {
            if (VpnLifecyclePolicy.isPhysicalInternet(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) {
                candidateNetworks[network] = capabilities
            } else {
                candidateNetworks.remove(network)
            }
        }
    }

    private fun closeDefaultInterfaceMonitor() {
        val (manager, callback) = synchronized(monitorLock) {
            val result = defaultNetworkManager to defaultNetworkCallback
            defaultNetworkManager = null
            defaultNetworkCallback = null
            defaultNetworkListener = null
            candidateNetworks.clear()
            selectedUnderlyingNetwork = null
            result
        }
        if (manager != null && callback != null) runCatching { manager.unregisterNetworkCallback(callback) }
        runCatching { setUnderlyingNetworks(null) }
    }

    private fun publishBestUnderlying(manager: ConnectivityManager) {
        val active = manager.activeNetwork
        val candidate = synchronized(monitorLock) {
            val available = candidateNetworks.entries.toList()
            val activePhysical = available.firstOrNull { it.key == active }
            activePhysical ?: available.maxByOrNull { (_, capabilities) ->
                var score = 0
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 100
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) score += 20
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score += 40
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 30
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 10
                score
            }.also { if (it == null) selectedUnderlyingNetwork = null }
        }
        if (candidate == null) {
            runCatching { setUnderlyingNetworks(null) }
            val listener = synchronized(monitorLock) { defaultNetworkListener }
            runCatching { listener?.updateDefaultInterface("", -1, false, false) }
            return
        }
        val network = candidate.key
        val capabilities = candidate.value
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        val properties = manager.getLinkProperties(network) ?: return
        val name = properties.interfaceName ?: return
        val index = runCatching { JNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        if (index < 0) return
        val listener = synchronized(monitorLock) {
            selectedUnderlyingNetwork = network
            defaultNetworkListener
        } ?: return
        runCatching { setUnderlyingNetworks(arrayOf(network)) }
        val metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        // Callback candidates exclude VPNs; the active VPN itself is never sent to libbox as its egress.
        runCatching { listener.updateDefaultInterface(name, index, metered, false) }
    }

    private fun sanitizeError(error: Throwable, stage: String): String {
        val kind = when (error) {
            is SecurityException -> "系统权限错误"
            is IllegalArgumentException -> "配置格式错误"
            else -> error::class.java.simpleName.ifBlank { "未知错误" }
        }
        return "$stage 失败：$kind"
    }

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

    private fun closeTunDescriptor() {
        val descriptor = synchronized(stateLock) { tunDescriptor.also { tunDescriptor = null } }
        runCatching { descriptor?.close() }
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
                .setBlocking(false)
            val ipv4 = options.getInet4Address()
            while (ipv4.hasNext()) {
                val prefix = ipv4.next()
                builder.addAddress(prefix.address(), prefix.prefix())
            }
            val ipv6 = options.getInet6Address()
            while (ipv6.hasNext()) {
                val prefix = ipv6.next()
                builder.addAddress(prefix.address(), prefix.prefix())
            }
            if (options.getAutoRoute()) {
                val routes4 = options.getInet4RouteRange()
                while (routes4.hasNext()) {
                    val prefix = routes4.next()
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
                val routes6 = options.getInet6RouteRange()
                while (routes6.hasNext()) {
                    val prefix = routes6.next()
                    builder.addRoute(prefix.address(), prefix.prefix())
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val excluded4 = options.getInet4RouteExcludeAddress()
                    while (excluded4.hasNext()) {
                        val prefix = excluded4.next()
                        builder.excludeRoute(android.net.IpPrefix(java.net.InetAddress.getByName(prefix.address().substringBefore('%')), prefix.prefix()))
                    }
                    val excluded6 = options.getInet6RouteExcludeAddress()
                    while (excluded6.hasNext()) {
                        val prefix = excluded6.next()
                        builder.excludeRoute(android.net.IpPrefix(java.net.InetAddress.getByName(prefix.address().substringBefore('%')), prefix.prefix()))
                    }
                }
                val dns = options.getDNSServerAddress()?.value?.takeIf { it.isNotBlank() }
                if (dns != null) builder.addDnsServer(dns)
            }
            val includes = options.getIncludePackage()
            var includedAny = false
            while (includes.hasNext()) {
                builder.addAllowedApplication(includes.next())
                includedAny = true
            }
            if (!includedAny) builder.addAllowedApplication(vpn.packageName)
            val excludes = options.getExcludePackage()
            while (excludes.hasNext()) builder.addDisallowedApplication(excludes.next())

            val descriptor = builder.establish() ?: throw IllegalStateException("系统未建立 TUN")
            synchronized(vpn.stateLock) {
                vpn.tunDescriptor?.close()
                vpn.tunDescriptor = descriptor
            }
            // Keep this ParcelFileDescriptor open: libbox duplicates the raw fd for its TUN;
            // closing the owner after core shutdown releases Android's VPN route and interface.
            return descriptor.fd
        }

        override fun readWIFIState(): WIFIState? = null

        override fun sendNotification(notification: io.nekohasekai.libbox.Notification) = Unit

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) = vpn.startDefaultInterfaceMonitor(listener)

        override fun systemCertificates(): StringIterator = EmptyStrings

        override fun underNetworkExtension(): Boolean = false

        override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

        override fun useProcFS(): Boolean = false

        private fun readInterfaces(): List<io.nekohasekai.libbox.NetworkInterface> {
            val manager = vpn.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val systemInterfaces = runCatching { java.util.Collections.list(JNetworkInterface.getNetworkInterfaces()) }
                .getOrDefault(emptyList()).associateBy { it.name }
            return manager.allNetworks.mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!VpnLifecyclePolicy.isPhysicalInternet(
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    )) return@mapNotNull null
                val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
                val source = properties.interfaceName?.let(systemInterfaces::get) ?: return@mapNotNull null
                if (!runCatching { source.isUp }.getOrDefault(false)) return@mapNotNull null
                io.nekohasekai.libbox.NetworkInterface().apply {
                    name = source.name
                    index = source.index
                    setMTU(runCatching { source.mtu }.getOrDefault(1500))
                    addresses = StringArray(source.interfaceAddresses.mapNotNull { address ->
                        address.address.hostAddress?.substringBefore('%')?.let { "$it/${address.networkPrefixLength}" }
                    })
                    setDNSServer(StringArray(properties.dnsServers.mapNotNull { it.hostAddress }))
                    metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    type = when {
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                        else -> Libbox.InterfaceTypeOther
                    }
                    flags = if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) 0x1 or 0x40 else 0
                }
            }.distinctBy { it.name }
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
