package com.example.auroratv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Full-screen media dossier with selectable seasons and episodes. */
class TvDetailsActivity : Activity() {
    private val worker = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-details").apply { isDaemon = true } }
    private val generation = AtomicInteger()
    private lateinit var api: EmbyApi
    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private var item: EmbyApi.MediaItem? = null
    private var seasons: List<EmbyApi.MediaItem> = emptyList()
    private var selectedSeason: EmbyApi.MediaItem? = null
    private val page = Color.rgb(9, 13, 20)
    private val foreground = Color.rgb(243, 246, 252)
    private val muted = Color.rgb(169, 181, 199)
    private val surface = Color.rgb(20, 28, 40)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        if (id.isBlank()) { finish(); return }
        val profile = runCatching { ServerProfiles(this).selected() }.getOrNull()
        if (profile == null || profile.token.isBlank()) { finish(); return }
        api = EmbyApi(profile.url).apply { accessToken = profile.token; userId = profile.userId; userName = profile.username }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(page); setPadding(dp(50), dp(28), dp(50), dp(28)) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val back = button("‹  返回") { finish() }
        top.addView(back, LinearLayout.LayoutParams(dp(150), dp(52)))
        top.addView(label("作品详情", 25, foreground, true), LinearLayout.LayoutParams(0, dp(52), 1f).apply { leftMargin = dp(24) })
        root.addView(top)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { isFillViewport = false; isVerticalScrollBarEnabled = false; addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        load(id)
        back.requestFocus()
    }

    private fun load(id: String) {
        val token = generation.incrementAndGet()
        body.removeAllViews(); addMessage("正在读取作品资料…")
        worker.execute {
            val result = runCatching {
                val detail = api.itemDetails(id)
                val foundSeasons = if (detail.type == "Series") api.seasons(id) else emptyList()
                detail to foundSeasons
            }
            runOnUiThread {
                if (token != generation.get() || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { (detail, seasonList) ->
                    item = detail; seasons = seasonList; selectedSeason = seasonList.firstOrNull(); render(detail)
                }.onFailure { error ->
                    body.removeAllViews(); addMessage(error.message ?: "详情加载失败")
                    body.addView(button("重试") { load(id) }, LinearLayout.LayoutParams(dp(150), dp(52)).apply { topMargin = dp(12) })
                }
            }
        }
    }

    private fun render(detail: EmbyApi.MediaItem) {
        generation.incrementAndGet()
        body.removeAllViews()
        val hero = FrameLayout(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(34, 51, 66), page)) }
        val backdrop = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = .55f }
        hero.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        TvImageLoader.load(api, api.imageUrl(detail.id, detail.backdropTag, 1440, "Backdrop") ?: api.imageUrl(detail.id, detail.imageTag, 900), backdrop, 1440)
        val shade = View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF0090D14.toInt(), 0x9C090D14.toInt(), 0x18090D14)) }
        hero.addView(shade, FrameLayout.LayoutParams(-1, -1))
        val textBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(28), dp(20), dp(28), dp(20)) }
        textBox.addView(label(detail.name, 34, foreground, true), LinearLayout.LayoutParams(-1, -2))
        textBox.addView(label(metadata(detail), 17, foreground), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        textBox.addView(label(detail.overview.ifBlank { "服务器没有提供简介。" }, 17, foreground).apply { maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-1, dp(98)).apply { topMargin = dp(8) })
        hero.addView(textBox, FrameLayout.LayoutParams(-1, -1))
        body.addView(hero, LinearLayout.LayoutParams(-1, dp(278)).apply { topMargin = dp(14) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (detail.type != "Series") actions.addView(button("▶  播放") { play(detail) }, LinearLayout.LayoutParams(dp(190), dp(58)).apply { rightMargin = dp(12) })
        else if (seasons.isNotEmpty()) actions.addView(button("选择季：${selectedSeason?.name ?: ""}") { chooseSeason() }, LinearLayout.LayoutParams(dp(260), dp(58)).apply { rightMargin = dp(12) })
        body.addView(actions, LinearLayout.LayoutParams(-1, dp(72)).apply { topMargin = dp(12) })
        body.addView(label("简介", 22, foreground, true), LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(12) })
        body.addView(label(detail.overview.ifBlank { "服务器没有提供简介。" }, 17, muted).apply { maxLines = 6; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-1, -2))
        if (detail.type == "Series") renderEpisodes()
        body.getChildAt(1)?.requestFocus()
    }

    private fun chooseSeason() {
        if (seasons.isEmpty()) return
        val names = seasons.map { it.name }.toTypedArray()
        val checked = seasons.indexOfFirst { it.id == selectedSeason?.id }.coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("选择季").setSingleChoiceItems(names, checked) { dialog, which ->
            dialog.dismiss(); selectedSeason = seasons.getOrNull(which); item?.let { render(it) }
        }.setNegativeButton("取消", null).show()
    }

    private fun renderEpisodes() {
        val season = selectedSeason ?: run {
            body.addView(label("该剧集暂无季信息", 17, muted), LinearLayout.LayoutParams(-1, dp(50)))
            body.addView(button("重新读取季信息") { item?.let { load(it.id) } }, LinearLayout.LayoutParams(dp(220), dp(52)))
            return
        }
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        section.addView(label("${season.name} · 剧集", 22, foreground, true), LinearLayout.LayoutParams(-1, dp(52)))
        val rail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; setPadding(dp(2), dp(8), dp(2), dp(14)); addView(rail) }
        section.addView(scroll, LinearLayout.LayoutParams(-1, dp(340)))
        body.addView(section, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        val token = generation.get()
        addMessageInto(rail, "正在读取剧集…")
        worker.execute {
            val result = runCatching { api.episodes(item?.id.orEmpty(), season.id) }
            runOnUiThread {
                if (token != generation.get() || isFinishing || isDestroyed) return@runOnUiThread
                rail.removeAllViews()
                result.onSuccess { episodes ->
                    if (episodes.isEmpty()) addMessageInto(rail, "该季没有可播放剧集")
                    episodes.forEachIndexed { index, episode ->
                        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isFocusable = true; isClickable = true }
                        FocusBackground.apply(card, dp(8).toFloat())
                        val still = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(surface) }
                        card.addView(still, LinearLayout.LayoutParams(dp(220), dp(138)))
                        TvImageLoader.load(api, api.imageUrl(episode.id, episode.imageTag, 520), still, 520)
                        card.addView(label("${episode.indexNumber?.let { "E$it · " }.orEmpty()}${episode.name}", 16, foreground, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(dp(220), dp(42)))
                        card.addView(label(episode.overview.ifBlank { episode.productionYear?.toString().orEmpty() }, 13, muted).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(dp(220), dp(48)))
                        card.setOnClickListener { play(episode) }
                        rail.addView(card, LinearLayout.LayoutParams(dp(230), dp(250)).apply { rightMargin = dp(12) })
                        if (index == 0) card.post { if (token == generation.get() && !isFinishing) card.requestFocus() }
                    }
                }.onFailure { error ->
                    addMessageInto(rail, error.message ?: "剧集加载失败")
                    rail.addView(button("重试") { render(item ?: return@button) }, LinearLayout.LayoutParams(dp(140), dp(52)))
                }
            }
        }
    }

    private fun play(media: EmbyApi.MediaItem) {
        worker.execute {
            val result = runCatching { api.playbackUrl(media) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { url -> startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_URL, url).putExtra("media_title", media.name).putExtra("position_ms", (media.playbackPositionTicks ?: 0L) / 10_000L)) }
                    .onFailure { addMessage(it.message ?: "播放地址获取失败") }
            }
        }
    }

    private fun metadata(media: EmbyApi.MediaItem): String = listOfNotNull(
        media.productionYear?.toString(), media.genres.takeIf { it.isNotEmpty() }?.take(3)?.joinToString(" · "),
        media.communityRating?.let { "★ %.1f".format(it) }, media.typeLabel()
    ).joinToString("     ·     ")

    private fun EmbyApi.MediaItem.typeLabel(): String = when (type) { "Movie" -> "电影"; "Series" -> "剧集"; "Episode" -> "单集"; else -> "视频" }
    private fun addMessage(message: String) { body.removeAllViews(); addMessageInto(body, message) }
    private fun addMessageInto(parent: LinearLayout, message: String) { parent.addView(label(message, 16, muted), LinearLayout.LayoutParams(-2, dp(44))) }
    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply { text = value; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL; if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun button(value: String, click: () -> Unit) = Button(this).apply { text = value; textSize = 17f; isAllCaps = false; setTextColor(this@TvDetailsActivity.foreground); stateListAnimator = null; background = GradientDrawable().apply { setColor(surface); cornerRadius = dp(8).toFloat() }; FocusBackground.apply(this, dp(8).toFloat()); setOnClickListener { click() } }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() { generation.incrementAndGet(); worker.shutdownNow(); super.onDestroy() }

    companion object {
        const val EXTRA_ITEM_ID = "detail_item_id"
        const val EXTRA_TITLE = "detail_item_title"
    }
}
