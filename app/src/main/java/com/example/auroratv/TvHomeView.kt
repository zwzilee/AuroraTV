package com.example.auroratv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Native D-pad-first TV browse surface. No artwork or catalogue entries are fabricated. */
internal class TvHomeView(
    private val activity: Activity,
    private val api: EmbyApi,
    private val onSettings: () -> Unit,
    private val onServers: () -> Unit,
    initialNetworkStatus: String
) : LinearLayout(activity) {
    private val worker = Executors.newFixedThreadPool(3) { r -> Thread(r, "tv-home").apply { isDaemon = true } }
    private val generation = AtomicInteger()
    private val searchGeneration = AtomicInteger()
    private val navItems = mutableListOf<Button>()
    private lateinit var content: LinearLayout
    private lateinit var networkStatus: TextView
    private var currentDestination = DEST_HOME
    private var selectedLibrary: EmbyApi.Library? = null
    private var heroItem: EmbyApi.MediaItem? = null
    private var expanded = false
    private val pageColor = Color.rgb(9, 13, 20)
    private val surface = Color.rgb(20, 28, 40)
    private val foreground = Color.rgb(243, 246, 252)
    private val muted = Color.rgb(169, 181, 199)
    private val accent = Color.rgb(138, 180, 248)

    init {
        orientation = HORIZONTAL
        setBackgroundColor(pageColor)
        isFocusableInTouchMode = true
        buildNavigation()
        content = LinearLayout(activity).apply { orientation = VERTICAL; setPadding(dp(40), dp(24), dp(40), dp(24)) }
        addView(content, LayoutParams(0, -1, 1f))
        networkStatus = text(initialNetworkStatus, 14, muted).apply { maxWidth = dp(360); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        renderHome()
        post { navItems.getOrNull(currentDestination)?.requestFocus() ?: content.getChildAt(0)?.requestFocus() }
    }

    fun updateNetworkStatus(value: String) {
        networkStatus.text = value
        networkStatus.contentDescription = value
    }

    /** Host calls this from its back-key handler; true means the page consumed the key. */
    fun handleTvBack(): Boolean {
        val focused = findFocus()
        if (focused != null && navItems.none { it === focused || isDescendant(it, focused) }) {
            navItems.getOrNull(currentDestination)?.requestFocus()
            return true
        }
        if (currentDestination != DEST_HOME) { selectDestination(DEST_HOME); return true }
        return false
    }

    fun refresh() = selectDestination(currentDestination, force = true)

    fun close() { generation.incrementAndGet(); worker.shutdownNow() }

    private fun buildNavigation() {
        val rail = LinearLayout(activity).apply {
            orientation = VERTICAL
            gravity = Gravity.TOP
            setPadding(dp(10), dp(22), dp(10), dp(16))
            setBackgroundColor(Color.rgb(13, 19, 28))
        }
        val toggle = navButton("☰", "展开导航") {
            expanded = !expanded
            rebuildNavLabels()
        }
        rail.addView(toggle, LayoutParams(if (expanded) dp(192) else dp(64), dp(54)))
        addView(rail, LayoutParams(if (expanded) dp(212) else dp(84), -1))
        navRail = rail
        rebuildNavLabels()
    }

    private lateinit var navRail: LinearLayout
    private fun rebuildNavLabels() {
        navRail.layoutParams = LayoutParams(if (expanded) dp(212) else dp(84), -1)
        navRail.getChildAt(0)?.layoutParams = LayoutParams(if (expanded) dp(192) else dp(64), dp(54))
        while (navRail.childCount > 1) navRail.removeViewAt(1)
        navItems.clear()
        val entries = listOf("⌂" to "首页", "▤" to "媒体库", "⌕" to "搜索", "⚙" to "设置", "▣" to "服务器")
        entries.forEachIndexed { index, pair ->
            val button = navButton(if (expanded) "${pair.first}   ${pair.second}" else pair.first, pair.second) {
                selectDestination(index)
            }
            button.isSelected = index == currentDestination
            button.setTextColor(if (index == currentDestination) foreground else muted)
            button.setBackground(if (index == currentDestination) rounded(Color.rgb(42, 58, 77)) else rounded(Color.TRANSPARENT))
            navItems.add(button)
            navRail.addView(button, LayoutParams(if (expanded) dp(192) else dp(64), dp(56)).apply { topMargin = dp(6) })
        }
    }

    private fun selectDestination(index: Int, force: Boolean = false) {
        if (index == 3) { onSettings(); return }
        if (index == 4) { onServers(); return }
        if (!force && currentDestination == index) return
        currentDestination = index.coerceIn(0, 2)
        navItems.forEachIndexed { i, button ->
            button.isSelected = i == currentDestination
            button.setTextColor(if (i == currentDestination) foreground else muted)
            button.setBackground(if (i == currentDestination) rounded(Color.rgb(42, 58, 77)) else rounded(Color.TRANSPARENT))
        }
        when (currentDestination) {
            DEST_HOME -> renderHome()
            DEST_LIBRARY -> selectedLibrary?.let { showLibrary(it, generation.get()) } ?: loadLibrariesPage()
            DEST_SEARCH -> renderSearch()
        }
    }

    private fun renderHome() {
        val token = generation.incrementAndGet()
        heroItem = null
        (networkStatus.parent as? ViewGroup)?.removeView(networkStatus)
        content.removeAllViews()
        val top = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; orientation = HORIZONTAL }
        top.addView(text("Aurora", 27, foreground, true), LayoutParams(0, dp(44), 1f))
        top.addView(networkStatus, LayoutParams(-2, dp(44)))
        content.addView(top)
        content.addView(text("${api.userName} 的影音空间", 16, muted).apply { setPadding(0, 0, 0, dp(14)) })
        val hero = FrameLayout(activity).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(28, 47, 64), Color.rgb(23, 28, 39), Color.rgb(34, 30, 40)))
            isFocusable = false
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }
        val heroColumn = LinearLayout(activity).apply { orientation = VERTICAL; gravity = Gravity.BOTTOM }
        val heroImage = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = .48f }
        hero.addView(heroImage, FrameLayout.LayoutParams(-1, -1))
        val shade = View(activity).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xE6090D14.toInt(), 0xA6090D14.toInt(), 0x22090D14)) }
        hero.addView(shade, FrameLayout.LayoutParams(-1, -1))
        val heroTitle = text("正在读取媒体库…", 31, foreground, true)
        heroTitle.maxLines = 2
        val heroOverview = text("连接服务器以浏览内容。", 16, muted).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }
        heroColumn.addView(heroTitle)
        heroColumn.addView(heroOverview, LayoutParams(-1, dp(68)))
        val heroActions = LinearLayout(activity).apply { orientation = HORIZONTAL }
        val play = button("播放") { heroItem?.let { openItem(it) } }
        val info = button("详情") { heroItem?.let { openDetails(it) } }
        heroActions.addView(play, LayoutParams(dp(160), dp(52)).apply { rightMargin = dp(12) })
        heroActions.addView(info, LayoutParams(dp(160), dp(52)))
        heroColumn.addView(heroActions)
        val box = FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(14) }
        hero.addView(heroColumn, box)
        val sections = LinearLayout(activity).apply { orientation = VERTICAL }
        sections.addView(hero, LayoutParams(-1, dp(250)).apply { topMargin = dp(14) })
        val rows = LinearLayout(activity).apply { orientation = VERTICAL }
        sections.addView(rows, LayoutParams(-1, -2))
        val scroll = ScrollView(activity).apply { isFillViewport = false; isVerticalScrollBarEnabled = false; clipToPadding = false; setPadding(0, dp(8), 0, dp(24)); addView(sections) }
        content.addView(scroll, LayoutParams(-1, 0, 1f))
        addLoadingRow(rows, "继续观看")
        addLoadingRow(rows, "最近添加")
        content.getChildAt(0)?.requestFocus()
        worker.execute {
            val result = runCatching {
                val libraries = api.libraries()
                val resume = runCatching { api.resumeItems(12) }
                val recent = runCatching { api.items(itemTypes = "Movie,Series", limit = 18, sortBy = "DateCreated") }
                Triple(libraries, resume, recent)
            }
            post {
                if (token != generation.get() || currentDestination != DEST_HOME || activity.isFinishing) return@post
                rows.removeAllViews()
                result.onSuccess { (libraries, resumeResult, recentResult) ->
                    val resume = resumeResult.getOrDefault(emptyList())
                    val recent = recentResult.getOrDefault(emptyList())
                    heroItem = resume.firstOrNull() ?: recent.firstOrNull()
                    heroItem?.let { item ->
                        heroTitle.text = item.name
                        heroOverview.text = item.overview.ifBlank { metadata(item) }
                        TvImageLoader.load(api, heroImageUrl(item), heroImage, 1440)
                    } ?: run { heroTitle.text = if (libraries.isEmpty()) "此服务器暂无媒体" else "选择媒体库开始浏览"; heroOverview.text = "服务器返回了媒体库，但没有可展示的影片。" }
                    if (resumeResult.isFailure) addRetrySection(rows, "继续观看暂时无法读取") { renderHome() }
                    else if (resume.isEmpty()) addEmptyRow(rows, "继续观看", "目前没有继续观看的内容") else addRail(rows, "继续观看", resume)
                    if (recentResult.isFailure) addRetrySection(rows, "最近添加暂时无法读取") { renderHome() }
                    else if (recent.isEmpty()) addEmptyRow(rows, "最近添加", "服务器暂未返回最近添加内容") else addRail(rows, "最近添加", recent)
                    libraries.forEach { library ->
                        addLoadingRow(rows, library.name)
                        rows.getChildAt(rows.childCount - 1).tag = "library:${library.id}"
                        worker.execute {
                            val data = runCatching { api.items(library.id, if (library.collectionType == "tvshows") "Series" else "Movie,Series,Episode,Video", 12) }
                            post {
                                if (token != generation.get() || currentDestination != DEST_HOME || activity.isFinishing) return@post
                                val section = (0 until rows.childCount).map { rows.getChildAt(it) }.firstOrNull { (it.tag as? String) == "library:${library.id}" } as? LinearLayout ?: return@post
                                section.removeAllViews()
                                addSectionTitle(section, library.name, "全部") { selectedLibrary = library; selectDestination(DEST_LIBRARY, true) }
                                data.onSuccess { items -> if (items.isEmpty()) addText(section, "该媒体库没有项目", 15, muted) else section.addView(rail(items)) }
                                    .onFailure { addRetry(section, "媒体库暂时无法读取") { renderHome() } }
                            }
                        }
                    }
                }.onFailure { addRetry(rows, "首页加载失败，检查网络后重试") { renderHome() } }
            }
        }
    }

    private fun loadLibrariesPage() {
        val token = generation.incrementAndGet()
        content.removeAllViews()
        addPageHeader("媒体库")
        val body = LinearLayout(activity).apply { orientation = VERTICAL }
        content.addView(ScrollView(activity).apply { addView(body) }, LayoutParams(-1, 0, 1f))
        addLoadingRow(body, "正在读取媒体库…")
        worker.execute {
            val result = runCatching { api.libraries() }
            post {
                if (token != generation.get() || currentDestination != DEST_LIBRARY || activity.isFinishing) return@post
                body.removeAllViews()
                result.onSuccess { libraries ->
                    if (libraries.isEmpty()) addRetry(body, "服务器没有媒体库") { loadLibrariesPage() }
                    libraries.forEach { library ->
                        val heading = button(library.name) { selectedLibrary = library; showLibrary(library, token) }
                        body.addView(heading, LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })
                    }
                    body.getChildAt(0)?.requestFocus()
                }.onFailure { addRetry(body, "媒体库加载失败") { loadLibrariesPage() } }
            }
        }
    }

    private fun showLibrary(library: EmbyApi.Library, parentToken: Int) {
        val token = generation.incrementAndGet()
        selectedLibrary = library
        content.removeAllViews()
        addPageHeader(library.name)
        val rows = LinearLayout(activity).apply { orientation = VERTICAL }
        content.addView(ScrollView(activity).apply { addView(rows) }, LayoutParams(-1, 0, 1f))
        addLoadingRow(rows, "正在读取…")
        worker.execute {
            val result = runCatching { api.items(library.id, if (library.collectionType == "tvshows") "Series" else "Movie,Series,Episode,Video", 60) }
            post {
                if (token != generation.get() || currentDestination != DEST_LIBRARY || activity.isFinishing) return@post
                rows.removeAllViews()
                result.onSuccess { items ->
                    if (items.isEmpty()) addRetry(rows, "该媒体库暂无内容") { showLibrary(library, token) }
                    else rows.addView(rail(items))
                    rows.getChildAt(0)?.requestFocus()
                }.onFailure { addRetry(rows, "读取失败，重试") { showLibrary(library, token) } }
            }
        }
    }

    private fun renderSearch() {
        val token = generation.incrementAndGet()
        content.removeAllViews()
        addPageHeader("搜索")
        val line = LinearLayout(activity).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val query = EditText(activity).apply { hint = "输入片名或剧名"; setHintTextColor(muted); setTextColor(this@TvHomeView.foreground); textSize = 19f; setSingleLine(true); setPadding(dp(16), 0, dp(16), 0); background = rounded(surface); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH }
        val results = LinearLayout(activity).apply { orientation = VERTICAL }
        val run = { search(query.text.toString(), results) }
        query.setOnEditorActionListener { _, actionId, _ -> if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) { run(); true } else false }
        line.addView(query, LayoutParams(0, dp(56), 1f).apply { rightMargin = dp(12) })
        line.addView(button("搜索", run), LayoutParams(dp(150), dp(56)))
        content.addView(line)
        content.addView(ScrollView(activity).apply { addView(results) }, LayoutParams(-1, 0, 1f))
        query.requestFocus()
    }

    private fun search(term: String, results: LinearLayout) {
        val q = term.trim()
        if (q.isEmpty()) { results.removeAllViews(); addText(results, "输入关键词搜索服务器媒体", 16, muted); return }
        val token = generation.get()
        val searchToken = searchGeneration.incrementAndGet()
        results.removeAllViews(); addLoadingRow(results, "搜索中…")
        worker.execute {
            val result = runCatching { api.items(searchTerm = q, limit = 40, sortBy = "SortName") }
            post {
                if (token != generation.get() || searchToken != searchGeneration.get() || currentDestination != DEST_SEARCH || activity.isFinishing) return@post
                results.removeAllViews()
                result.onSuccess { if (it.isEmpty()) addRetry(results, "没有匹配结果") { search(q, results) } else results.addView(rail(it)) }
                    .onFailure { addRetry(results, "搜索失败，重试") { search(q, results) } }
            }
        }
    }

    private fun addRail(parent: LinearLayout, title: String, items: List<EmbyApi.MediaItem>) {
        val section = LinearLayout(activity).apply { orientation = VERTICAL }
        addSectionTitle(section, title, "") {}
        section.addView(rail(items))
        parent.addView(section, LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun rail(items: List<EmbyApi.MediaItem>): HorizontalScrollView {
        val scroller = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; clipToPadding = false; setPadding(dp(2), dp(8), dp(2), dp(14)) }
        val row = LinearLayout(activity).apply { orientation = HORIZONTAL }
        items.forEach { item ->
            val card = LinearLayout(activity).apply {
                orientation = VERTICAL; isFocusable = true; isClickable = true; contentDescription = "${item.name}，${item.type}"
                setOnClickListener { openDetails(item) }
            }
            FocusBackground.apply(card, dp(10).toFloat())
            val image = ImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(surface) }
            card.addView(image, LayoutParams(dp(160), dp(220)))
            TvImageLoader.load(api, imageUrl(item), image, 480)
            card.addView(text(item.name, 15, foreground, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LayoutParams(dp(160), dp(42)))
            item.playbackPositionTicks?.let { ticks -> if (item.runTimeTicks != null && item.runTimeTicks > 0) {
                val track = View(activity).apply { setBackgroundColor(accent); scaleX = (ticks.toDouble() / item.runTimeTicks).toFloat().coerceIn(0f, 1f); pivotX = 0f }
                card.addView(track, LayoutParams(dp(160), dp(3)))
            } }
            row.addView(card, LayoutParams(dp(168), dp(284)).apply { rightMargin = dp(12) })
        }
        if (row.childCount > 1) {
            row.getChildAt(0).setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN) { navItems.getOrNull(currentDestination)?.requestFocus(); true } else false
            }
            row.getChildAt(row.childCount - 1).setOnKeyListener { _, key, event ->
                if (key == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN) { row.getChildAt(0).requestFocus(); true } else false
            }
        }
        scroller.addView(row)
        return scroller
    }

    private fun openDetails(item: EmbyApi.MediaItem) {
        activity.startActivity(Intent(activity, TvDetailsActivity::class.java).putExtra(TvDetailsActivity.EXTRA_ITEM_ID, item.id).putExtra(TvDetailsActivity.EXTRA_TITLE, item.name))
    }

    private fun openItem(item: EmbyApi.MediaItem) { if (item.type == "Series") openDetails(item) else play(item) }

    private fun play(item: EmbyApi.MediaItem) {
        worker.execute {
            val result = runCatching { api.playbackUrl(item) }
            post { if (activity.isFinishing) return@post; result.onSuccess { activity.startActivity(Intent(activity, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_URL, it).putExtra("media_title", item.name).putExtra("position_ms", (item.playbackPositionTicks ?: 0L) / 10_000L)) }.onFailure { addToast("获取播放地址失败") } }
        }
    }

    private fun heroImageUrl(item: EmbyApi.MediaItem): String? = api.imageUrl(item.id, item.backdropTag, 1440, "Backdrop") ?: imageUrl(item)
    private fun imageUrl(item: EmbyApi.MediaItem): String? = api.imageUrl(item.id, item.imageTag, 480)
    private fun metadata(item: EmbyApi.MediaItem): String = listOfNotNull(item.productionYear?.toString(), item.genres.firstOrNull(), item.communityRating?.let { "★ %.1f".format(it) }).joinToString(" · ")

    private fun addPageHeader(title: String) {
        (networkStatus.parent as? ViewGroup)?.removeView(networkStatus)
        val row = LinearLayout(activity).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(text(title, 28, foreground, true), LayoutParams(0, dp(56), 1f))
        row.addView(networkStatus, LayoutParams(-2, dp(48)))
        content.addView(row)
    }

    private fun addSectionTitle(parent: LinearLayout, title: String, action: String, click: () -> Unit) {
        val line = LinearLayout(activity).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(12), 0, dp(5)) }
        line.addView(text(title, 21, foreground, true), LayoutParams(0, dp(42), 1f))
        if (action.isNotBlank()) line.addView(button(action, click), LayoutParams(dp(112), dp(42)))
        parent.addView(line)
    }

    private fun addLoadingRow(parent: LinearLayout, title: String) {
        val section = LinearLayout(activity).apply { orientation = VERTICAL; tag = "library:$title" }
        addSectionTitle(section, title, "") {}
        addText(section, "正在从服务器读取…", 15, muted)
        parent.addView(section, LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun addEmptyRow(parent: LinearLayout, title: String, message: String) {
        val section = LinearLayout(activity).apply { orientation = VERTICAL }
        addSectionTitle(section, title, "") {}
        addText(section, message, 15, muted)
        parent.addView(section, LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun addRetrySection(parent: LinearLayout, message: String, retry: () -> Unit) {
        val section = LinearLayout(activity).apply { orientation = VERTICAL }
        addRetry(section, message, retry)
        parent.addView(section, LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun addRetry(parent: LinearLayout, message: String, retry: () -> Unit) {
        parent.removeAllViews(); addText(parent, message, 16, muted)
        parent.addView(button("重试", retry), LayoutParams(dp(150), dp(52)).apply { topMargin = dp(8) })
    }

    private fun addText(parent: LinearLayout, value: String, size: Int, color: Int) { parent.addView(text(value, size, color), LayoutParams(-1, -2).apply { topMargin = dp(7) }) }
    private fun navButton(title: String, description: String, click: () -> Unit) = Button(activity).apply { text = title; contentDescription = description; setTextColor(this@TvHomeView.foreground); textSize = 18f; isAllCaps = false; gravity = Gravity.CENTER; stateListAnimator = null; setOnClickListener { click() }; background = rounded(Color.TRANSPARENT); FocusBackground.apply(this, dp(8).toFloat()) }
    private fun button(title: String, click: () -> Unit) = navButton(title, title, click).apply { setBackground(rounded(surface)); minHeight = 0 }
    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(activity).apply { text = value; textSize = size.toFloat(); setTextColor(color); gravity = Gravity.CENTER_VERTICAL; if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(7).toFloat() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun addToast(value: String) = android.widget.Toast.makeText(activity, value, android.widget.Toast.LENGTH_LONG).show()
    private fun isDescendant(parent: View, child: View): Boolean { var current: View? = child; while (current != null) { if (current === parent) return true; current = (current.parent as? View) }; return false }

    companion object { private const val DEST_HOME = 0; private const val DEST_LIBRARY = 1; private const val DEST_SEARCH = 2 }
}
