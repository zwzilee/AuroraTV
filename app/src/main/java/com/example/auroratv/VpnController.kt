package com.example.auroratv

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors

class VpnController(context: Context) {
    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor()
    private var backend: GoBackend? = null
    private val tunnel = object : Tunnel {
        override fun getName(): String = "aurora"
        override fun onStateChange(newState: Tunnel.State) = Unit
    }

    fun prepareIntent(): Intent? = VpnService.prepare(appContext)

    fun connect(configText: String, callback: (Result<Boolean>) -> Unit) {
        executor.execute {
            try {
                val config = Config.parse(ByteArrayInputStream(configText.toByteArray(Charsets.UTF_8)))
                val currentBackend = backend ?: GoBackend(appContext).also { backend = it }
                currentBackend.setState(tunnel, Tunnel.State.UP, config)
                callback(Result.success(true))
            } catch (error: Throwable) {
                callback(Result.failure(error))
            }
        }
    }

    fun disconnect(callback: (Result<Boolean>) -> Unit) {
        executor.execute {
            try {
                backend?.setState(tunnel, Tunnel.State.DOWN, null)
                callback(Result.success(true))
            } catch (error: Throwable) {
                callback(Result.failure(error))
            }
        }
    }

    fun isConnected(): Boolean = backend?.getRunningTunnelNames()?.contains(tunnel.name) == true
}
