package com.example.auroratv

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/** TV remote-first playback. Stopping the Activity pauses/releases media, not the VPN. */
@UnstableApi
class PlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private var positionMs = 0L
    private var playWhenReady = true
    private var streamUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        streamUrl = intent.getStringExtra(EXTRA_URL)
        positionMs = savedInstanceState?.getLong(STATE_POSITION) ?: intent.getLongExtra(EXTRA_POSITION_MS, 0L)
        playWhenReady = savedInstanceState?.getBoolean(STATE_PLAYING) ?: true
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        playerView = PlayerView(this).apply {
            useController = true
            controllerShowTimeoutMs = 6_000
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setShowSubtitleButton(true)
            setShowNextButton(false)
            setShowPreviousButton(false)
            contentDescription = "视频播放器；确认暂停或继续，左右键快退快进"
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 32, 48, 32)
            setBackgroundColor(Color.rgb(13, 20, 31))
            visibility = View.GONE
        }
        errorText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER }
        errorPanel.addView(errorText)
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.addView(Button(this).apply { text = "重试播放"; setOnClickListener { startPlayer() } })
        buttons.addView(Button(this).apply { text = "返回详情"; setOnClickListener { finish() } })
        errorPanel.addView(buttons)
        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        setContentView(root)
        playerView.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        startPlayer()
    }

    private fun startPlayer() {
        releasePlayer()
        val url = streamUrl
        if (url.isNullOrBlank()) { showError("播放地址缺失，请返回详情重新选择。"); return }
        errorPanel.visibility = View.GONE
        player = ExoPlayer.Builder(this).setSeekBackIncrementMs(PlaybackSeek.STEP_MS)
            .setSeekForwardIncrementMs(PlaybackSeek.STEP_MS).build().also { engine ->
                playerView.player = engine
                engine.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        // Never include the media URI, credentials or raw server response in UI/logs.
                        showError("播放失败（${error.errorCodeName}）。可重试或返回选择其他资源。")
                    }
                })
                engine.setMediaItem(MediaItem.Builder().setUri(url).setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder().setTitle(intent.getStringExtra(EXTRA_TITLE).orEmpty()).build()
                ).build())
                engine.seekTo(positionMs.coerceAtLeast(0L))
                engine.prepare()
                engine.playWhenReady = playWhenReady
            }
    }

    private fun showError(message: String) {
        errorText.text = message
        errorPanel.visibility = View.VISIBLE
        (errorPanel.getChildAt(1) as? LinearLayout)?.getChildAt(0)?.requestFocus()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val engine = player
        if (engine != null && errorPanel.visibility != View.VISIBLE && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.repeatCount == 0) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY -> engine.play()
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> engine.pause()
                            else -> if (engine.isPlaying) engine.pause() else engine.play()
                        }
                        playerView.showController()
                    }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -PlaybackSeek.STEP_MS else PlaybackSeek.STEP_MS
                    engine.seekTo(PlaybackSeek.target(engine.currentPosition, delta, engine.duration))
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> if (!playerView.isControllerFullyVisible) {
                    val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -PlaybackSeek.STEP_MS else PlaybackSeek.STEP_MS
                    engine.seekTo(PlaybackSeek.target(engine.currentPosition, delta, engine.duration))
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (!playerView.isControllerFullyVisible) {
                    if (event.repeatCount == 0) { if (engine.isPlaying) engine.pause() else engine.play(); playerView.showController() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (!playerView.isControllerFullyVisible) {
                    playerView.showController()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Legacy back dispatch for API 26 TV devices")
    override fun onBackPressed() {
        if (errorPanel.visibility != View.VISIBLE && playerView.isControllerFullyVisible) playerView.hideController()
        else super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(STATE_POSITION, player?.currentPosition ?: positionMs)
        outState.putBoolean(STATE_PLAYING, player?.playWhenReady ?: playWhenReady)
        super.onSaveInstanceState(outState)
    }

    private fun releasePlayer() {
        player?.let { positionMs = it.currentPosition; playWhenReady = it.playWhenReady; it.pause(); it.release() }
        playerView.player = null
        player = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStop() { releasePlayer(); super.onStop() }

    companion object {
        const val EXTRA_URL = "stream_url"
        const val EXTRA_TITLE = "media_title"
        const val EXTRA_POSITION_MS = "position_ms"
        private const val STATE_POSITION = "playback_position"
        private const val STATE_PLAYING = "playback_playing"
    }
}
