package com.example.auroratv

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

@UnstableApi
class PlayerActivity : android.app.Activity() {
    private var player: ExoPlayer? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val playerView = PlayerView(this).apply { useController = true; controllerShowTimeoutMs = 4_000 }
        setContentView(playerView)
        val url = intent.getStringExtra(EXTRA_URL) ?: return
        player = ExoPlayer.Builder(this).build().also {
            playerView.player = it
            it.setMediaItem(MediaItem.fromUri(url))
            it.prepare()
            it.playWhenReady = true
        }
    }
    override fun onStop() { player?.release(); player = null; super.onStop() }
    companion object { const val EXTRA_URL = "stream_url" }
}
