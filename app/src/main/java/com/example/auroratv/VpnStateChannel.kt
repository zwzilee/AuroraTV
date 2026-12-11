package com.example.auroratv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process

/** Small Binder-only status protocol; this file never loads the native VPN classes. */
internal object VpnStateChannel {
    const val ACTION = "com.example.auroratv.VPN_STATUS"
    const val ACTION_STOP = "com.example.auroratv.VPN_STOP"
    const val EXTRA_CONFIG = "sing_box_config"
    const val EXTRA_NODE = "node_name"
    const val EXTRA_REQUEST = "request_id"
    private const val DESCRIPTOR = "com.example.auroratv.VpnStatus.v1"
    private const val STATUS = IBinder.FIRST_CALL_TRANSACTION

    data class Snapshot(val running: Boolean = false, val error: String? = null, val node: String? = null, val request: String? = null)
    @Volatile var current = Snapshot()
        private set

    fun publish(snapshot: Snapshot) { current = snapshot }

    class StatusBinder(private val read: () -> Snapshot) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == STATUS) {
                check(Binder.getCallingUid() == Process.myUid()) { "Invalid status caller" }
                data.enforceInterface(DESCRIPTOR)
                val state = read()
                reply?.writeNoException()
                reply?.writeInt(if (state.running) 1 else 0)
                reply?.writeString(state.error)
                reply?.writeString(state.node)
                reply?.writeString(state.request)
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    fun vpnIntent(context: Context): Intent = Intent().setClassName(
        context.packageName, "${context.packageName}.TrojanVpnService"
    )

    fun statusIntent(context: Context): Intent = Intent().setClassName(
        context.packageName, "${context.packageName}.VpnStatusService"
    )

    class Client(private val context: Context) : ServiceConnection {
        private val lock = Any()
        @Volatile private var remote: IBinder? = null
        @Volatile private var failure: String? = null
        private var bound = false
        private var closed = false

        fun attach() = synchronized(lock) {
            if (closed || bound) return@synchronized
            bound = runCatching {
                context.bindService(statusIntent(context).setAction(ACTION), this, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        }

        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(lock) {
                if (closed) return
                remote = service
                failure = null
            }
            runCatching {
                service?.linkToDeath({
                    remote = null
                    failure = "VPN 进程已退出，请重试连接"
                }, 0)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remote = null
            failure = "VPN 进程已退出，请重试连接"
        }

        override fun onBindingDied(name: ComponentName?) { closeBinding(); failure = "VPN 绑定已失效，请重试连接" }
        override fun onNullBinding(name: ComponentName?) { closeBinding(); failure = "VPN 状态服务未就绪" }

        fun isAvailable(): Boolean = remote?.isBinderAlive == true

        fun snapshot(): Snapshot {
            attach()
            val binder = remote ?: return Snapshot(error = failure)
            val input = Parcel.obtain()
            val output = Parcel.obtain()
            return try {
                input.writeInterfaceToken(DESCRIPTOR)
                check(binder.transact(STATUS, input, output, 0)) { "VPN status unavailable" }
                output.readException()
                Snapshot(output.readInt() != 0, output.readString(), output.readString(), output.readString())
            } catch (_: Exception) {
                remote = null
                Snapshot(error = "VPN 进程已退出，请重试连接")
            } finally {
                input.recycle()
                output.recycle()
            }
        }

        fun reset() { closeBinding(); failure = null }

        private fun closeBinding() = synchronized(lock) {
            if (bound) runCatching { context.unbindService(this) }
            bound = false
            remote = null
        }

        fun close() = synchronized(lock) { closed = true; closeBinding() }
    }
}
