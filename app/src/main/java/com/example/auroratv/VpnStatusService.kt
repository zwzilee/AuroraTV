package com.example.auroratv

import android.app.Service
import android.content.Intent
import android.os.IBinder

/** Same-UID status endpoint in the isolated VPN process; it does not load the native core. */
class VpnStatusService : Service() {
    private val binder by lazy { VpnStateChannel.StatusBinder { VpnStateChannel.current } }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == VpnStateChannel.ACTION) binder else null
}
