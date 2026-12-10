package com.yepplayer.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C as MC
import androidx.media3.common.Format
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Full-screen player for both Live TV and VOD (movies, series, recordings).
 *
 * Live TV features:
 *  - Zero-rebuffer ExoPlayer hand-off from/to [MainActivity] via [LiveSession]
 *  - Instant auto-hiding Zap Banner (logo, name, NOW/NEXT + progress, quality badge)
 *  - Rapid-zap surfing debounce (~350 ms) to protect provider connection limits
 *  - Flexible D-pad mapping: CH± and ▲/▼ zap straight (configurable), OK opens see-through
 *    channel list + collapsible Groups column, Hold OK toggles ★ Favourite, ◀ recalls previous
 *    channel (A ↔ B), ▶ opens Quick Actions drawer (Audio, Subtitles, Aspect, Guide, Record),
 *    0–9 tunes directly by channel number.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val epgPool = Executors.newFixedThreadPool(2)
    private val prefs by lazy { getSharedPreferences("yepplayer", MODE_PRIVATE) }
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private lateinit var title: TextView
    private lateinit var topGroup: TextView
    private lateinit var topQuality: TextView
    private var topFavBtn: FrameLayout? = null
    private lateinit var errorBox: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var topBar: LinearLayout

    // Live channel catalog (populated from LiveSession or Intent fallback)
    private var live = false
    private var groups: List<ChannelGroup> = emptyList()
    private var groupIndex = 0
    private var channels: List<MediaItem> = emptyList()
    private var index = 0
    private var currentUrl = ""
    private var triedFallback = false
    private var resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT

    // Live Zap Banner (auto-hiding OSD)
    private lateinit var infoCard: LinearLayout
    private lateinit var infoLogo: ImageView
    private lateinit var infoInitials: TextView
    private lateinit var infoNum: TextView
    private lateinit var infoName: TextView
    private lateinit var infoQuality: TextView
    private lateinit var infoStar: ImageView
    private lateinit var nowTitle: TextView
    private lateinit var nowTime: TextView
    private lateinit var nextTitle: TextView
    private lateinit var nextTime: TextView
    private lateinit var nowBar: View
    private lateinit var nowTrack: FrameLayout
    private lateinit var infoHint: TextView

    // Channel + Groups overlay (left side)
    private var panel: LinearLayout? = null
    private var panelGroupPane: LinearLayout? = null
    private var panelGroupList: ListView? = null
    private var panelGroupAdapter: BaseAdapter? = null
    private var panelList: ListView? = null
    private var panelAdapter: BaseAdapter? = null
    private var panelGroupTitle: TextView? = null
    private var panelGroupCount: TextView? = null
    private var panelNow: TextView? = null
    private var panelNext: TextView? = null

    // Quick Actions drawer (right side)
    private var drawer: LinearLayout? = null
    private var drawerTitle: TextView? = null
    private var drawerBody: LinearLayout? = null
    private var drawerSubMode: String? = null

    // Number-key direct tuning HUD (top right)
    private lateinit var numberHud: TextView
    private var numberBuffer = StringBuilder()

    // Double-Back exit pill
    private lateinit var backPill: TextView
    private var lastBackMs = 0L

    // Timers / debouncers
    private val osdHide = Runnable { hideOsd() }
    private val panelHide = Runnable { hidePanel() }
    private val backPillHide = Runnable { backPill.visibility = View.GONE }
    private val zapTune = Runnable { tuneCurrent() }
    private val numberCommit = Runnable { commitNumberEntry() }
    private val panelEpgRefresh = Runnable { panelAdapter?.notifyDataSetChanged() }

    private val panelOpen get() = panel?.visibility == View.VISIBLE
    private val groupsOpen get() = panelGroupPane?.visibility == View.VISIBLE
    private val drawerOpen get() = drawer?.visibility == View.VISIBLE
    private val upDownZaps get() = prefs.getString("tv_updown_mode", "zap") != "list"
    private val isTv get() = (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    private val safeH get() = if (isTv) dp(24) else 0
    private val safeV get() = if (isTv) dp(14) else 0

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun shape(color: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
    }

    private fun tvSelector(radiusDp: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), shape(C.accentTint, radiusDp, Color.WHITE, 3))
        addState(intArrayOf(android.R.attr.state_focused), shape(Color.argb(56, Color.red(C.accent), Color.green(C.accent), Color.blue(C.accent)), radiusDp, Color.WHITE, 3))
        addState(intArrayOf(), shape(Color.TRANSPARENT, radiusDp))
    }

    private fun drawerRowBg() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(C.panel2, 12, Color.WHITE, 2))
        addState(intArrayOf(android.R.attr.state_pressed), shape(C.accentTint, 12, Color.WHITE, 2))
        addState(intArrayOf(), shape(Color.argb(170, Color.red(C.panel), Color.green(C.panel), Color.blue(C.panel)), 12, C.border))
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_READY) {
                errorBox.visibility = View.GONE
                updateQualityBadges()
            }
        }
        override fun onVideoSizeChanged(videoSize: VideoSize) = updateQualityBadges()
        override fun onPlayerError(error: PlaybackException) = handleError(error)
        override fun onTracksChanged(tracks: Tracks) {
            autoTracks(tracks)
            updateQualityBadges()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        C.load(prefs)
        NetGuard.load(prefs); NetGuard.fileRoot = RecordingService.dir(this).canonicalPath
        val singleUrl = intent.getStringExtra("url") ?: run { finish(); return }
        val singleName = intent.getStringExtra("name") ?: "YepPlayer"
        live = intent.getBooleanExtra("live", false)
        resizeMode = prefs.getInt("resize_mode", AspectRatioFrameLayout.RESIZE_MODE_FIT)

        initCatalog(singleUrl, singleName, savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        view = PlayerView(this).apply {
            useController = !live
            setShowSubtitleButton(false)
            setShowNextButton(false)
            setShowPreviousButton(false)
            keepScreenOn = true
            this.resizeMode = this@PlayerActivity.resizeMode
            if (!live) {
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> topBar.visibility = v })
            } else {
                // Touch / mouse tap on live video toggles the Zap Banner + top bar cleanly.
                setOnClickListener {
                    if (drawerOpen) hideDrawer()
                    else if (panelOpen) hidePanel()
                    else if (infoCard.visibility == View.VISIBLE) hideOsd()
                    else showOsd(5000L)
                }
            }
        }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        if (!live) softFocus(view)

        buildTopBar(root)
        buildInfoCard(root)
        if (live) {
            root.addView(buildPanel(), FrameLayout.LayoutParams(-2, -1, Gravity.START))
            root.addView(buildDrawer(), FrameLayout.LayoutParams(dp(350), -1, Gravity.END))
        }

        // Direct channel-number entry HUD (0-9 keys)
        numberHud = TextView(this).apply {
            textSize = 32f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(22), dp(10), dp(22), dp(10)); visibility = View.GONE
            background = shape(Color.argb(235, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)), 16, C.accent, 2)
        }
        root.addView(numberHud, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(72), dp(28), 0) })

        // Subtle double-back exit pill
        backPill = TextView(this).apply {
            text = "Press Back again to exit"
            textSize = 14f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(10), dp(20), dp(10)); visibility = View.GONE
            background = shape(Color.argb(235, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)), 22, C.border)
        }
        root.addView(backPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(34) })

        spinner = ProgressBar(this).apply { isIndeterminate = true; visibility = View.GONE; indeterminateTintList = ColorStateList.valueOf(C.accent) }
        root.addView(spinner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))

        errorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE
            setPadding(dp(26), dp(22), dp(26), dp(22))
            background = shape(Color.argb(235, 15, 22, 36), 18, C.border)
        }
        errorText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER }
        errorBox.addView(errorText)
        val errBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        errBtns.addView(barButton("Retry") { triedFallback = false; tuneCurrent(forceReload = true) })
        if (live && channels.size > 1) {
            errBtns.addView(barButton("Next channel") { zap(1) }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) })
        }
        errorBox.addView(errBtns, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14); gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(errorBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        setContentView(root)
        hideSystemUi()
    }

    private fun initCatalog(singleUrl: String, singleName: String, saved: Bundle?) {
        if (!live) {
            channels = listOf(MediaItem("", singleName, singleUrl, "", "vod"))
            groups = listOf(ChannelGroup("", channels))
            groupIndex = 0; index = 0
            return
        }
        val pinActive = prefs.getString("pin", null) != null
        val wantUrl = saved?.getString("current_url") ?: singleUrl
        val wantGroup = saved?.getString("group_name") ?: LiveSession.activeGroupName.ifBlank { intent.getStringExtra("group") ?: "Channels" }

        if (LiveSession.groups.isNotEmpty()) {
            // Keep restricted channels out of zapping unless it is the channel the user just unlocked with PIN.
            groups = LiveSession.groups.mapNotNull { g ->
                val list = if (pinActive) g.channels.filter { !LiveSession.isRestricted(it) || it.url == wantUrl } else g.channels
                if (list.isEmpty() && g.name != "Favourites") null else ChannelGroup(g.name, list)
            }
            groupIndex = groups.indexOfFirst { it.name == wantGroup && it.channels.isNotEmpty() }
                .takeIf { it >= 0 }
                ?: groups.indexOfFirst { g -> g.channels.any { it.url == wantUrl } }.coerceAtLeast(0)
            channels = groups.getOrNull(groupIndex)?.channels.orEmpty()
            index = channels.indexOfFirst { it.url == wantUrl }
            if (index < 0) {
                val fallbackGrp = groups.indexOfFirst { g -> g.channels.any { it.url == wantUrl } }
                if (fallbackGrp >= 0) {
                    groupIndex = fallbackGrp
                    channels = groups[groupIndex].channels
                    index = channels.indexOfFirst { it.url == wantUrl }.coerceAtLeast(0)
                } else {
                    index = 0
                }
            }
        }

        // Process-death or single-channel Intent fallback
        if (channels.isEmpty()) {
            val urls = intent.getStringArrayExtra("urls") ?: arrayOf(singleUrl)
            val names = intent.getStringArrayExtra("names")?.takeIf { it.size == urls.size } ?: arrayOf(singleName)
            val ids = intent.getStringArrayExtra("ids")?.takeIf { it.size == urls.size } ?: Array(urls.size) { "" }
            val nums = intent.getIntArrayExtra("nums")?.takeIf { it.size == urls.size } ?: IntArray(urls.size) { it + 1 }
            val logos = intent.getStringArrayExtra("logos")?.takeIf { it.size == urls.size } ?: Array(urls.size) { "" }
            val grpName = intent.getStringExtra("group") ?: "Channels"
            val list = urls.indices.map { i ->
                MediaItem(ids[i], names[i], urls[i], grpName, "live", logoUrl = logos[i], num = nums[i])
            }
            groups = listOf(ChannelGroup(grpName, list))
            groupIndex = 0
            channels = list
            index = (saved?.getInt("index") ?: intent.getIntExtra("index", 0)).coerceIn(0, (channels.size - 1).coerceAtLeast(0))
        }
    }

    private fun currentChannel(): MediaItem = channels.getOrElse(index) {
        MediaItem("", intent.getStringExtra("name") ?: "YepPlayer", intent.getStringExtra("url") ?: "", "", if (live) "live" else "vod")
    }

    private fun softFocus(v: View) {
        if (v is android.widget.ImageButton) {
            if (Build.VERSION.SDK_INT >= 26) v.defaultFocusHighlightEnabled = false
            v.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(70, 255, 255, 255)) })
                addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(90, 255, 255, 255)) })
                addState(intArrayOf(), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) })
            }
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) softFocus(v.getChildAt(i))
        }
        if (Build.VERSION.SDK_INT >= 26 && v !is android.widget.ImageButton) v.defaultFocusHighlightEnabled = false
    }

    private fun buildTopBar(root: FrameLayout) {
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18) + safeH, dp(14) + safeV, dp(18) + safeH, dp(14))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(215, 0, 0, 0), Color.TRANSPARENT))
        }
        topBar.addView(roundIcon(R.drawable.ic_back, "Back") { finishCleanly() })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(10), 0) }
        topGroup = label("", 11f, C.soft, true).apply { letterSpacing = 0.08f; visibility = View.GONE }
        title = label("", 18f, Color.WHITE, true)
        titleCol.addView(topGroup)
        titleCol.addView(title)
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        topQuality = label("", 11f, Color.WHITE, true).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = shape(Color.argb(180, Color.red(C.panel2), Color.green(C.panel2), Color.blue(C.panel2)), 6, C.border)
            visibility = View.GONE
        }
        topBar.addView(topQuality, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

        if (live) {
            topFavBtn = roundIcon(R.drawable.ic_star, "Favourite") { toggleCurrentFavourite() }.also { topBar.addView(it) }
        }
        if (currentChannel().url.startsWith("http")) topBar.addView(roundIcon(R.drawable.ic_record, "Record") { record() })
        topBar.addView(roundIcon(R.drawable.ic_audio, "Audio track") { if (live) showDrawer("audio") else audioDialog() })
        topBar.addView(roundIcon(androidx.media3.ui.R.drawable.exo_ic_subtitle_on, "Subtitles") { if (live) showDrawer("subs") else subtitleDialog() })
        topBar.addView(roundIcon(R.drawable.ic_aspect, "Aspect ratio") { cycleResize() })
        if (live) topBar.addView(roundIcon(R.drawable.ic_more, "Options") { showDrawer() })
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    }

    private fun buildInfoCard(root: FrameLayout) {
        infoCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            background = shape(Color.argb(242, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)), 20, C.border)
            visibility = if (live) View.VISIBLE else View.GONE
        }

        val mainRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (live && channels.size > 1) mainRow.addView(roundIcon(R.drawable.ic_up, "Previous channel") { zap(-1) })

        val logoBox = FrameLayout(this).apply {
            background = shape(C.panel2, 14, C.border)
        }
        infoInitials = label("", 14f, C.muted, true).apply { gravity = Gravity.CENTER }
        infoLogo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(6), dp(6), dp(6), dp(6)) }
        logoBox.addView(infoInitials, FrameLayout.LayoutParams(-1, -1))
        logoBox.addView(infoLogo, FrameLayout.LayoutParams(-1, -1))
        mainRow.addView(logoBox, LinearLayout.LayoutParams(dp(68), dp(68)).apply { leftMargin = dp(12) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        val nameRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        infoNum = label("", 13f, C.onAccent, true).apply {
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = shape(C.accent, 6)
            visibility = View.GONE
        }
        nameRow.addView(infoNum, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        infoName = label("", 20f, Color.WHITE, true)
        nameRow.addView(infoName, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        nameRow.addView(label("LIVE", 10f, Color.WHITE, true).apply {
            setPadding(dp(7), dp(3), dp(7), dp(3)); letterSpacing = 0.08f
            background = shape(C.red, 6)
        })
        infoQuality = label("", 10f, C.text, true).apply {
            setPadding(dp(7), dp(3), dp(7), dp(3)); letterSpacing = 0.06f
            background = shape(C.panel2, 6, C.border)
            visibility = View.GONE
        }
        nameRow.addView(infoQuality, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        infoStar = ImageView(this).apply {
            setImageResource(R.drawable.ic_star_filled)
            imageTintList = ColorStateList.valueOf(C.gold)
            visibility = View.GONE
        }
        nameRow.addView(infoStar, LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(8) })
        col.addView(nameRow)

        val nowRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        nowRow.addView(label("NOW", 12f, C.highlight, true))
        nowTitle = label("", 15f, Color.WHITE, true)
        nowRow.addView(nowTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
        nowTime = label("", 13f, C.muted, false)
        nowRow.addView(nowTime)
        col.addView(nowRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        nowTrack = FrameLayout(this).apply { background = shape(C.border, 3) }
        nowBar = View(this).apply { background = shape(C.highlight, 3) }
        nowTrack.addView(nowBar, FrameLayout.LayoutParams(0, -1))
        col.addView(nowTrack, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(7) })

        val nextRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        nextRow.addView(label("NEXT", 11f, C.muted, true))
        nextTitle = label("", 13f, C.text2, false)
        nextRow.addView(nextTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
        nextTime = label("", 12f, C.muted, false)
        nextRow.addView(nextTime)
        col.addView(nextRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })

        mainRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        if (live && channels.size > 1) mainRow.addView(roundIcon(R.drawable.ic_down, "Next channel") { zap(1) })
        infoCard.addView(mainRow, LinearLayout.LayoutParams(-1, -2))

        infoHint = label("", 11f, C.faint, false).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0) }
        refreshHintLine()
        infoCard.addView(infoHint, LinearLayout.LayoutParams(-1, -2))

        root.addView(infoCard, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(28) + safeH, 0, dp(28) + safeH, dp(26) + safeV) })
    }

    private fun refreshHintLine() {
        val upDown = if (upDownZaps) "▲▼ Zap" else "▲▼ List"
        val prev = if (LiveSession.previousItem != null) " · ◀ Last" else ""
        infoHint.text = "$upDown · OK Channels$prev · ▶ Options · Hold OK ★"
    }

    private fun barButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; setTextColor(Color.WHITE); textSize = 14f
        minWidth = dp(48); minHeight = dp(42); setPadding(dp(16), 0, dp(16), 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(C.accent, 12, Color.WHITE, 2))
            addState(intArrayOf(), shape(Color.argb(180, 40, 60, 90), 12))
        }
        setOnClickListener { onClick() }
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun roundIcon(res: Int, desc: String, onClick: () -> Unit) = FrameLayout(this).apply {
        contentDescription = desc
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(C.panel2, 24, Color.WHITE, 2))
            addState(intArrayOf(), shape(Color.argb(215, Color.red(C.panel2), Color.green(C.panel2), Color.blue(C.panel2)), 24))
        }
        addView(ImageView(this@PlayerActivity).apply {
            setImageResource(res); imageTintList = ColorStateList.valueOf(Color.WHITE)
        }, FrameLayout.LayoutParams(dp(21), dp(21), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) }
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    // ---------------------------------------------------------------- OSD & metadata

    private fun showOsd(durationMs: Long = 3800L) {
        if (!live) return
        main.removeCallbacks(osdHide)
        topBar.visibility = View.VISIBLE
        infoCard.visibility = View.VISIBLE
        refreshHintLine()
        main.postDelayed(osdHide, durationMs)
    }

    private fun hideOsd() {
        main.removeCallbacks(osdHide)
        if (live && errorBox.visibility != View.VISIBLE) {
            topBar.visibility = View.GONE
            infoCard.visibility = View.GONE
        }
    }

    private fun updateQualityBadges() {
        val q = LiveSession.qualityLabel(player)
        if (q.isEmpty()) {
            topQuality.visibility = View.GONE
            infoQuality.visibility = View.GONE
        } else {
            topQuality.text = q; topQuality.visibility = View.VISIBLE
            infoQuality.text = q; infoQuality.visibility = View.VISIBLE
        }
    }

    private fun updateFavouriteIndicators() {
        if (!live) return
        val fav = LiveSession.isFavourite(prefs, currentChannel())
        infoStar.visibility = if (fav) View.VISIBLE else View.GONE
        val img = topFavBtn?.getChildAt(0) as? ImageView
        img?.setImageResource(if (fav) R.drawable.ic_star_filled else R.drawable.ic_star)
        img?.imageTintList = ColorStateList.valueOf(if (fav) C.gold else Color.WHITE)
    }

    private fun updateInfo(showBanner: Boolean = true) {
        val ch = currentChannel()
        val niceName = if (live) displayName(ch.name) else ch.name
        title.text = niceName
        val gName = groups.getOrNull(groupIndex)?.name.orEmpty()
        topGroup.text = gName.uppercase()
        topGroup.visibility = if (live && gName.isNotBlank()) View.VISIBLE else View.GONE
        if (!live) return

        val n = if (ch.num > 0) ch.num else index + 1
        infoNum.text = n.toString()
        infoNum.visibility = View.VISIBLE
        infoName.text = niceName
        infoInitials.text = LiveSession.initialsOf(ch.name)
        infoInitials.visibility = if (ch.logoUrl.isBlank() || synchronized(LiveSession.failedLogos) { ch.logoUrl in LiveSession.failedLogos }) View.VISIBLE else View.INVISIBLE
        infoLogo.tag = ch.logoUrl
        infoLogo.setImageDrawable(null)
        if (ch.logoUrl.isNotBlank()) LiveSession.loadLogo(this, ch.logoUrl, infoLogo, 68)

        updateFavouriteIndicators()
        updateQualityBadges()

        // Show cached NOW immediately so zapping feels instant while fresh EPG loads in background.
        val cached = LiveSession.nowCache[ch.id]
        val nowSec = System.currentTimeMillis() / 1000
        if (cached != null && cached.isNow(nowSec)) {
            applyEpgToBanner(cached, null, nowSec)
        } else {
            nowTitle.text = ""; nowTime.text = ""; nextTitle.text = ""; nextTime.text = ""
            nowBar.layoutParams = FrameLayout.LayoutParams(0, -1)
        }
        if (showBanner && !panelOpen && !drawerOpen) showOsd()

        val id = ch.id
        val p = Source.readProfile(prefs) ?: return
        if (p.type != "xtream" || id.isBlank()) return
        val forUrl = ch.url
        epgPool.execute {
            val list = try { Source.epg(p, id) } catch (_: Exception) { emptyList() }
            val now = System.currentTimeMillis() / 1000
            val cur = list.firstOrNull { it.isNow(now) }
            val next = list.firstOrNull { it.start >= (cur?.stop ?: now) }
            LiveSession.nowCache[id] = cur
            runOnUiThread {
                if (currentChannel().url != forUrl || isFinishing) return@runOnUiThread
                applyEpgToBanner(cur, next, now)
            }
        }
    }

    private fun applyEpgToBanner(cur: EpgEntry?, next: EpgEntry?, now: Long) {
        nowTitle.text = cur?.title ?: "No guide data"
        nowTime.text = cur?.let { "${timeFmt.format(Date(it.start * 1000))} – ${timeFmt.format(Date(it.stop * 1000))}" } ?: ""
        nextTitle.text = next?.title ?: ""
        nextTime.text = next?.let { timeFmt.format(Date(it.start * 1000)) } ?: ""
        if (cur != null && cur.stop > cur.start) {
            val frac = ((now - cur.start).toFloat() / (cur.stop - cur.start)).coerceIn(0f, 1f)
            nowTrack.post { nowBar.layoutParams = FrameLayout.LayoutParams((nowTrack.width * frac).toInt(), -1) }
        } else {
            nowBar.layoutParams = FrameLayout.LayoutParams(0, -1)
        }
    }

    // ---------------------------------------------------------------- playback & zapping

    private fun tuneCurrent(forceReload: Boolean = false) {
        main.removeCallbacks(zapTune)
        val ch = currentChannel()
        if (ch.url.isEmpty()) return
        if (live) {
            LiveSession.activeGroupName = groups.getOrNull(groupIndex)?.name ?: LiveSession.activeGroupName
            LiveSession.recordTuned(ch)
            LiveSession.addRecent(prefs, ch)
            prefs.edit().putString("last_live_url", ch.url).apply()
            refreshHintLine()
            panelAdapter?.notifyDataSetChanged()

            if (!forceReload && LiveSession.isSameStream(ch.url) && player === LiveSession.player) {
                currentUrl = LiveSession.activeUrl
                triedFallback = LiveSession.triedFallback
                player?.volume = 1f
                errorBox.visibility = View.GONE
                spinner.visibility = if (player?.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                updateInfo(showBanner = !panelOpen && !drawerOpen)
                player?.currentTracks?.let { autoTracks(it) }
                return
            }
            errorBox.visibility = View.GONE
            spinner.visibility = View.VISIBLE
            topQuality.visibility = View.GONE; infoQuality.visibility = View.GONE
            triedFallback = false
            currentUrl = ch.url
            val pl = LiveSession.tune(this, ch.url, fallback = false, muted = false)
            if (player !== pl) {
                player?.removeListener(playerListener)
                player = pl
                pl.addListener(playerListener)
                view.player = pl
            }
            updateInfo(showBanner = !panelOpen && !drawerOpen)
        } else {
            val p = player ?: return
            saveResume()
            currentUrl = ch.url
            title.text = ch.name
            errorBox.visibility = View.GONE
            p.setMediaItem(ExoItem.fromUri(ch.url))
            val pos = prefs.getLong(Source.resumeKey(ch.url), 0L)
            if (pos > 0) p.seekTo(pos)
            p.prepare()
            p.playWhenReady = true
        }
    }

    /** Instant OSD update + ~350 ms surfing debounce so rapid taps never spam the provider. */
    private fun zap(delta: Int) {
        if (!live || channels.size < 2) return
        index = (index + delta + channels.size) % channels.size
        triedFallback = false
        topQuality.visibility = View.GONE; infoQuality.visibility = View.GONE
        errorBox.visibility = View.GONE
        updateInfo(showBanner = true)
        main.removeCallbacks(zapTune)
        main.postDelayed(zapTune, 350L)
    }

    /** Flips directly back to the previously watched channel (A ↔ B), even across groups. */
    private fun recallPrevious() {
        val prev = LiveSession.previousItem
        if (prev == null || LiveSession.sameItem(prev, currentChannel())) {
            Toast.makeText(this, "No previous channel yet", Toast.LENGTH_SHORT).show()
            return
        }
        val inCurrent = channels.indexOfFirst { LiveSession.sameItem(it, prev) }
        if (inCurrent >= 0) {
            index = inCurrent
        } else {
            val gIdx = groups.indexOfFirst { g -> g.channels.any { LiveSession.sameItem(it, prev) } }
            if (gIdx >= 0) {
                groupIndex = gIdx
                channels = groups[gIdx].channels
                index = channels.indexOfFirst { LiveSession.sameItem(it, prev) }.coerceAtLeast(0)
                syncPanelHeaders()
            } else {
                // Keep playing even if not in current groups
                channels = listOf(prev) + channels
                index = 0
            }
        }
        updateInfo(showBanner = true)
        tuneCurrent()
    }

    private fun toggleCurrentFavourite() {
        if (!live) return
        val ch = currentChannel()
        val added = LiveSession.toggleFavourite(prefs, ch)
        refreshLiveGroupsFromSession()
        updateFavouriteIndicators()
        panelAdapter?.notifyDataSetChanged()
        panelGroupAdapter?.notifyDataSetChanged()
        showOsd(3200L)
        Toast.makeText(this, if (added) "★ Added to favourites" else "Removed from favourites", Toast.LENGTH_SHORT).show()
    }

    private fun refreshLiveGroupsFromSession() {
        if (LiveSession.groups.isEmpty()) return
        val cur = currentChannel()
        val curName = groups.getOrNull(groupIndex)?.name
        val pinActive = prefs.getString("pin", null) != null
        groups = LiveSession.groups.mapNotNull { g ->
            val list = if (pinActive) g.channels.filter { !LiveSession.isRestricted(it) || it.url == cur.url } else g.channels
            if (list.isEmpty() && g.name != "Favourites") null else ChannelGroup(g.name, list)
        }
        if (curName != null) {
            val gi = groups.indexOfFirst { it.name == curName }
            if (gi >= 0 && groups[gi].channels.isNotEmpty()) {
                groupIndex = gi
                channels = groups[gi].channels
                index = channels.indexOfFirst { LiveSession.sameItem(it, cur) }.coerceAtLeast(0)
            }
        }
        syncPanelHeaders()
    }

    private fun saveResume() {
        val p = player ?: return
        if (live || currentUrl.isEmpty()) return
        val pos = p.currentPosition; val dur = p.duration
        val e = prefs.edit()
        if (dur > 0 && pos > 30_000 && pos < dur - 60_000) e.putLong(Source.resumeKey(currentUrl), pos).putLong(Source.durationKey(currentUrl), dur)
        else if (dur > 0) e.remove(Source.resumeKey(currentUrl)).remove(Source.durationKey(currentUrl))
        e.apply()
    }

    private fun handleError(error: PlaybackException) {
        var cause: Throwable? = error
        while (cause != null && cause !is NetGuard.Blocked) cause = cause.cause
        if (cause != null) {
            spinner.visibility = View.GONE
            errorText.text = cause.message
            errorBox.visibility = View.VISIBLE; topBar.visibility = View.VISIBLE
            return
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player?.seekToDefaultPosition(); player?.prepare(); return
        }
        if (live && !triedFallback && currentUrl.endsWith(".m3u8")) {
            triedFallback = true
            val ts = currentUrl.removeSuffix(".m3u8") + ".ts"
            currentUrl = ts
            LiveSession.tune(this, ts, fallback = true, muted = false)
            return
        }
        spinner.visibility = View.GONE
        val reason = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused the stream. Your account may have reached its connection limit, or the channel is offline."
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Network problem. Check your connection."
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "This stream format isn't supported on this device."
            else -> "Playback failed (${error.errorCodeName})."
        }
        errorText.text = reason
        errorBox.visibility = View.VISIBLE
        topBar.visibility = View.VISIBLE
        errorBox.post { (errorBox.getChildAt(1) as? ViewGroup)?.getChildAt(0)?.requestFocus() }
    }

    // ---------------------------------------------------------------- number-key direct tuning (0–9)

    private fun appendDigit(digit: Int) {
        if (!live) return
        if (numberBuffer.length >= 4) numberBuffer.clear()
        numberBuffer.append(digit)
        numberHud.text = "CH $numberBuffer"
        numberHud.visibility = View.VISIBLE
        main.removeCallbacks(numberCommit)
        main.postDelayed(numberCommit, 1200L)
    }

    private fun commitNumberEntry() {
        main.removeCallbacks(numberCommit)
        val raw = numberBuffer.toString()
        numberBuffer.clear()
        numberHud.visibility = View.GONE
        val n = raw.toIntOrNull() ?: return

        // 1. Match by channel number in current group
        val inCur = channels.indexOfFirst { it.num == n }
        if (inCur >= 0) {
            index = inCur; updateInfo(true); tuneCurrent(); return
        }
        // 2. Match by channel number in any visible group
        for (gi in groups.indices) {
            val ci = groups[gi].channels.indexOfFirst { it.num == n }
            if (ci >= 0) {
                groupIndex = gi; channels = groups[gi].channels; index = ci
                syncPanelHeaders(); updateInfo(true); tuneCurrent(); return
            }
        }
        // 3. Fallback to 1-based position in current group
        if (n in 1..channels.size) {
            index = n - 1; updateInfo(true); tuneCurrent(); return
        }
        Toast.makeText(this, "Channel $n not found", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- audio & subtitle tracks

    private fun textKind(f: Format): String {
        val m = (f.codecs ?: "") + " " + (f.sampleMimeType ?: "")
        return when {
            m.contains("dvbsubs") -> "Broadcaster subtitles"
            m.contains("cea-608") -> "Closed captions"
            m.contains("cea-708") -> "Closed captions (digital)"
            else -> "Subtitles"
        }
    }

    private fun langName(code: String?): String? =
        code?.takeIf { it.isNotBlank() && it != "und" }
            ?.let { Locale(it).displayLanguage.replaceFirstChar { c -> c.uppercase() } }

    private fun textLabel(f: Format): String =
        listOfNotNull(langName(f.language) ?: f.label, textKind(f)).distinct().joinToString(" · ")

    private fun audioLabel(f: Format, idx: Int): String {
        val ch = when (f.channelCount) {
            8 -> "7.1"; 6 -> "5.1"; 2 -> "Stereo"; 1 -> "Mono"; else -> null
        }
        val base = langName(f.language) ?: f.label?.takeIf { it.isNotBlank() } ?: "Track ${idx + 1}"
        return listOfNotNull(base, ch).joinToString(" · ")
    }

    private fun textTracks(tracks: Tracks) =
        tracks.groups.filter { it.type == MC.TRACK_TYPE_TEXT }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }

    private fun audioTracks(tracks: Tracks) =
        tracks.groups.filter { it.type == MC.TRACK_TYPE_AUDIO }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }

    private fun selectText(group: Tracks.Group?, track: Int) {
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon()
        if (group == null) b.setTrackTypeDisabled(MC.TRACK_TYPE_TEXT, true)
        else b.setTrackTypeDisabled(MC.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track))
        p.trackSelectionParameters = b.build()
    }

    private fun selectAudio(group: Tracks.Group, track: Int) {
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(MC.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track))
        p.trackSelectionParameters = b.build()
    }

    private fun autoTracks(tracks: Tracks) {
        // Preferred subtitles
        if (prefs.getBoolean("subs_on", false)) {
            val list = textTracks(tracks)
            if (list.isNotEmpty() && list.none { (g, i) -> g.isTrackSelected(i) }) {
                val lang = prefs.getString("subs_lang", "") ?: ""
                val pick = list.firstOrNull { (g, i) -> lang.isNotEmpty() && g.getTrackFormat(i).language == lang } ?: list.first()
                selectText(pick.first, pick.second)
            }
        }
        // Preferred audio language
        val wantAudio = prefs.getString("audio_lang", "") ?: ""
        if (wantAudio.isNotEmpty()) {
            val list = audioTracks(tracks)
            val already = list.firstOrNull { (g, i) -> g.isTrackSelected(i) }
            if (already?.let { (g, i) -> g.getTrackFormat(i).language } != wantAudio) {
                list.firstOrNull { (g, i) -> g.getTrackFormat(i).language == wantAudio }?.let { selectAudio(it.first, it.second) }
            }
        }
    }

    private fun subtitleDialog() {
        val p = player ?: return
        val list = textTracks(p.currentTracks)
        if (list.isEmpty()) {
            android.app.AlertDialog.Builder(this).setTitle("Subtitles")
                .setMessage("This stream isn't sending any subtitles right now.\n\nSome providers remove them, and teletext subtitles (page 888) can't be read by the player.")
                .setPositiveButton("OK", null).show()
            return
        }
        val on = list.indexOfFirst { (g, i) -> g.isTrackSelected(i) }
        val labels = listOf("Off") + list.map { (g, i) -> textLabel(g.getTrackFormat(i)) }
        android.app.AlertDialog.Builder(this).setTitle("Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), on + 1) { d, which ->
                if (which == 0) { selectText(null, 0); prefs.edit().putBoolean("subs_on", false).apply() }
                else {
                    val (g, i) = list[which - 1]
                    selectText(g, i)
                    prefs.edit().putBoolean("subs_on", true).putString("subs_lang", g.getTrackFormat(i).language ?: "").apply()
                }
                d.dismiss()
            }.setNegativeButton("Close", null).show()
    }

    private fun audioDialog() {
        val p = player ?: return
        val list = audioTracks(p.currentTracks)
        if (list.size <= 1) {
            Toast.makeText(this, "Only one audio track in this stream", Toast.LENGTH_SHORT).show()
            return
        }
        val on = list.indexOfFirst { (g, i) -> g.isTrackSelected(i) }.coerceAtLeast(0)
        val labels = list.mapIndexed { idx, (g, i) -> audioLabel(g.getTrackFormat(i), idx) }
        android.app.AlertDialog.Builder(this).setTitle("Audio track")
            .setSingleChoiceItems(labels.toTypedArray(), on) { d, which ->
                val (g, i) = list[which]
                selectAudio(g, i)
                prefs.edit().putString("audio_lang", g.getTrackFormat(i).language ?: "").apply()
                d.dismiss()
            }.setNegativeButton("Close", null).show()
    }

    // ---------------------------------------------------------------- recording

    private fun record() {
        val ch = currentChannel()
        if (!live) {
            android.app.AlertDialog.Builder(this).setTitle("Download")
                .setMessage("Save \"${ch.name}\" on this device to watch it later? It uses one connection of your account while downloading.")
                .setPositiveButton("Download") { _, _ -> RecordingService.start(this, ch.url, ch.name, 0); Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show() }
                .setNegativeButton("Cancel", null).show()
            return
        }
        if (drawerOpen) { showDrawer("record"); return }
        startLiveRecordDialog(ch)
    }

    private fun startLiveRecordDialog(ch: MediaItem) {
        val recUrl = if (ch.url.endsWith(".m3u8") && ch.url.contains("/live/")) ch.url.removeSuffix(".m3u8") + ".ts" else ch.url
        if (recUrl.substringBefore('?').endsWith(".m3u8")) { Toast.makeText(this, "This channel's stream type can't be recorded", Toast.LENGTH_LONG).show(); return }
        val options = arrayOf("30 minutes", "1 hour", "2 hours", "3 hours")
        val mins = intArrayOf(30, 60, 120, 180)
        android.app.AlertDialog.Builder(this).setTitle("Record ${displayName(ch.name)}")
            .setItems(options) { _, which -> startLiveRecord(ch, mins[which]) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun startLiveRecord(ch: MediaItem, minutes: Int) {
        val recUrl = if (ch.url.endsWith(".m3u8") && ch.url.contains("/live/")) ch.url.removeSuffix(".m3u8") + ".ts" else ch.url
        if (recUrl.substringBefore('?').endsWith(".m3u8")) { Toast.makeText(this, "This channel's stream type can't be recorded", Toast.LENGTH_LONG).show(); return }
        RecordingService.start(this, recUrl, displayName(ch.name), minutes)
        Toast.makeText(this, "Recording started ($minutes min). Note: uses a second connection.", Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- left channel + groups overlay

    private fun buildPanel(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; visibility = View.GONE
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.argb(246, 8, 14, 22), Color.argb(232, 8, 14, 22), Color.argb(0, 8, 14, 22)))
        }

        // Collapsible Groups column (opened with ◀ from the channel list)
        val gp = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(22), dp(12), dp(16)); visibility = View.GONE
            setBackgroundColor(Color.argb(230, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)))
        }
        gp.addView(label("GROUPS", 12f, C.soft, true).apply { letterSpacing = 0.1f; setPadding(dp(8), 0, 0, dp(10)) })
        val gAdapter = object : BaseAdapter() {
            override fun getCount() = groups.size
            override fun getItem(pos: Int) = groups[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val r = (convertView as? LinearLayout) ?: LinearLayout(this@PlayerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), 0)
                    addView(label("", 14f, C.text2, true), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label("", 11f, C.faint, false))
                    layoutParams = AbsListView.LayoutParams(-1, dp(44))
                }
                val g = groups[pos]; val on = pos == groupIndex
                (r.getChildAt(0) as TextView).apply { text = g.name; setTextColor(if (on) C.onAccent else C.text2) }
                (r.getChildAt(1) as TextView).apply { text = g.channels.size.toString(); setTextColor(if (on) C.onAccent else C.faint) }
                r.background = shape(if (on) C.accent else Color.TRANSPARENT, 10)
                return r
            }
        }
        val gList = ListView(this).apply {
            id = View.generateViewId(); divider = null; dividerHeight = dp(4); adapter = gAdapter
            isVerticalScrollBarEnabled = false; selector = tvSelector(10); setDrawSelectorOnTop(true)
        }
        gp.addView(gList, LinearLayout.LayoutParams(-1, 0, 1f))
        wrap.addView(gp, LinearLayout.LayoutParams(dp(236), -1))

        // Channels column
        val chBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(22), dp(24), dp(16))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val gTitle = label("", 20f, Color.WHITE, true).apply { setPadding(0, 0, dp(10), 0) }
        val gCount = label("", 12f, C.muted, false)
        head.addView(gTitle, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(gCount)
        chBox.addView(head)
        val hintText = if (groups.size > 1) "◀ Groups · ▲▼ Choose · OK Watch · Hold OK ★" else "▲▼ Choose · OK Watch · Hold OK ★"
        chBox.addView(label(hintText, 11f, C.muted, false).apply { setPadding(0, dp(5), 0, dp(10)) })

        val cAdapter = object : BaseAdapter() {
            override fun getCount() = channels.size
            override fun getItem(pos: Int) = channels[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@PlayerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(6), dp(10), dp(6))
                    val lBox = FrameLayout(this@PlayerActivity).apply { background = shape(C.panel2, 8) }
                    lBox.addView(label("", 10f, C.muted, true).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                    lBox.addView(ImageView(this@PlayerActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(3), dp(3), dp(3), dp(3)) }, FrameLayout.LayoutParams(-1, -1))
                    addView(lBox, LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(10) })
                    val col = LinearLayout(this@PlayerActivity).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(label("", 15f, Color.WHITE, true))
                    col.addView(label("", 12f, C.muted, false).apply { setPadding(0, dp(2), 0, 0) })
                    addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(ImageView(this@PlayerActivity).apply {
                        setImageResource(R.drawable.ic_star_filled); imageTintList = ColorStateList.valueOf(C.gold)
                    }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(6) })
                    addView(label("ON", 10f, Color.WHITE, true).apply {
                        setPadding(dp(6), dp(2), dp(6), dp(2)); background = shape(C.red, 5)
                    }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
                    layoutParams = AbsListView.LayoutParams(-1, dp(60))
                }
                val ch = channels[pos]
                val playing = LiveSession.sameItem(ch, currentChannel())
                row.background = if (playing) shape(Color.argb(140, Color.red(C.panel2), Color.green(C.panel2), Color.blue(C.panel2)), 12, C.accent, 1)
                else shape(Color.TRANSPARENT, 12)

                val lBox = row.getChildAt(0) as FrameLayout
                val initTv = lBox.getChildAt(0) as TextView
                val logoImg = lBox.getChildAt(1) as ImageView
                initTv.text = LiveSession.initialsOf(ch.name)
                initTv.visibility = if (ch.logoUrl.isBlank() || synchronized(LiveSession.failedLogos) { ch.logoUrl in LiveSession.failedLogos }) View.VISIBLE else View.INVISIBLE
                logoImg.tag = ch.logoUrl
                logoImg.setImageDrawable(null)
                if (ch.logoUrl.isNotBlank()) LiveSession.loadLogo(this@PlayerActivity, ch.logoUrl, logoImg, 44)

                val col = row.getChildAt(1) as LinearLayout
                (col.getChildAt(0) as TextView).text = displayName(ch.name)
                val nowTv = col.getChildAt(1) as TextView
                val epgNow = cachedOrLazyNow(ch)
                nowTv.text = epgNow?.title ?: ""
                nowTv.visibility = if (nowTv.text.isEmpty()) View.GONE else View.VISIBLE

                row.getChildAt(2).visibility = if (LiveSession.isFavourite(prefs, ch)) View.VISIBLE else View.GONE
                row.getChildAt(3).visibility = if (playing) View.VISIBLE else View.GONE
                return row
            }
        }
        val cList = ListView(this).apply {
            id = View.generateViewId(); divider = null; dividerHeight = dp(4); adapter = cAdapter
            isVerticalScrollBarEnabled = false; selector = tvSelector(12); setDrawSelectorOnTop(true)
        }
        val pNow = label("", 13f, C.highlight, true).apply { setPadding(dp(4), dp(10), 0, 0) }
        val pNext = label("", 12f, C.muted, false).apply { setPadding(dp(4), dp(3), 0, 0) }
        chBox.addView(cList, LinearLayout.LayoutParams(-1, 0, 1f))
        chBox.addView(pNow)
        chBox.addView(pNext)
        wrap.addView(chBox, LinearLayout.LayoutParams(dp(400), -1))

        gList.setOnItemClickListener { _, _, pos, _ ->
            touchPanel()
            val g = groups.getOrNull(pos) ?: return@setOnItemClickListener
            if (g.channels.isEmpty()) { Toast.makeText(this, "No channels in ${g.name}", Toast.LENGTH_SHORT).show(); return@setOnItemClickListener }
            val cur = currentChannel()
            groupIndex = pos
            channels = g.channels
            val match = channels.indexOfFirst { LiveSession.sameItem(it, cur) }
            index = match.coerceAtLeast(0)
            LiveSession.activeGroupName = g.name
            syncPanelHeaders()
            gAdapter.notifyDataSetChanged()
            cAdapter.notifyDataSetChanged()
            gp.visibility = View.GONE
            cList.post { cList.requestFocus(); cList.setSelection(index); showPanelNow(index) }
        }
        gList.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN) {
                touchPanel()
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    gp.visibility = View.GONE
                    cList.requestFocus()
                    return@setOnKeyListener true
                }
            }
            false
        }

        cList.setOnItemClickListener { _, _, pos, _ ->
            if (pos !in channels.indices) return@setOnItemClickListener
            val picked = channels[pos]
            val changed = !LiveSession.sameItem(picked, currentChannel())
            index = pos
            hidePanel()
            if (changed) tuneCurrent() else showOsd(2800L)
        }
        cList.setOnItemLongClickListener { _, _, pos, _ ->
            val ch = channels.getOrNull(pos) ?: return@setOnItemLongClickListener true
            val added = LiveSession.toggleFavourite(prefs, ch)
            Toast.makeText(this, if (added) "★ Added to favourites" else "Removed from favourites", Toast.LENGTH_SHORT).show()
            refreshLiveGroupsFromSession()
            updateFavouriteIndicators()
            cAdapter.notifyDataSetChanged()
            gAdapter.notifyDataSetChanged()
            touchPanel()
            true
        }
        cList.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) { touchPanel(); showPanelNow(pos) }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        cList.setOnKeyListener { _, code, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN) {
                touchPanel()
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (groups.size > 1) {
                        gp.visibility = View.VISIBLE
                        gAdapter.notifyDataSetChanged()
                        gList.post { gList.requestFocus(); gList.setSelection(groupIndex) }
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                        val nextPos = (cList.selectedItemPosition - 8).coerceAtLeast(0)
                        cList.setSelection(nextPos); showPanelNow(nextPos); return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                        val nextPos = (cList.selectedItemPosition + 8).coerceAtMost((channels.size - 1).coerceAtLeast(0))
                        cList.setSelection(nextPos); showPanelNow(nextPos); return@setOnKeyListener true
                    }
                }
            }
            false
        }

        panel = wrap; panelGroupPane = gp; panelGroupList = gList; panelGroupAdapter = gAdapter
        panelList = cList; panelAdapter = cAdapter
        panelGroupTitle = gTitle; panelGroupCount = gCount; panelNow = pNow; panelNext = pNext
        syncPanelHeaders()
        return wrap
    }

    private val epgInFlight = HashSet<String>()
    private fun cachedOrLazyNow(ch: MediaItem): EpgEntry? {
        val now = System.currentTimeMillis() / 1000
        if (LiveSession.nowCache.containsKey(ch.id)) {
            val e = LiveSession.nowCache[ch.id]
            if (e == null || e.stop > now) return e
        }
        val p = Source.readProfile(prefs) ?: return null
        if (p.type != "xtream" || ch.id.isBlank()) return null
        synchronized(epgInFlight) { if (!epgInFlight.add(ch.id)) return null }
        epgPool.execute {
            val e = try { Source.epg(p, ch.id).firstOrNull { it.isNow() } } catch (_: Exception) { null }
            LiveSession.nowCache[ch.id] = e
            synchronized(epgInFlight) { epgInFlight.remove(ch.id) }
            main.removeCallbacks(panelEpgRefresh)
            main.postDelayed(panelEpgRefresh, 250L)
        }
        return null
    }

    private fun syncPanelHeaders() {
        val g = groups.getOrNull(groupIndex)
        panelGroupTitle?.text = g?.name ?: "Channels"
        panelGroupCount?.text = "${channels.size} ch"
    }

    private fun showPanelNow(pos: Int) {
        val nowL = panelNow ?: return
        val nextL = panelNext ?: return
        val ch = channels.getOrNull(pos) ?: return
        val cached = LiveSession.nowCache[ch.id]
        nowL.text = cached?.let { "NOW · ${timeFmt.format(Date(it.start * 1000))}  ${it.title}" } ?: ""
        nextL.text = ""
        val p = Source.readProfile(prefs) ?: return
        if (p.type != "xtream" || ch.id.isBlank()) return
        epgPool.execute {
            val list = try { Source.epg(p, ch.id) } catch (_: Exception) { emptyList() }
            val now = System.currentTimeMillis() / 1000
            val cur = list.firstOrNull { it.isNow(now) }
            val nxt = list.firstOrNull { it.start >= (cur?.stop ?: now) }
            LiveSession.nowCache[ch.id] = cur
            runOnUiThread {
                if (panelList?.selectedItemPosition != pos || isFinishing) return@runOnUiThread
                nowL.text = cur?.let { "NOW · ${timeFmt.format(Date(it.start * 1000))}  ${it.title}" } ?: ""
                nextL.text = nxt?.let { "NEXT · ${timeFmt.format(Date(it.start * 1000))}  ${it.title}" } ?: ""
            }
        }
    }

    private fun touchPanel() { main.removeCallbacks(panelHide); main.postDelayed(panelHide, 12_000L) }

    private fun showPanel(openGroups: Boolean = false) {
        val box = panel ?: return
        hideDrawer()
        hideOsd()
        syncPanelHeaders()
        panelGroupAdapter?.notifyDataSetChanged()
        panelAdapter?.notifyDataSetChanged()
        box.visibility = View.VISIBLE
        if (openGroups && groups.size > 1) {
            panelGroupPane?.visibility = View.VISIBLE
            panelGroupList?.let { gl -> gl.post { gl.requestFocus(); gl.setSelection(groupIndex) } }
        } else {
            panelGroupPane?.visibility = View.GONE
            panelList?.let { l -> l.post { l.requestFocus(); l.setSelection(index); showPanelNow(index) } }
        }
        touchPanel()
    }

    private fun hidePanel() {
        main.removeCallbacks(panelHide)
        panelGroupPane?.visibility = View.GONE
        panel?.visibility = View.GONE
        view.requestFocus()
    }

    // ---------------------------------------------------------------- right Quick Actions drawer

    private fun buildDrawer(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(20)); visibility = View.GONE
            background = GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(Color.argb(248, 8, 14, 22), Color.argb(235, 8, 14, 22), Color.argb(180, 8, 14, 22)))
        }
        val titleTv = label("Options", 20f, Color.WHITE, true)
        box.addView(titleTv)
        box.addView(label("▲▼ Choose · OK Select · ◀ Close", 11f, C.muted, false).apply { setPadding(0, dp(4), 0, dp(14)) })
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(body) }
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        drawer = box; drawerTitle = titleTv; drawerBody = body
        return box
    }

    private fun drawerRow(primary: String, secondary: String = "", active: Boolean = false, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(11), dp(14), dp(11))
            background = drawerRowBg()
            isClickable = true; isFocusable = true
            addView(label(if (active) "✓  $primary" else primary, 15f, if (active) C.highlight else Color.WHITE, true))
            if (secondary.isNotBlank()) addView(label(secondary, 12f, C.muted, false).apply { setPadding(0, dp(3), 0, 0) })
            setOnClickListener { onClick() }
            setOnKeyListener { _, code, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (drawerSubMode != null) showDrawer(null) else hideDrawer()
                    true
                } else false
            }
        }

    private fun showDrawer(subMode: String? = null) {
        val box = drawer ?: return
        val body = drawerBody ?: return
        hidePanel()
        hideOsd()
        drawerSubMode = subMode
        body.removeAllViews()
        val ch = currentChannel()
        val pl = player

        when (subMode) {
            null -> {
                drawerTitle?.text = displayName(ch.name)
                val fav = LiveSession.isFavourite(prefs, ch)
                body.addView(drawerRow(if (fav) "★  Remove from favourites" else "☆  Add to favourites", "Long-press OK anytime") {
                    toggleCurrentFavourite(); showDrawer(null)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

                val aList = pl?.let { audioTracks(it.currentTracks) }.orEmpty()
                val curAudio = aList.indexOfFirst { (g, i) -> g.isTrackSelected(i) }.let { idx ->
                    if (idx >= 0) audioLabel(aList[idx].first.getTrackFormat(aList[idx].second), idx) else "Default"
                }
                body.addView(drawerRow("Audio track", if (aList.size > 1) "$curAudio (${aList.size} tracks)" else curAudio) {
                    showDrawer("audio")
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

                val sList = pl?.let { textTracks(it.currentTracks) }.orEmpty()
                val curSub = sList.firstOrNull { (g, i) -> g.isTrackSelected(i) }?.let { (g, i) -> textLabel(g.getTrackFormat(i)) } ?: "Off"
                body.addView(drawerRow("Subtitles", if (sList.isEmpty()) "None in stream" else curSub) {
                    showDrawer("subs")
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

                val resizeLabel = when (resizeMode) {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom (fill screen)"
                    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"
                    else -> "Fit (original ratio)"
                }
                body.addView(drawerRow("Aspect ratio", resizeLabel) {
                    cycleResize(); showDrawer(null)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

                if (Source.readProfile(prefs)?.type == "xtream" && ch.id.isNotBlank()) {
                    body.addView(drawerRow("Programme guide", "What's on next on this channel") {
                        showDrawer("guide")
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }

                if (ch.url.startsWith("http")) {
                    body.addView(drawerRow("Record channel", "Save 30m – 3h to device") {
                        showDrawer("record")
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }

                if (groups.size > 1) {
                    body.addView(drawerRow("Switch channel group", groups.getOrNull(groupIndex)?.name ?: "") {
                        hideDrawer(); showPanel(openGroups = true)
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }

                body.addView(drawerRow("Remote ▲ / ▼ key", if (upDownZaps) "Zap channels immediately" else "Open channel list") {
                    val next = if (upDownZaps) "list" else "zap"
                    prefs.edit().putString("tv_updown_mode", next).apply()
                    refreshHintLine()
                    showDrawer(null)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }

            "audio" -> {
                drawerTitle?.text = "Audio track"
                val list = pl?.let { audioTracks(it.currentTracks) }.orEmpty()
                if (list.isEmpty()) {
                    body.addView(drawerRow("Default audio", "No alternate audio tracks in this stream") { showDrawer(null) })
                } else {
                    list.forEachIndexed { idx, (g, i) ->
                        val fmt = g.getTrackFormat(i)
                        body.addView(drawerRow(audioLabel(fmt, idx), "", g.isTrackSelected(i)) {
                            selectAudio(g, i)
                            prefs.edit().putString("audio_lang", fmt.language ?: "").apply()
                            hideDrawer(); showOsd(2500L)
                        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }
                }
            }

            "subs" -> {
                drawerTitle?.text = "Subtitles"
                val list = pl?.let { textTracks(it.currentTracks) }.orEmpty()
                if (list.isEmpty()) {
                    body.addView(drawerRow("No subtitles available", "Try HD / FHD versions of this channel") { showDrawer(null) })
                } else {
                    val anyOn = list.any { (g, i) -> g.isTrackSelected(i) }
                    body.addView(drawerRow("Off", "", !anyOn) {
                        selectText(null, 0); prefs.edit().putBoolean("subs_on", false).apply(); hideDrawer()
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    list.forEach { (g, i) ->
                        val fmt = g.getTrackFormat(i)
                        body.addView(drawerRow(textLabel(fmt), "", g.isTrackSelected(i)) {
                            selectText(g, i)
                            prefs.edit().putBoolean("subs_on", true).putString("subs_lang", fmt.language ?: "").apply()
                            hideDrawer()
                        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }
                }
            }

            "record" -> {
                drawerTitle?.text = "Record ${displayName(ch.name)}"
                listOf("30 minutes" to 30, "1 hour" to 60, "2 hours" to 120, "3 hours" to 180).forEach { (lbl, mins) ->
                    body.addView(drawerRow(lbl, "Uses an extra account connection") {
                        hideDrawer(); startLiveRecord(ch, mins)
                    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }
            }

            "guide" -> {
                drawerTitle?.text = "TV Guide"
                val loading = drawerRow("Loading schedule…", "") {}
                body.addView(loading)
                val p = Source.readProfile(prefs)
                if (p != null && p.type == "xtream" && ch.id.isNotBlank()) {
                    epgPool.execute {
                        val now = System.currentTimeMillis() / 1000
                        val entries = try { Source.epg(p, ch.id).filter { it.stop > now }.take(12) } catch (_: Exception) { emptyList() }
                        runOnUiThread {
                            if (!drawerOpen || drawerSubMode != "guide" || isFinishing) return@runOnUiThread
                            body.removeAllViews()
                            if (entries.isEmpty()) {
                                body.addView(drawerRow("No guide data available", "") { showDrawer(null) })
                            } else {
                                entries.forEach { e ->
                                    val whenStr = "${if (e.isNow(now)) "NOW · " else ""}${timeFmt.format(Date(e.start * 1000))} – ${timeFmt.format(Date(e.stop * 1000))}"
                                    body.addView(drawerRow(e.title, whenStr, e.isNow(now)) { showDrawer(null) },
                                        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                                }
                            }
                            body.post { body.getChildAt(0)?.requestFocus() }
                        }
                    }
                }
            }
        }

        box.visibility = View.VISIBLE
        body.post { body.getChildAt(0)?.requestFocus() }
    }

    private fun hideDrawer() {
        drawerSubMode = null
        drawer?.visibility = View.GONE
        view.requestFocus()
    }

    private fun cycleResize() {
        resizeMode = when (resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        view.resizeMode = resizeMode
        prefs.edit().putInt("resize_mode", resizeMode).apply()
        val label = when (resizeMode) { AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"; AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Stretch"; else -> "Fit" }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- remote keys & Back

    private fun finishCleanly() {
        main.removeCallbacks(zapTune)
        main.removeCallbacks(numberCommit)
        finish()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            drawerOpen -> if (drawerSubMode != null) showDrawer(null) else hideDrawer()
            groupsOpen -> { panelGroupPane?.visibility = View.GONE; panelList?.requestFocus() }
            panelOpen -> hidePanel()
            numberBuffer.isNotEmpty() -> { main.removeCallbacks(numberCommit); numberBuffer.clear(); numberHud.visibility = View.GONE }
            live && prefs.getBoolean("double_back_exit", true) -> {
                val now = System.currentTimeMillis()
                if (now - lastBackMs <= 2200L) {
                    finishCleanly()
                } else {
                    lastBackMs = now
                    backPill.visibility = View.VISIBLE
                    main.removeCallbacks(backPillHide)
                    main.postDelayed(backPillHide, 2200L)
                }
            }
            else -> finishCleanly()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!live) return super.onKeyDown(keyCode, event)

        // Digits 0-9 work anytime overlays aren't open
        if (!panelOpen && !drawerOpen) {
            val digit = when (keyCode) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
                else -> -1
            }
            if (digit >= 0) { appendDigit(digit); return true }
        }

        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (drawerOpen) hideDrawer() else showDrawer()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_INFO) {
            if (panelOpen) hidePanel()
            if (drawerOpen) hideDrawer()
            if (infoCard.visibility == View.VISIBLE) hideOsd() else showOsd(6000L)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_GUIDE) {
            if (panelOpen) hidePanel() else showPanel()
            return true
        }

        // When channel overlay or actions drawer is open, let them handle D-pad naturally.
        if (panelOpen || drawerOpen || errorBox.visibility == View.VISIBLE) {
            return super.onKeyDown(keyCode, event)
        }

        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { zap(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (upDownZaps && channels.size > 1) zap(1) else showPanel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (upDownZaps && channels.size > 1) zap(-1) else showPanel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { recallPrevious(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { showDrawer(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event?.repeatCount == 0) event.startTracking()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (live && !panelOpen && !drawerOpen && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            toggleCurrentFavourite()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (live && !panelOpen && !drawerOpen && errorBox.visibility != View.VISIBLE &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
            event?.isTracking == true && !event.isCanceled
        ) {
            if (numberBuffer.isNotEmpty()) commitNumberEntry() else showPanel()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    // ---------------------------------------------------------------- lifecycle

    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemUi() }

    override fun onStart() {
        super.onStart()
        if (live) {
            val pl = LiveSession.claimPlayer(this)
            player = pl
            pl.addListener(playerListener)
            view.player = pl
            tuneCurrent(forceReload = false)
        } else {
            LiveSession.releaseNow()
            if (player == null) {
                val pl = LiveSession.buildPlayer(this)
                player = pl
                pl.addListener(playerListener)
                view.player = pl
                tuneCurrent(forceReload = true)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(zapTune)
        if (isFinishing) {
            if (live) {
                player?.removeListener(playerListener)
                view.player = null
                player = null
                if (LiveSession.previewWaiting) LiveSession.prepareHandoff()
                else LiveSession.releaseNow()
            } else {
                saveResume()
                player?.removeListener(playerListener)
                view.player = null
                player?.release()
                player = null
            }
        }
    }

    override fun onStop() {
        main.removeCallbacks(osdHide)
        main.removeCallbacks(panelHide)
        main.removeCallbacks(zapTune)
        main.removeCallbacks(numberCommit)
        main.removeCallbacks(backPillHide)
        if (live) {
            player?.removeListener(playerListener)
            view.player = null
            player = null
            LiveSession.releaseIfNotHandedOff()
        } else {
            saveResume()
            player?.removeListener(playerListener)
            view.player = null
            player?.release()
            player = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        epgPool.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("index", index)
        outState.putString("current_url", currentChannel().url)
        outState.putString("group_name", groups.getOrNull(groupIndex)?.name)
        super.onSaveInstanceState(outState)
    }
}
