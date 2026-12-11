package com.example.auroratv

import android.app.Application
import android.util.Log
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File
import java.util.Locale

class AuroraApplication : Application() {
    companion object {
        @Volatile var libboxReady: Boolean = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { Libbox.setLocale(Locale.getDefault().toLanguageTag()) }
        runCatching { Libbox.setDefaultAppId(packageName) }
        runCatching { setupLibbox() }.onSuccess {
            libboxReady = true
        }.onFailure {
            libboxReady = false
            Log.e("AuroraApplication", "libbox setup failed: ${it::class.java.simpleName}")
        }
    }

    private fun setupLibbox() {
        val working = getExternalFilesDir("libbox") ?: filesDir
        val temp = cacheDir
        working.mkdirs()
        temp.mkdirs()
        Libbox.setup(SetupOptions().apply {
            basePath = filesDir.absolutePath
            workingPath = working.absolutePath
            tempPath = temp.absolutePath
            fixAndroidStack = true
            logMaxLines = 200
            debug = false
        })
    }
}
