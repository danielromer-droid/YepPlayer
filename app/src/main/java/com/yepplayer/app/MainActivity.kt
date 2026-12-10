package com.yepplayer.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import androidx.media3.common.MediaItem as ExoItem

@OptIn(UnstableApi::class)
class MainActivity : Activity() {
    private val pool = Executors.newSingleThreadExecutor()
    private val epgPool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val logoCache get() = LiveSession.logoCache
    private val failedLogos get() = LiveSession.failedLogos
    private val nowCache get() = LiveSession.nowCache
    private val nowLoading = HashSet<String>()
    private val detailsCache = HashMap<String, Details?>()
    private var profile: Profile? = null
    private val cache = mutableMapOf<String, List<MediaItem>>()
    private var back: (() -> Unit)? = null
    private var refreshList: (() -> Unit)? = null
    private var resumePreview: (() -> Unit)? = null
    private var detachPreview: (() -> Unit)? = null
    private var onMuteKey: (() -> Unit)? = null
    private var clockTick: Runnable? = null
    private var heroTick: Runnable? = null
    private var liveGroupName: String? = null // shown on the player's channel list
    private val prefs by lazy { getSharedPreferences("yepplayer", MODE_PRIVATE) }
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dayFmt = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    private val longDayFmt = SimpleDateFormat("EEEE d MMMM", Locale.getDefault())
    private val expFmt = SimpleDateFormat("d MMM yyyy", Locale.getDefault())

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val widthDp get() = resources.configuration.screenWidthDp
    private val medium get() = widthDp >= 600
    private val wide get() = widthDp >= 900
    private val isTv get() = (getSystemService(UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
    private val previewMode get() = prefs.getString("preview_mode", "auto") ?: "auto"
    private var previewMuted: Boolean
        get() = prefs.getBoolean("preview_muted", false)
        set(value) { prefs.edit().putBoolean("preview_muted", value).apply() }

    // Themed right-side TV drawer overlay (mounted on top of shell() without disturbing active video)
    private var screenHost: FrameLayout? = null
    private var drawerOverlay: FrameLayout? = null
    private var drawerBack: (() -> Unit)? = null
    private var drawerPrevFocus: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        C.load(prefs)
        window.statusBarColor = C.rail
        window.navigationBarColor = C.rail
        NetGuard.load(prefs); NetGuard.fileRoot = RecordingService.dir(this).canonicalPath
        profile = Source.readProfile(prefs)
        // Re-save once so an old plain-text password gets encrypted.
        profile?.let { if (prefs.getString("profile", "")?.contains("\"password\"") == true) Source.saveProfile(prefs, it) }
        val openRec = intent?.getStringExtra("open") == "recordings"
        val lastLive = prefs.getString("last_live_url", null)
        when {
            openRec -> recordings()
            profile != null && !lastLive.isNullOrBlank() && prefs.getBoolean("start_on_last_live", false) -> bootLastLive(lastLive)
            else -> home()
        }
    }

    /** Boots straight into the last watched live channel (TV real-television mode); Back lands on Home. */
    private fun bootLastLive(lastUrl: String) {
        home()
        val p = profile ?: return
        pool.execute {
            val list = cache["live"] ?: try { Source.load(p, "live").also { l -> runOnUiThread { cache["live"] = l } } } catch (_: Exception) { null }
            val ch = list?.firstOrNull { it.url == lastUrl }
            runOnUiThread {
                if (ch != null && !isFinishing && !(prefs.getString("pin", null) != null && isRestricted(ch))) {
                    playLive(ch, list)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra("open") == "recordings") recordings()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val db = drawerBack
        if (drawerOverlay != null) {
            if (db != null) db() else closeDrawer()
            return
        }
        val b = back
        if (b != null) b() else super.onBackPressed()
    }

    override fun onStop() {
        detachPreview?.invoke()
        LiveSession.releaseIfNotHandedOff()
        super.onStop()
    }

    /** Back from full screen: reclaim the still-playing ExoPlayer with zero re-buffer. */
    override fun onRestart() {
        super.onRestart()
        val resume = resumePreview
        if (resume != null) resume() else LiveSession.releaseIfUnclaimed()
    }

    // ---------------------------------------------------------------- building blocks

    private fun shape(color: Int, radiusDp: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat(); if (stroke != null) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
    }

    /** Background that shows a crisp high-contrast TV focus ring and a lighter fill when pressed. */
    private fun focusable(color: Int, radiusDp: Int, stroke: Int? = C.border, selected: Int? = null): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(if (selected != null) selected else C.panel2, radiusDp, Color.WHITE, 3))
        addState(intArrayOf(android.R.attr.state_pressed), shape(C.accentTint, radiusDp, Color.WHITE, 2))
        if (selected != null) addState(intArrayOf(android.R.attr.state_selected), shape(selected, radiusDp, null))
        addState(intArrayOf(), shape(color, radiusDp, stroke))
    }

    /** List/grid selector for TV remotes: a bright frame drawn on top of the focused row, so it is always visible. */
    private fun tvSelector(radiusDp: Int): Drawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), shape(C.accentTint, radiusDp, Color.WHITE, 3))
        addState(intArrayOf(android.R.attr.state_focused), shape(Color.argb(46, Color.red(C.accent), Color.green(C.accent), Color.blue(C.accent)), radiusDp, Color.WHITE, 3))
        addState(intArrayOf(), shape(Color.TRANSPARENT, radiusDp))
    }

    private fun text(value: CharSequence, size: Float, color: Int = C.text, weight: Int = 400, lines: Int = 1): TextView = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        typeface = if (android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, weight, false) else if (weight >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
        includeFontPadding = false
    }

    private fun icon(res: Int, tint: Int, sizeDp: Int = 22): ImageView = ImageView(this).apply {
        setImageResource(res); imageTintList = ColorStateList.valueOf(tint)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun clickable(v: View, onClick: () -> Unit) = v.apply {
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
        if (medium && onFocusChangeListener == null) {
            setOnFocusChangeListener { view, has ->
                val s = if (has) 1.03f else 1f
                view.animate().scaleX(s).scaleY(s).setDuration(110).start()
                view.elevation = if (has) dp(6).toFloat() else 0f
            }
        }
    }

    private fun iconButton(res: Int, desc: String, sizeDp: Int = 44, bg: Int = C.panel, onClick: () -> Unit): FrameLayout = FrameLayout(this).apply {
        contentDescription = desc
        background = focusable(bg, sizeDp / 2, C.border)
        addView(icon(res, C.text, 20), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        clickable(this, onClick)
    }

    private fun pill(label: String, primary: Boolean = false, iconRes: Int? = null, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        setPadding(dp(18), 0, dp(18), 0)
        background = if (primary) focusable(C.accent, 22, null, C.accent) else focusable(C.panel, 22, C.border)
        if (iconRes != null) addView(icon(iconRes, if (primary) C.onAccent else C.text, 16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8) })
        addView(text(label, 14f, if (primary) C.onAccent else C.text, if (primary) 700 else 600))
        layoutParams = LinearLayout.LayoutParams(-2, dp(44))
        clickable(this, onClick)
    }

    /** Layout params: [w]/[h] in px (or -1/-2), margins in dp. */
    private fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(l), dp(t), dp(r), dp(b)) }

    private fun badge(label: String, bg: Int, fg: Int = Color.WHITE) = text(label, 10f, fg, 800).apply {
        letterSpacing = 0.08f; setPadding(dp(7), dp(3), dp(7), dp(3)); background = shape(bg, 6)
    }

    // ---------------------------------------------------------------- recent searches (last 5)

    private fun recentSearches(): List<String> = try {
        JSONArray(prefs.getString("recent_searches", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } }
    } catch (_: Exception) { emptyList() }

    private fun saveRecentSearches(list: List<String>) =
        prefs.edit().putString("recent_searches", JSONArray(list.take(5)).toString()).apply()

    /** Newest first, no duplicates (ignoring case), at most 5. A longer version of the newest word replaces it. */
    private fun rememberSearch(q: String) {
        val w = q.trim().take(60)
        if (w.length < 2) return
        val old = recentSearches().toMutableList()
        if (old.isNotEmpty() && (w.startsWith(old[0], true) || old[0].startsWith(w, true)) && old[0].length <= w.length) old.removeAt(0)
        old.removeAll { it.equals(w, true) }
        saveRecentSearches(listOf(w) + old)
    }

    private fun openKeyboard(input: EditText) {
        input.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        input.post { if (!imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)) imm.toggleSoftInput(android.view.inputmethod.InputMethodManager.SHOW_FORCED, 0) }
    }

    private fun searchBox(hint: String, onChange: (String) -> Unit, onSubmit: ((String) -> Unit)? = null): Pair<LinearLayout, EditText> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(6), 0); background = shape(C.panel, 22, C.border)
        }
        box.addView(icon(R.drawable.ic_search, C.muted, 17))
        lateinit var input: EditText
        var popup: PopupWindow? = null
        val saveLater = Runnable { rememberSearch(input.text.toString()) }
        val clear = FrameLayout(this).apply {
            contentDescription = "Clear search"; visibility = View.GONE
            background = focusable(C.panel2, 16, null)
            addView(icon(R.drawable.ic_close, C.text, 14), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        }

        fun showRecent() {
            popup?.dismiss(); popup = null
            val words = recentSearches()
            if (words.isEmpty() || input.text.isNotEmpty() || !input.hasFocus() || box.windowToken == null) return
            val list = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(8), dp(6), dp(8)); background = shape(C.panel, 18, C.border)
                elevation = dp(12).toFloat()
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(2), dp(4), dp(4)) }
            head.addView(text("RECENT SEARCHES", 11f, C.soft, 800).apply { letterSpacing = 0.1f }, lp(0, -2, 1f))
            val wipe = text("Clear all", 12f, C.muted, 600).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); background = focusable(C.panel, 12, null) }
            clickable(wipe) { saveRecentSearches(emptyList()); popup?.dismiss() }
            head.addView(wipe)
            list.addView(head)
            val typeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), 0)
                background = focusable(C.panel, 12, null)
                addView(text("⌨", 16f, C.soft, 800))
                addView(text("Type a new search", 15f, C.soft, 800).apply { setPadding(dp(12), 0, 0, 0) }, lp(0, -2, 1f))
            }
            clickable(typeRow) { popup?.dismiss(); openKeyboard(input) }
            list.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; addView(typeRow, lp(0, dp(44), 1f)) })
            words.forEach { w ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val pick = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), 0)
                    background = focusable(C.panel, 12, null)
                    addView(icon(R.drawable.ic_history, C.muted, 16))
                    addView(text(w, 15f, C.text, 600).apply { setPadding(dp(12), 0, 0, 0) }, lp(0, -2, 1f))
                }
                clickable(pick) {
                    popup?.dismiss()
                    input.setText(w); input.setSelection(w.length)
                    rememberSearch(w)
                    onSubmit?.invoke(w)
                }
                row.addView(pick, lp(0, dp(44), 1f))
                val del = FrameLayout(this).apply {
                    contentDescription = "Remove $w"; background = focusable(C.panel, 18, null)
                    addView(icon(R.drawable.ic_close, C.muted, 13), FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER))
                }
                clickable(del) { saveRecentSearches(recentSearches().filterNot { it.equals(w, true) }); popup?.dismiss(); input.requestFocus(); showRecent() }
                row.addView(del, lp(dp(36), dp(36), l = 4))
                list.addView(row)
            }
            popup = PopupWindow(list, box.width.coerceAtLeast(dp(260)), ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
                inputMethodMode = PopupWindow.INPUT_METHOD_NEEDED
                isOutsideTouchable = true
                setBackgroundDrawable(null)
                setOnDismissListener { if (popup === this) popup = null }
                showAsDropDown(box, 0, dp(8))
            }
        }

        input = EditText(this).apply {
            this.hint = hint; setHintTextColor(C.muted); setTextColor(C.text); textSize = 14f
            background = null; setSingleLine(true); setPadding(dp(10), 0, dp(6), 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty().trim()
                    clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    main.removeCallbacks(saveLater)
                    if (q.isEmpty()) showRecent() else {
                        popup?.dismiss()
                        if (onSubmit == null) main.postDelayed(saveLater, 2500) // live filters: remember after a pause
                    }
                    onChange(q)
                }
            })
            setOnEditorActionListener { v, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_DONE) {
                    val q = v.text.toString().trim()
                    main.removeCallbacks(saveLater); rememberSearch(q); popup?.dismiss()
                    onSubmit?.invoke(q); onSubmit != null
                } else false
            }
            setOnFocusChangeListener { _, has ->
                box.background = if (has) shape(C.panel, 22, Color.WHITE, 3) else shape(C.panel, 22, C.border)
                if (has) post { showRecent() } else main.postDelayed({ if (popup?.isFocusable != true) popup?.dismiss() }, 150) }
            setOnClickListener { if (popup == null) showRecent() }
            // TV remote: Down moves into the recent list.
            setOnKeyListener { _, code, ev ->
                val pw = popup
                // TV remote OK (or Enter on an empty box): show the last searches first (top row types a new one); no history -> keyboard.
                val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || (code == KeyEvent.KEYCODE_ENTER && input.text.isEmpty())
                if (ok && ev.action == KeyEvent.ACTION_UP) {
                    if (input.text.isEmpty() && recentSearches().isNotEmpty()) {
                        if (popup?.isShowing != true) showRecent()
                        popup?.let { p2 ->
                            p2.isFocusable = true; p2.update()
                            p2.contentView.post { (p2.contentView as? ViewGroup)?.getChildAt(1)?.let { (it as ViewGroup).getChildAt(0).requestFocus() } }
                        } ?: openKeyboard(input)
                    } else openKeyboard(input)
                    true
                }
                else if (ok) true else if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.action == KeyEvent.ACTION_DOWN && pw != null && pw.isShowing) {
                    pw.isFocusable = true; pw.update()
                    pw.contentView.post { (pw.contentView as? ViewGroup)?.getChildAt(1)?.let { (it as ViewGroup).getChildAt(0).requestFocus() } }
                    true
                } else false
            }
        }
        clickable(clear) { input.setText(""); openKeyboard(input) }
        box.addView(input, lp(0, -1, 1f))
        box.addView(clear, lp(dp(32), dp(32)))
        box.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { main.removeCallbacks(saveLater); popup?.dismiss() }
        })
        return box to input
    }

    /** Side rail (expands with labels on TV focus) + content area + themed drawer host. Returns content container. */
    private fun shell(active: String): LinearLayout {
        LiveSession.previewWaiting = false
        detachPreview?.invoke(); detachPreview = null
        onMuteKey = null
        closeDrawer(restoreFocus = false)
        stopPreview()
        window.statusBarColor = C.rail; window.navigationBarColor = C.rail
        refreshList = null
        resumePreview = null
        clockTick?.let { main.removeCallbacks(it) }; clockTick = null
        heroTick?.let { main.removeCallbacks(it) }; heroTick = null
        liveGroupName = null

        val safeH = if (isTv) dp(20) else 0
        val safeV = if (isTv) dp(12) else 0
        val collapsedW = dp(if (medium) 74 else 62)
        val expandedW = dp(214)

        val host = FrameLayout(this).apply {
            setBackgroundColor(C.rail)
            fitsSystemWindows = true
            setPadding(safeH, safeV, safeH, safeV)
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(C.bg) }
        host.addView(content, FrameLayout.LayoutParams(-1, -1).apply { leftMargin = collapsedW })

        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.rail)
            setPadding(dp(10), dp(16), dp(10), dp(12))
            elevation = dp(8).toFloat()
        }

        val railLabels = mutableListOf<TextView>()
        val railButtons = mutableListOf<View>()
        var railExpanded = false
        val collapseCheck = Runnable {
            if (railButtons.none { it.hasFocus() } && railExpanded) {
                railExpanded = false
                railLabels.forEach { it.visibility = View.GONE }
                rail.layoutParams = (rail.layoutParams as FrameLayout.LayoutParams).apply { width = collapsedW }
                rail.background = null
                rail.setBackgroundColor(C.rail)
            }
        }
        fun setRailExpanded(on: Boolean) {
            if (!medium) return
            main.removeCallbacks(collapseCheck)
            if (on) {
                if (!railExpanded) {
                    railExpanded = true
                    railLabels.forEach { it.visibility = View.VISIBLE }
                    rail.layoutParams = (rail.layoutParams as FrameLayout.LayoutParams).apply { width = expandedW }
                    rail.background = GradientDrawable().apply {
                        setColor(Color.argb(248, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)))
                        setStroke(dp(1), C.border)
                    }
                }
            } else {
                main.postDelayed(collapseCheck, 45L)
            }
        }

        // Top brand row (logo + expandable YepPlayer wordmark)
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = focusable(Color.TRANSPARENT, 14, null)
        }
        val mark = ImageView(this).apply { setImageResource(R.drawable.yep_logo); contentDescription = "YepPlayer"; scaleType = ImageView.ScaleType.FIT_CENTER }
        brandRow.addView(mark, lp(dp(if (medium) 44 else 40), dp(if (medium) 44 else 40)))
        val brandLabel = text(SpannableStringBuilder("YepPlayer").apply {
            setSpan(ForegroundColorSpan(C.accent), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }, 18f, Color.WHITE, 800).apply { setPadding(dp(10), 0, 0, 0); visibility = View.GONE }
        brandRow.addView(brandLabel)
        railLabels.add(brandLabel)
        brandRow.isClickable = true; brandRow.isFocusable = true
        brandRow.setOnClickListener { home() }
        brandRow.setOnFocusChangeListener { _, has -> setRailExpanded(has) }
        railButtons.add(brandRow)
        rail.addView(brandRow, lp(-1, -2, b = 12))

        val railItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var target = railItems
        fun item(res: Int, key: String, desc: String, go: () -> Unit): View {
            val on = key == active
            val f = LinearLayout(this).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                contentDescription = desc
                setPadding(dp(14), 0, dp(12), 0)
                background = focusable(if (on) C.panel2 else Color.TRANSPARENT, 14, null)
                addView(icon(res, if (on) Color.WHITE else C.muted, 22))
                val lbl = text(desc, 14f, if (on) Color.WHITE else C.text2, if (on) 700 else 600).apply {
                    setPadding(dp(14), 0, 0, 0); visibility = View.GONE
                }
                railLabels.add(lbl)
                addView(lbl, lp(0, -2, 1f))
            }
            f.isClickable = true; f.isFocusable = true
            f.setOnClickListener { go() }
            f.setOnFocusChangeListener { view, has ->
                setRailExpanded(has)
                if (medium) {
                    val s = if (has) 1.03f else 1f
                    view.animate().scaleX(s).scaleY(s).setDuration(100).start()
                }
            }
            railButtons.add(f)
            target.addView(f, lp(-1, dp(46), b = 6))
            return f
        }
        item(R.drawable.ic_home, "home", "Home") { home() }
        item(R.drawable.ic_live, "live", "Live TV") { load("live") }
        item(R.drawable.ic_movie, "vod", "Movies") { load("vod") }
        item(R.drawable.ic_series, "series", "Series") { load("series") }
        item(R.drawable.ic_guide, "guide", "TV Guide") { load("live", guide = true) }
        item(R.drawable.ic_star, "favs", "Favourites") { browse("favs", favourites(), "Favourites") }
        item(R.drawable.ic_sport, "sports", "Sports") { sports() }
        val lastScrollItem = item(R.drawable.ic_record, "recordings", "Recordings") { recordings() }
        rail.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(railItems) }, lp(-1, 0, 1f))
        target = rail
        val settingsItem = item(R.drawable.ic_settings, "settings", "Settings") { settings() }
        lastScrollItem.nextFocusDownId = settingsItem.id
        settingsItem.nextFocusUpId = lastScrollItem.id

        host.addView(rail, FrameLayout.LayoutParams(collapsedW, -1, Gravity.START))
        screenHost = host
        setContentView(host)
        return content
    }

    // ---------------------------------------------------------------- themed TV side drawer

    private data class DrawerRow(
        val title: String,
        val value: String = "",
        val selected: Boolean = false,
        val onClick: () -> Unit
    )

    private fun closeDrawer(restoreFocus: Boolean = true) {
        val ov = drawerOverlay ?: return
        screenHost?.removeView(ov)
        drawerOverlay = null
        drawerBack = null
        val prev = drawerPrevFocus
        drawerPrevFocus = null
        if (restoreFocus && prev != null && prev.isAttachedToWindow) prev.post { prev.requestFocus() }
    }

    /** Slides a dark, D-pad-first right-hand drawer over the current screen without stopping live video. */
    private fun showDrawer(
        titleText: String,
        subtitleText: String = "▲▼ Navigate · OK Select · ◀ Close",
        badgeText: String = "",
        rows: List<DrawerRow>,
        focusIndex: Int = 0,
        onBackInDrawer: (() -> Unit)? = null
    ) {
        val host = screenHost ?: return
        if (drawerOverlay == null) drawerPrevFocus = currentFocus
        drawerOverlay?.let { host.removeView(it) }

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(150, 4, 8, 14))
            isClickable = true
            elevation = dp(20).toFloat()
            setOnClickListener { closeDrawer() }
        }
        val panelW = dp(if (wide) 400 else if (medium) 340 else 300)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(20))
            background = shape(Color.argb(248, Color.red(C.rail), Color.green(C.rail), Color.blue(C.rail)), 0, C.border)
            isClickable = true
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(titleText, 21f, Color.WHITE, 800), lp(0, -2, 1f))
        if (badgeText.isNotBlank()) head.addView(badge(badgeText, C.panel2, C.accent))
        panel.addView(head)
        panel.addView(text(subtitleText, 12f, C.muted, 500).apply { setPadding(0, dp(5), 0, dp(14)) })

        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rowViews = mutableListOf<View>()
        rows.forEach { item ->
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = focusable(if (item.selected) C.panel2 else C.panel, 12, if (item.selected) C.accent else C.border)
            }
            val labelText = if (item.selected) "✓  ${item.title}" else item.title
            r.addView(text(labelText, 15f, if (item.selected) C.highlight else C.text, 700), lp(0, -2, 1f))
            if (item.value.isNotBlank()) {
                r.addView(text(item.value, 13f, C.muted, 600).apply { setPadding(dp(10), 0, 0, 0) })
            }
            clickable(r) { item.onClick() }
            r.setOnKeyListener { _, code, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (onBackInDrawer != null) onBackInDrawer() else closeDrawer()
                    true
                } else false
            }
            rowViews.add(r)
            listCol.addView(r, lp(-1, -2, b = 8))
        }
        panel.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFocusable = false; addView(listCol) }, lp(-1, 0, 1f))
        overlay.addView(panel, FrameLayout.LayoutParams(panelW, -1, Gravity.END))
        host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        drawerOverlay = overlay
        drawerBack = onBackInDrawer ?: { closeDrawer() }
        rowViews.getOrNull(focusIndex.coerceIn(0, (rowViews.size - 1).coerceAtLeast(0)))?.let { target ->
            target.post { target.requestFocus() }
        }
    }

    // ---------------------------------------------------------------- home

    private fun greeting(): String {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when { h < 12 -> "Good morning"; h < 18 -> "Good afternoon"; else -> "Good evening" }
    }

    /** Home: the full-screen suggestions page on TVs and tablets (unless switched off), the classic page otherwise. */
    private fun home() {
        if (medium && profile != null && prefs.getBoolean("start_page", true)) startPage() else classicHome()
    }

    private fun classicHome() {
        val content = shell("home")
        back = null
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 32 else 16), dp(22), dp(if (medium) 32 else 16), dp(22)) }
        scroll.addView(page)
        content.addView(scroll, lp(-1, -1))

        // Header: brand + date, search, clock + account.
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(text(SpannableStringBuilder("YepPlayer").apply { setSpan(ForegroundColorSpan(C.accent), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }, 26f, C.text, 800))
        brand.addView(text("${greeting()} · ${longDayFmt.format(Date())}", 13f, C.muted).apply { setPadding(0, dp(4), 0, 0) })
        header.addView(brand, lp(0, -2, 1f))
        if (medium) {
            val (box, input) = searchBox("Search channels, movies, series", {}) { q -> globalSearch(q) }
            header.addView(box, lp(dp(300), dp(46), r = 0))
        }
        val clockCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END; setPadding(dp(16), 0, 0, 0) }
        val clock = text(timeFmt.format(Date()), 24f, C.text, 700)
        clockCol.addView(clock)
        val acct = text(accountLine(), 12f, C.muted).apply { setPadding(0, dp(4), 0, 0) }
        clockCol.addView(acct)
        header.addView(clockCol)
        if (!medium) header.addView(iconButton(R.drawable.ic_search, "Search") { searchDialog() }, lp(dp(44), dp(44), l = 8))
        page.addView(header)
        clockTick = object : Runnable { override fun run() { clock.text = timeFmt.format(Date()); main.postDelayed(this, 20_000) } }.also { main.postDelayed(it, 20_000) }
        refreshAccount { acct.text = accountLine() }

        if (profile == null) {
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = shape(C.panel, 22, C.border); setPadding(dp(24), dp(22), dp(24), dp(22)) }
            card.addView(text("Welcome to YepPlayer", 24f, C.text, 800))
            card.addView(text("Add your Xtream Codes account or an M3U playlist to bring your live channels, films and series together.", 14f, C.text2, 400, 3).apply { setPadding(0, dp(8), 0, dp(16)) })
            card.addView(pill("Connect a playlist", true) { configure() })
            page.addView(card, lp(-1, -2, t = 22))
        }

        // Big tiles.
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tile(res: Int, title: String, sub: String, primary: Boolean, weight: Float, go: () -> Unit) {
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = if (primary) focusable(C.accent, 22, null) else focusable(C.panel, 22, C.border)
                setPadding(dp(if (medium) 24 else 14), dp(20), dp(14), dp(18))
            }
            t.addView(icon(res, if (primary) C.onAccent else C.highlight, if (medium) 40 else 30))
            t.addView(View(this), lp(1, 0, 1f))
            t.addView(text(title, if (medium) 28f else 19f, if (primary) C.onAccent else C.text, 800))
            t.addView(text(sub, 13f, if (primary) C.onAccent else C.muted).apply { setPadding(0, dp(6), 0, 0) })
            clickable(t, go)
            tiles.addView(t, lp(0, -1, weight, r = 8, l = 8))
        }
        val tv = homeTvTile()
        tiles.addView(tv, lp(0, -1, 1.35f, r = 8, l = 8))
        tile(R.drawable.ic_movie, "Movies", countLine("vod", "titles", "Your film library"), false, 1f) { load("vod") }
        tile(R.drawable.ic_series, "Series", countLine("series", "shows", "Seasons & episodes"), false, 1f) { load("series") }
        page.addView(tiles, lp(-1, dp(if (medium) 210 else 150), t = 22, l = -8, r = -8))

        // Shortcuts.
        val shortcuts = GridLayoutCompat(if (medium) 4 else 2)
        fun shortcut(res: Int, label: String, go: () -> Unit) {
            val s = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = focusable(C.panel, 16, C.border); setPadding(dp(18), 0, dp(12), 0)
            }
            s.addView(icon(res, C.soft, 22))
            s.addView(text(label, 15f, C.text, 600).apply { setPadding(dp(12), 0, 0, 0) })
            clickable(s, go)
            shortcuts.add(s, dp(60))
        }
        shortcut(R.drawable.ic_guide, "TV Guide") { load("live", guide = true) }
        shortcut(R.drawable.ic_replay, "Catch-up") { load("live", catchupOnly = true) }
        shortcut(R.drawable.ic_star, "Favourites") { browse("favs", favourites(), "Favourites") }
        shortcut(R.drawable.ic_record, "Recordings") { recordings() }
        page.addView(shortcuts.view, lp(-1, -2, t = 14))

        // Continue watching.
        val rec = recent()
        if (rec.isNotEmpty()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
            row.addView(text("Continue watching", 18f, C.text, 700), lp(0, -2, 1f))
            row.addView(text("Recently watched", 13f, C.muted))
            page.addView(row, lp(-1, -2, t = 24))
            val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rec.take(12).forEach { item -> strip.addView(recentCard(item), lp(dp(210), -2, r = 14)) }
            page.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(strip) }, lp(-1, -2, t = 12))
        }
        tv.post { tv.requestFocus() } // the remote starts on Live TV
        page.addView(text("Only use streams and playlists you are authorised to access.", 11f, C.faint, 400, 2).apply { gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) }, lp(-1, -2))
    }


    // ---------------------------------------------------------------- start page (full-screen suggestions)

    private class Slide(
        val tag: String, val tagColor: Int, val why: String, val title: String, var meta: String, var rating: String,
        var plot: String, val play: String, var image: String, val item: MediaItem?, val siblings: List<MediaItem>, val live: Boolean,
        val order: Int = 50 // lower comes first: top films/series, then continue watching, live, sport
    )

    private val enRx = Regex("(^|[^a-z])(en|eng|english|anglais|uk|usa|us|gb|united kingdom)([^a-z]|$)", RegexOption.IGNORE_CASE)
    private val frRx = Regex("(^|[^a-z])(fr|fra|french|fran[cç]ais|france|vf|vff|vfq|vostfr|truefrench)([^a-z]|$)", RegexOption.IGNORE_CASE)
    private val topRx = Regex("top|popular|populaire|trending|tendance|box ?office|most watched|les plus vus|best of|meilleur", RegexOption.IGNORE_CASE)
    /** "EN", "FR" or "" from the item's group and name, as providers label them (e.g. "EN | Netflix", "FR - Films VF"). */
    private fun langOf(i: MediaItem): String {
        val prefix = i.category.take(12) + " " + i.name.take(8)
        return when { frRx.containsMatchIn(prefix) || frRx.containsMatchIn(i.category) -> "FR"; enRx.containsMatchIn(prefix) || enRx.containsMatchIn(i.category) -> "EN"; else -> "" }
    }

    private fun ratingOf(r: String) = r.replace(',', '.').toDoubleOrNull() ?: 0.0

    private fun startPage() {
        val content = shell("home")
        back = null
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        content.addView(frame, lp(-1, -1))

        val backdrop = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageResource(R.drawable.home_glow) }
        frame.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        val pv = PlayerView(this).apply { useController = false; setShutterBackgroundColor(Color.TRANSPARENT); visibility = View.INVISIBLE; isFocusable = false }
        frame.addView(pv, FrameLayout.LayoutParams(-1, -1))
        val shade = Color.rgb(5, 4, 10)
        frame.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(Color.argb(235, 5, 4, 10), Color.argb(170, 5, 4, 10), Color.argb(0, 5, 4, 10)))
        }, FrameLayout.LayoutParams(-1, -1))
        frame.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(245, Color.red(shade), Color.green(shade), Color.blue(shade)), Color.argb(0, 5, 4, 10)))
        }, FrameLayout.LayoutParams(-1, dp(260), Gravity.BOTTOM))

        // Top bar: greeting + clock, search.
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(36), dp(22), dp(28), 0) }
        top.addView(text(SpannableStringBuilder("YepPlayer").apply { setSpan(ForegroundColorSpan(C.accent), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }, 22f, Color.WHITE, 800))
        val clock = text("${greeting()} · ${timeFmt.format(Date())}", 13f, Color.rgb(214, 210, 230)).apply { setPadding(dp(14), 0, 0, 0) }
        top.addView(clock, lp(0, -2, 1f))
        top.addView(iconButton(R.drawable.ic_search, "Search", 46, Color.argb(215, 26, 22, 41)) { searchDialog() })
        frame.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        clockTick = object : Runnable { override fun run() { clock.text = "${greeting()} · ${timeFmt.format(Date())}"; main.postDelayed(this, 20_000) } }.also { main.postDelayed(it, 20_000) }

        // Suggestion text + buttons.
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(48), 0, 0, 0) }
        val tags = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tag = badge("", C.accent).apply { textSize = 11f; setPadding(dp(10), dp(5), dp(10), dp(5)) }
        val why = text("", 12f, Color.WHITE, 700).apply { setPadding(dp(10), dp(5), dp(10), dp(5)); background = shape(Color.argb(215, 26, 22, 41), 6) }
        tags.addView(tag); tags.addView(why, lp(-2, -2, l = 8))
        info.addView(tags)
        val title = text("", 40f, Color.WHITE, 900, 2).apply { setLineSpacing(0f, 0.95f) }
        info.addView(title, lp(dp(620), -2, t = 12))
        val metaRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val meta = text("", 15f, Color.rgb(233, 230, 245), 700)
        val rating = text("", 13f, C.gold, 800).apply { setPadding(dp(10), dp(3), dp(10), dp(3)); background = shape(Color.TRANSPARENT, 13, C.gold, 2) }
        metaRow.addView(meta); metaRow.addView(rating, lp(-2, -2, l = 12))
        info.addView(metaRow, lp(-2, -2, t = 10))
        val plot = text("", 15f, Color.rgb(214, 210, 230), 400, 3).apply { setLineSpacing(0f, 1.3f) }
        info.addView(plot, lp(dp(560), -2, t = 10))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dark = Color.argb(215, 26, 22, 41)
        fun round(label: String, desc: String, size: Int, onClick: () -> Unit) = FrameLayout(this).apply {
            contentDescription = desc
            background = focusable(dark, size / 2, null)
            addView(text(label, 20f, Color.WHITE, 800).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
            clickable(this, onClick)
        }
        // Round play button: accent gradient with an outlined triangle; white frame when the remote is on it.
        val play = FrameLayout(this).apply {
            contentDescription = "Play"
            val dim = Color.rgb((Color.red(C.accent) * 0.62).toInt(), (Color.green(C.accent) * 0.62).toInt(), (Color.blue(C.accent) * 0.62).toInt())
            val light = Color.rgb(Color.red(C.accent) + (255 - Color.red(C.accent)) / 3, Color.green(C.accent) + (255 - Color.green(C.accent)) / 3, Color.blue(C.accent) + (255 - Color.blue(C.accent)) / 3)
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(light, C.accent, dim)).apply { shape = GradientDrawable.OVAL }
            foreground = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(3), Color.WHITE) })
                addState(intArrayOf(), GradientDrawable().apply { shape = GradientDrawable.OVAL })
            }
            elevation = dp(8).toFloat()
            addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_play_outline); setPadding(dp(3), 0, 0, 0) }, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        }
        val playLabel = text("", 17f, Color.WHITE, 800)
        var index = 0
        val slides = mutableListOf<Slide>()
        lateinit var show: (Int) -> Unit
        var touched = false
        val prev = round("‹", "Previous", 52) { touched = true; if (slides.size > 1) show((index - 1 + slides.size) % slides.size) }
        val infoBtn = round("i", "More information", 52) {}
        val next = round("›", "Next", 52) { touched = true; if (slides.size > 1) show((index + 1) % slides.size) }
        buttons.addView(prev, lp(dp(52), dp(52)))
        buttons.addView(play, lp(dp(76), dp(76), l = 14))
        buttons.addView(playLabel, lp(-2, -2, l = 14, r = 8))
        buttons.addView(infoBtn, lp(dp(52), dp(52), l = 8))
        buttons.addView(next, lp(dp(52), dp(52), l = 12))
        info.addView(buttons, lp(-2, -2, t = 22))
        frame.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { bottomMargin = dp(70) })

        // Dots, caption, bottom buttons.
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, 0, 0, dp(22)) }
        val dots = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        bottom.addView(dots, lp(-2, dp(6)))
        bottom.addView(text("Suggestions mix what you watch most with what's new on your playlist", 12f, C.muted).apply { gravity = Gravity.CENTER }, lp(-2, -2, t = 14))
        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun navBtn(res: Int, label: String, go: () -> Unit) {
            val b = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(20), 0, dp(22), 0)
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), shape(Color.argb(235, 26, 22, 41), 25, Color.WHITE, 3))
                    addState(intArrayOf(), shape(Color.argb(225, 26, 22, 41), 25, C.border))
                }
                addView(icon(res, C.soft, 18))
                addView(text(label, 15f, Color.WHITE, 700).apply { setPadding(dp(10), 0, 0, 0) })
            }
            clickable(b, go)
            nav.addView(b, lp(-2, dp(50), l = 6, r = 6))
        }
        navBtn(R.drawable.ic_live, "Live TV") { load("live") }
        navBtn(R.drawable.ic_movie, "Movies") { load("vod") }
        navBtn(R.drawable.ic_series, "Series") { load("series") }
        navBtn(R.drawable.ic_sport, "Sports") { sports() }
        navBtn(R.drawable.ic_star, "Favourites") { browse("favs", favourites(), "Favourites") }
        bottom.addView(nav, lp(-2, -2, t = 14))
        frame.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // ---- showing a slide
        val welcome = Slide("YEPPLAYER", C.accent, "Welcome back", "Live TV, films and series", "Your suggestions are loading", "",
            "Watch a few channels, films or series and this page fills itself with suggestions.", "Live TV", "", null, emptyList(), false)
        var startListener: Player.Listener? = null
        fun detachStartVideo() {
            startListener?.let { LiveSession.player?.removeListener(it) }
            startListener = null
            pv.player = null
        }
        fun stopVideo() { detachStartVideo(); stopPreview(); pv.visibility = View.INVISIBLE }
        fun startVideo(item: MediaItem) {
            if (previewMode == "off") { stopVideo(); return }
            if (prefs.getString("pin", null) != null && isRestricted(item)) { stopVideo(); return }
            detachStartVideo()
            val listener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (!LiveSession.triedFallback && item.url.endsWith(".m3u8")) {
                        LiveSession.tune(this@MainActivity, item.url.removeSuffix(".m3u8") + ".ts", fallback = true, muted = previewMuted)
                    } else pv.visibility = View.INVISIBLE
                }
                override fun onRenderedFirstFrame() { pv.visibility = View.VISIBLE }
            }
            startListener = listener
            val pl = if (LiveSession.isSameStream(item.url)) {
                LiveSession.claimPlayer(this).also {
                    it.volume = if (previewMuted) 0f else 1f
                    if (it.playbackState == Player.STATE_READY) pv.visibility = View.VISIBLE
                }
            } else {
                pv.visibility = View.INVISIBLE
                LiveSession.tune(this, item.url, fallback = false, muted = previewMuted)
            }
            pl.addListener(listener)
            pv.player = pl
            detachPreview = { detachStartVideo() }
            LiveSession.previewWaiting = true
        }
        fun paintDots() {
            dots.removeAllViews()
            val n = slides.size.coerceAtLeast(1)
            for (j in 0 until n) dots.addView(View(this).apply { background = shape(if (j == index) Color.WHITE else Color.argb(90, 255, 255, 255), 3) }, lp(dp(if (j == index) 34 else 10), dp(5), l = 4, r = 4))
        }
        fun fill(s: Slide) {
            tag.text = s.tag; tag.background = shape(s.tagColor, 6)
            why.text = s.why; why.visibility = if (s.why.isBlank()) View.GONE else View.VISIBLE
            title.text = s.title
            meta.text = s.meta
            rating.text = "★ ${s.rating}"; rating.visibility = if (s.rating.isBlank() || ratingOf(s.rating) <= 0.0) View.GONE else View.VISIBLE
            plot.text = s.plot
            playLabel.text = s.play
            infoBtn.visibility = if (s.item == null) View.GONE else View.VISIBLE
            backdrop.setImageResource(R.drawable.home_glow)
            backdrop.tag = s.image
            if (s.image.isNotBlank()) loadLogo(s.image, backdrop, 640)
        }
        show = { i ->
            index = i
            val s = slides.getOrNull(i) ?: welcome
            fill(s)
            if (s.live && s.item != null) startVideo(s.item) else stopVideo()
            paintDots()
        }
        fun current() = slides.getOrNull(index)
        clickable(play) {
            val s = current()
            val item = s?.item
            when {
                item == null -> load("live")
                s!!.live -> withPin(item) { playLive(item, s.siblings) }
                else -> openItem(item, s!!.siblings) { home() }
            }
        }
        infoBtn.setOnClickListener {
            val s = current() ?: return@setOnClickListener
            val item = s.item ?: return@setOnClickListener
            if (item.kind == "live") { withPin(item) { showEpg(item, s.siblings) }; return@setOnClickListener }
            AlertDialog.Builder(this).setTitle(s.title).setMessage(listOf(s.meta, if (s.rating.isNotBlank()) "★ ${s.rating}" else "", s.plot).filter { it.isNotBlank() }.joinToString("\n\n"))
                .setPositiveButton(s.play) { _, _ -> play.performClick() }.setNegativeButton("Close", null).show()
        }
        show(0)
        play.post { play.requestFocus() } // the remote starts on Play
        resumePreview = { if (frame.isAttachedToWindow) { show(index); play.requestFocus() } }

        // Auto-advance every 9 seconds while the remote rests on Play.
        heroTick = object : Runnable {
            override fun run() {
                if (slides.size > 1 && play.isFocused && hasWindowFocus()) show((index + 1) % slides.size)
                main.postDelayed(this, 9_000)
            }
        }.also { main.postDelayed(it, 9_000) }

        // ---- building the suggestions (in the background)
        val p = profile ?: return
        fun add(s: Slide) {
            if (!frame.isAttachedToWindow) return
            val at = slides.indexOfFirst { it.order > s.order }.let { if (it < 0) slides.size else it }
            slides.add(at, s)
            when {
                slides.size == 1 -> show(0)
                at <= index && !touched && index == 0 -> show(0) // a better first suggestion arrived before the user moved
                at <= index -> { index++; paintDots() }
                else -> paintDots()
            }
        }
        fun withDetails(s: Slide) {
            val item = s.item ?: return
            if (p.type != "xtream" || item.kind !in setOf("vod", "series")) return
            epgPool.execute {
                val d = detailsCache[item.kind + item.id] ?: try { Source.details(p, item) } catch (_: Exception) { null }
                runOnUiThread {
                    detailsCache[item.kind + item.id] = d
                    if (d == null) return@runOnUiThread
                    if (d.plot.isNotBlank()) s.plot = d.plot
                    val bits = listOf(d.genre.split(',', '/').map { it.trim() }.filter { it.isNotBlank() }.take(3).joinToString(" · "), d.year, d.duration.takeIf { item.kind == "vod" }.orEmpty()).filter { it.isNotBlank() }
                    if (bits.isNotEmpty()) s.meta = bits.joinToString(" · ")
                    if (s.rating.isBlank() && d.rating.isNotBlank()) s.rating = d.rating
                    val img = d.backdrop.ifBlank { d.cover }
                    if (img.isNotBlank()) s.image = img
                    if (current() === s && frame.isAttachedToWindow) fill(s)
                }
            }
        }
        pool.execute {
            fun list(k: String): List<MediaItem> = cache[k] ?: try { Source.load(p, k).also { l -> runOnUiThread { cache[k] = l } } } catch (_: Exception) { emptyList() }
            // 1. Live: last channel watched, or UK BBC One.
            val live = list("live")
            homeChannel(live)?.let { ch ->
                val now = try { if (p.type == "xtream") Source.epg(p, ch.id).firstOrNull { it.isNow(System.currentTimeMillis() / 1000) } else null } catch (_: Exception) { null }
                val wasLast = prefs.getString("last_live_url", null) == ch.url
                val s = Slide("LIVE NOW", C.red, if (wasLast) "Your last channel" else "Live on your playlist", ch.name,
                    now?.let { "${it.title} · ${timeFmt.format(Date(it.start * 1000))} – ${timeFmt.format(Date(it.stop * 1000))}" } ?: ch.category, "",
                    now?.description?.takeIf { it.isNotBlank() } ?: "The live picture plays right here. Press Play for full screen.", "Watch live", "", ch, live, true, order = 20)
                runOnUiThread { add(s) }
            }
            // 2. Continue watching: the last film or episode you stopped part-way.
            recent().firstOrNull { it.kind == "vod" || it.kind == "episode" }?.let { r ->
                val pos = prefs.getLong(Source.resumeKey(r.url), 0L)
                val dur = prefs.getLong(Source.durationKey(r.url), 0L)
                if (pos > 60_000 && (dur <= 0 || pos < dur - 120_000)) {
                    val left = if (dur > 0) " · ${((dur - pos) / 60_000).coerceAtLeast(1)} min left" else ""
                    val s = Slide("CONTINUE", C.accent, "Pick up where you stopped$left", r.name, r.category, r.rating, "Carry on watching from where you stopped.", "Resume", r.logoUrl, r, listOf(r), false, order = 10)
                    runOnUiThread { add(s); withDetails(s) }
                }
            }
            if (p.type == "xtream") {
                // 3. First: English or French films and series from the provider's top / popular groups, then the best rated recent ones.
                fun picks(k: String, n: Int): List<MediaItem> {
                    val hidden = hiddenGroups(k)
                    val pool0 = list(k).filter { it.category !in hidden && !isRestricted(it) && langOf(it).isNotEmpty() }
                    val top = pool0.filter { topRx.containsMatchIn(it.category) }
                        .sortedWith(compareByDescending<MediaItem> { ratingOf(it.rating) }.thenByDescending { it.added })
                    val fresh = pool0.asSequence().filter { ratingOf(it.rating) >= 7.0 }.sortedByDescending { it.added }.take(200)
                        .sortedByDescending { ratingOf(it.rating) }.toList()
                    // Mix English and French so both show up.
                    val all = (top + fresh).distinctBy { it.id }
                    val en = all.filter { langOf(it) == "EN" }; val fr = all.filter { langOf(it) == "FR" }
                    return (0 until n).flatMap { listOfNotNull(en.getOrNull(it), fr.getOrNull(it)) }.distinctBy { it.id }.take(n)
                }
                val movies = picks("vod", 4)
                val shows = picks("series", 3)
                val mixed = (0 until 4).flatMap { listOfNotNull(movies.getOrNull(it), shows.getOrNull(it)) }
                mixed.forEachIndexed { n, m ->
                    val isMovie = m.kind == "vod"
                    val lang = if (langOf(m) == "FR") "French" else "English"
                    val s = Slide(if (isMovie) "TOP MOVIE" else "TOP SERIES", if (isMovie) Color.rgb(43, 182, 115) else Color.rgb(47, 123, 255),
                        "$lang · ${if (topRx.containsMatchIn(m.category)) "Most watched" else "Top rated, recently added"}", m.name, m.category, m.rating, "",
                        if (isMovie) "Play" else "Episodes", m.logoUrl, m, listOf(m), false, order = n)
                    runOnUiThread { add(s); withDetails(s) }
                }
                // 4. Live sport from the guide (slower, so on its own thread).
                Thread {
                    val now = System.currentTimeMillis() / 1000
                    val ev = try { Sports.load(p, live).firstOrNull { it.start <= now && it.stop > now } } catch (_: Exception) { null } ?: return@Thread
                    val s = Slide("SPORT LIVE", C.red, "From the Sports guide", ev.title, "${ev.sport} · ${ev.channel.name}", "",
                        "Live now until ${timeFmt.format(Date(ev.stop * 1000))}.", "Watch live", "", ev.channel, live, true, order = 30)
                    runOnUiThread { add(s) }
                }.start()
            }
        }
    }

    // ---------------------------------------------------------------- home TV box

    /** The channel the Home TV box plays: the last one watched, otherwise BBC One. */
    private fun homeChannel(list: List<MediaItem>): MediaItem? {
        val last = prefs.getString("last_live_url", null)
        list.firstOrNull { it.url == last }?.let { return it }
        val hidden = hiddenGroups("live")
        val bbc = Regex("\\bbbc[\\s._-]*(one|1)\\b", RegexOption.IGNORE_CASE)
        // UK BBC One: prefer channels whose name or group says UK, then the plain national channel (not a regional/+1 version), then HD.
        val uk = Regex("(^|[^a-z])(uk|gb|united kingdom|great britain|england)([^a-z]|$)", RegexOption.IGNORE_CASE)
        val regional = Regex("scotland|wales|cymru|northern ireland|\\bni\\b|london|yorkshire|midlands|north|south|east|west|channel islands|\\+1", RegexOption.IGNORE_CASE)
        return list.filter { bbc.containsMatchIn(it.name) && it.category !in hidden }
            .sortedWith(compareBy(
                { !(uk.containsMatchIn(it.name) || uk.containsMatchIn(it.category)) },
                { regional.containsMatchIn(it.name) },
                { !it.name.contains("HD", true) },
                { it.name.length })).firstOrNull()
    }

    private fun homeTvTile(): FrameLayout {
        val tile = FrameLayout(this).apply { background = shape(Color.BLACK, 22); clipToOutline = true }
        val glow = ImageView(this).apply { setImageResource(R.drawable.home_glow); scaleType = ImageView.ScaleType.CENTER_CROP }
        tile.addView(glow, FrameLayout.LayoutParams(-1, -1))
        val pv = PlayerView(this).apply { useController = false; setShutterBackgroundColor(Color.TRANSPARENT); visibility = View.INVISIBLE; isFocusable = false }
        tile.addView(pv, FrameLayout.LayoutParams(-1, -1))
        tile.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(190, 0, 0, 0)))
        }, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM))
        val live = badge("LIVE", C.red).apply { visibility = View.GONE }
        tile.addView(live, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(16), dp(16), 0, 0) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text("Live TV", if (medium) 28f else 19f, Color.WHITE, 800))
        val sub = text(countLine("live", "channels", "Channels & groups"), 13f, Color.rgb(233, 230, 245), 600).apply { setPadding(0, dp(4), 0, 0) }
        col.addView(sub)
        tile.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(if (medium) 22 else 14), 0, dp(14), dp(16)) })
        // Bright frame on top when the remote is on it.
        tile.foreground = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(Color.TRANSPARENT, 22, Color.WHITE, 3))
            addState(intArrayOf(), shape(Color.TRANSPARENT, 22))
        }
        var playing: MediaItem? = null
        var channels: List<MediaItem> = emptyList()
        clickable(tile) {
            val item = playing
            if (item != null) withPin(item) { playLive(item, channels) } else load("live")
        }
        var tileListener: Player.Listener? = null
        fun detachTile() {
            tileListener?.let { LiveSession.player?.removeListener(it) }
            tileListener = null
            pv.player = null
        }
        fun idle() { detachTile(); pv.visibility = View.INVISIBLE; live.visibility = View.GONE; playing = null }
        fun start(list: List<MediaItem>) {
            channels = list
            val item = homeChannel(list) ?: run { idle(); return }
            if (previewMode == "off") { playing = item; sub.text = item.name; return }
            if (prefs.getString("pin", null) != null && isRestricted(item)) { idle(); return }
            detachTile()
            val listener = object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (!LiveSession.triedFallback && item.url.endsWith(".m3u8")) {
                        LiveSession.tune(this@MainActivity, item.url.removeSuffix(".m3u8") + ".ts", fallback = true, muted = previewMuted)
                    } else idle()
                }
                override fun onRenderedFirstFrame() { pv.visibility = View.VISIBLE; live.visibility = View.VISIBLE }
            }
            tileListener = listener
            val pl = if (LiveSession.isSameStream(item.url)) {
                LiveSession.claimPlayer(this).also {
                    it.volume = if (previewMuted) 0f else 1f
                    if (it.playbackState == Player.STATE_READY) { pv.visibility = View.VISIBLE; live.visibility = View.VISIBLE }
                }
            } else {
                pv.visibility = View.INVISIBLE; live.visibility = View.GONE
                LiveSession.tune(this, item.url, fallback = false, muted = previewMuted)
            }
            pl.addListener(listener)
            pv.player = pl
            playing = item
            sub.text = item.name + (nowCache[item.id]?.let { " · ${it.title}" } ?: "")
            detachPreview = { detachTile() }
            LiveSession.previewWaiting = true
        }
        fun begin() {
            val p = profile ?: return
            cache["live"]?.let { start(it); return }
            pool.execute {
                val l = try { Source.load(p, "live") } catch (_: Exception) { null }
                runOnUiThread { if (l != null && tile.isAttachedToWindow) { cache["live"] = l; start(l) } }
            }
        }
        tile.post { begin() }
        resumePreview = { if (tile.isAttachedToWindow) begin() }
        return tile
    }

    /** Simple wrapping grid built from rows of weighted cells (keeps D-pad navigation natural). */
    private inner class GridLayoutCompat(val columns: Int) {
        val view = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        private var row: LinearLayout? = null
        private var count = 0
        fun add(v: View, heightPx: Int) {
            if (count % columns == 0) { row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }; view.addView(row, lp(-1, -2, t = if (count == 0) 0 else 12)) }
            row!!.addView(v, LinearLayout.LayoutParams(0, heightPx, 1f).apply { if (count % columns != 0) leftMargin = dp(12) })
            count++
        }
    }

    private fun recentCard(item: MediaItem): View {
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = focusable(C.panel, 14, C.border) }
        val thumb = FrameLayout(this).apply { background = shape(C.panel2, 14) }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; tag = item.logoUrl }
        thumb.addView(img, FrameLayout.LayoutParams(-1, -1))
        val tag = when (item.kind) { "live" -> "LIVE"; "vod" -> "MOVIE"; "episode" -> "EPISODE"; else -> "REPLAY" }
        thumb.addView(badge(tag, if (item.kind == "live") C.red else C.panel, Color.WHITE), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })
        if (item.logoUrl.isNotBlank()) loadLogo(item.logoUrl, img)
        card.addView(thumb, lp(-1, dp(84)))
        val prog = FrameLayout(this).apply { setBackgroundColor(C.border) }
        val frac = progressOf(item)
        prog.addView(View(this).apply { setBackgroundColor(C.highlight) }, FrameLayout.LayoutParams((dp(210) * frac).toInt(), -1))
        card.addView(prog, lp(-1, dp(4)))
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(12)) }
        info.addView(text(item.name, 14f, C.text, 600))
        info.addView(text(remainingLine(item), 12f, C.muted).apply { setPadding(0, dp(4), 0, 0) })
        card.addView(info)
        clickable(card) { openMixed(item, recent()) }
        return card
    }

    private fun progressOf(item: MediaItem): Float {
        if (item.kind == "live") return 1f
        val pos = prefs.getLong(Source.resumeKey(item.url), 0L); val dur = prefs.getLong(Source.durationKey(item.url), 0L)
        return if (pos > 0 && dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
    }

    private fun remainingLine(item: MediaItem): String {
        if (item.kind == "live") return "Channel · ${item.category}"
        val pos = prefs.getLong(Source.resumeKey(item.url), 0L); val dur = prefs.getLong(Source.durationKey(item.url), 0L)
        if (pos <= 0 || dur <= 0) return item.category
        val left = (dur - pos) / 60000
        return if (left >= 60) "${left / 60}h ${left % 60}m left" else "${left}m left"
    }

    private fun countLine(kind: String, noun: String, fallback: String): String {
        val list = cache[kind] ?: return fallback
        val groups = list.map { it.category }.distinct().size
        return "%,d $noun · %d groups".format(list.size, groups)
    }

    private fun accountLine(): String {
        val p = profile ?: return "No playlist yet"
        if (p.type != "xtream") return "M3U playlist"
        val exp = prefs.getLong("acct_exp|${p.base}", -1L)
        val cons = prefs.getString("acct_cons|${p.base}", null)
        val e = when { exp < 0 -> "Xtream account"; exp == 0L -> "No expiry"; else -> "Expires " + expFmt.format(Date(exp * 1000)) }
        return if (cons != null) "$e · $cons connections" else e
    }

    private fun refreshAccount(done: () -> Unit) {
        val p = profile ?: return
        if (p.type != "xtream") return
        val last = prefs.getLong("acct_time|${p.base}", 0L)
        if (System.currentTimeMillis() - last < 3 * 3600_000L) return
        pool.execute {
            try {
                val a = Source.account(p)
                prefs.edit().putLong("acct_exp|${p.base}", a.expiry).putString("acct_cons|${p.base}", "${a.activeConnections}/${a.maxConnections}")
                    .putLong("acct_time|${p.base}", System.currentTimeMillis()).apply()
                runOnUiThread(done)
            } catch (_: Exception) { }
        }
    }

    private fun searchDialog() {
        val input = EditText(this).apply { hint = "Channel, movie or series"; setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_SEARCH }
        val recent = recentSearches()
        val b = AlertDialog.Builder(this).setTitle("Search").setView(input)
            .setPositiveButton("Search") { _, _ -> input.text.toString().trim().let { rememberSearch(it); globalSearch(it) } }
            .setNegativeButton("Cancel", null)
        if (recent.isNotEmpty()) b.setItems(recent.toTypedArray()) { _, i -> rememberSearch(recent[i]); globalSearch(recent[i]) }
        val d = b.show()
        input.setOnEditorActionListener { v, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) { d.dismiss(); v.text.toString().trim().let { rememberSearch(it); globalSearch(it) }; true } else false
        }
    }

    private fun globalSearch(q: String) {
        if (q.isEmpty()) return
        val p = profile ?: run { configure(); return }
        val kinds = if (p.type == "xtream") listOf("live", "vod", "series") else listOf("live")
        toast("Searching…")
        pool.execute {
            val all = kinds.flatMap { k -> cache[k] ?: try { Source.load(p, k).also { l -> runOnUiThread { cache[k] = l } } } catch (_: Exception) { emptyList() } }
            val found = all.filter { it.name.contains(q, true) }.take(1500)
            runOnUiThread { browse("search", found, "Search: $q") }
        }
    }

    // ---------------------------------------------------------------- playlist setup

    private fun configure() {
        val content = shell("settings")
        back = { home() }
        val scroll = ScrollView(this)
        val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 40 else 18), dp(24), dp(if (medium) 40 else 18), dp(24)) }
        scroll.addView(c); content.addView(scroll, lp(-1, -1))
        c.addView(text("Playlists", 26f, C.text, 800))
        val current = profile
        fun field(hintText: String, value: String, password: Boolean = false): EditText = EditText(this).apply {
            hint = hintText; setHintTextColor(C.muted); setTextColor(C.text); textSize = 15f; setSingleLine(true)
            setText(value); background = focusable(C.panel, 14, C.border); setPadding(dp(16), 0, dp(16), 0)
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val card1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = shape(C.panel, 20, C.border); setPadding(dp(20), dp(18), dp(20), dp(20)) }
        card1.addView(text("XTREAM CODES", 12f, C.soft, 800).apply { letterSpacing = 0.1f })
        val server = field("Server URL, e.g. http://provider.com:8080", current?.takeIf { it.type == "xtream" }?.base ?: "")
        val user = field("Username", current?.takeIf { it.type == "xtream" }?.username ?: "")
        val pass = field(if (current?.type == "xtream") "Password (leave empty to keep current)" else "Password", "", true)
        listOf(server, user, pass).forEach { card1.addView(it, lp(-1, dp(50), t = 12)) }
        card1.addView(pill("Test & save Xtream account", true) {
            val password = pass.text.toString().ifEmpty { current?.takeIf { it.type == "xtream" }?.password.orEmpty() }
            if (server.text.isBlank() || user.text.isBlank() || password.isBlank()) { toast("Fill in all fields"); return@pill }
            val p = Profile("xtream", server.text.toString().trim(), user.text.toString().trim(), password)
            toast("Checking account…")
            pool.execute {
                try {
                    val info = Source.account(p)
                    runOnUiThread {
                        val saved = p.copy(base = Source.base(p))
                        saveProfile(saved)
                        prefs.edit().putLong("acct_exp|${saved.base}", info.expiry).putString("acct_cons|${saved.base}", "${info.activeConnections}/${info.maxConnections}")
                            .putLong("acct_time|${saved.base}", System.currentTimeMillis()).apply()
                        toast("Connected · ${info.status}")
                        home()
                    }
                } catch (e: Exception) { runOnUiThread { toast(e.message ?: "Unable to connect") } }
            }
        }, lp(-2, dp(46), t = 16))
        c.addView(card1, lp(-1, -2, t = 18))

        val card2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = shape(C.panel, 20, C.border); setPadding(dp(20), dp(18), dp(20), dp(20)) }
        card2.addView(text("M3U PLAYLIST", 12f, C.soft, 800).apply { letterSpacing = 0.1f })
        val m3u = field("https://example.com/playlist.m3u", current?.takeIf { it.type == "m3u" }?.base ?: "")
        card2.addView(m3u, lp(-1, dp(50), t = 12))
        card2.addView(pill("Save M3U URL", true) {
            val v = m3u.text.toString().trim()
            val xt = Regex("^(https?://[^?]+)/get\\.php\\?(.*)$", RegexOption.IGNORE_CASE).find(v)
            val qp = xt?.groupValues?.get(2)?.split('&')?.associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            if (xt != null && !qp?.get("username").isNullOrBlank() && !qp?.get("password").isNullOrBlank()) {
                saveProfile(Profile("xtream", xt.groupValues[1], qp!!["username"]!!, qp["password"]!!))
                toast("Xtream link detected: using Xtream mode for movies, series and guide")
                home()
            } else if (!v.startsWith("http", true)) toast("Enter an HTTP(S) URL")
            else { saveProfile(Profile("m3u", v)); home() }
        }, lp(-2, dp(46), t = 16))
        c.addView(card2, lp(-1, -2, t = 16))
        c.addView(text("Your password is encrypted on this device with the Android Keystore.", 12f, C.muted, 400, 2).apply { setPadding(0, dp(14), 0, 0) })
    }

    private fun saveProfile(p: Profile) {
        Source.saveProfile(prefs, p)
        profile = p
        cache.clear(); detailsCache.clear(); LiveSession.clearCaches()
    }

    // ---------------------------------------------------------------- loading

    private fun kindTitle(kind: String) = when (kind) { "live" -> "Live TV"; "vod" -> "Movies"; "series" -> "Series"; "episode" -> "Episodes"; else -> kind }

    private fun load(type: String, guide: Boolean = false, refresh: Boolean = false, catchupOnly: Boolean = false) {
        val p = profile ?: run { configure(); return }
        if (p.type == "m3u" && type != "live") { toast("Movies and series need an Xtream account"); return }
        val title = when { guide -> "TV Guide"; catchupOnly -> "Catch-up"; else -> kindTitle(type) }
        val active = when { guide -> "guide"; catchupOnly -> "live"; else -> type }
        fun show(list: List<MediaItem>) {
            if (guide && wide && p.type == "xtream" && !catchupOnly) tvGuide(list)
            else browse(type, if (catchupOnly) list.filter { it.catchup } else list, title, guide = guide, active = active)
        }
        val cached = cache[type]
        if (cached != null && !refresh) { show(cached); return }
        val content = shell(active)
        back = { home() }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        box.addView(ProgressBar(this).apply { isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(C.accent) }, lp(dp(48), dp(48)))
        box.addView(text("Loading $title…", 15f, C.muted).apply { setPadding(0, dp(14), 0, 0) })
        content.addView(box, lp(-1, -1))
        pool.execute {
            try {
                val loaded = Source.load(p, type)
                runOnUiThread { cache[type] = loaded; show(loaded) }
            } catch (e: Exception) {
                runOnUiThread {
                    box.removeAllViews()
                    box.addView(text("Connection problem", 22f, C.text, 800))
                    box.addView(text(e.message ?: "Unable to load source", 14f, C.muted, 400, 4).apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(10), dp(24), dp(18)) })
                    box.addView(pill("Try again", true) { load(type, guide, true, catchupOnly) })
                }
            }
        }
    }

    // ---------------------------------------------------------------- classic horizontal TV Guide grid

    private fun tvGuide(data: List<MediaItem>) {
        val p = profile ?: run { configure(); return }
        val content = shell("guide")
        back = { home() }

        val hidden = hiddenGroups("live")
        val base = data.filter { it.category !in hidden }
        val cats = base.groupBy { it.category }
        val groups = listOf(Group("All channels", base.size)) +
            listOf("Favourites", "Recently watched").map { s ->
                Group(s, (if (s == "Favourites") favourites() else recent()).count { it.kind == "live" })
            } +
            orderedGroups("live", cats.keys).map { Group(it, cats[it]!!.size) }

        val hasFavs = favourites().any { it.kind == "live" && it.category !in hidden }
        var groupIndex = if (hasFavs) groups.indexOfFirst { it.name == "Favourites" }.coerceAtLeast(0) else 0
        var visible: List<MediaItem> = emptyList()
        var windowOffsetMin = 0L // 0 = starting at current half-hour; shifts by ±90 min
        val windowDurationSec = 3 * 3600L // 3-hour visible timeline (6 x 30 min)

        fun windowStartSec(): Long {
            val now = System.currentTimeMillis() / 1000
            val halfHour = (now / 1800L) * 1800L
            return halfHour + windowOffsetMin * 60L
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        content.addView(page, lp(-1, -1))

        // ---- Top section: 16:9 mini live preview (left) + Programme synopsis card (right)
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val miniFrame = FrameLayout(this).apply {
            background = shape(Color.rgb(5, 7, 11), 14, C.border)
            clipToOutline = true
        }
        val miniLogo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; alpha = 0.55f }
        val miniPv = PlayerView(this).apply { useController = false; setShutterBackgroundColor(Color.TRANSPARENT); visibility = View.INVISIBLE }
        val miniSpin = ProgressBar(this).apply { isIndeterminate = true; visibility = View.GONE; indeterminateTintList = ColorStateList.valueOf(C.accent) }
        val miniQual = badge("", C.panel2, C.text).apply { visibility = View.GONE }
        val miniChName = text("", 12f, Color.WHITE, 700).apply { setShadowLayer(4f, 0f, 1f, Color.BLACK) }
        miniFrame.addView(miniLogo, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        miniFrame.addView(miniPv, FrameLayout.LayoutParams(-1, -1))
        miniFrame.addView(miniSpin, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        val miniBadges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        miniBadges.addView(badge("LIVE", C.red))
        miniBadges.addView(miniQual, lp(-2, -2, l = 6))
        miniFrame.addView(miniBadges, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(10), dp(10), 0, 0) })
        miniFrame.addView(miniChName, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(10), 0, dp(10), dp(8)) })
        miniFrame.foreground = tvSelector(14)

        val synCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(C.panel, 14, C.border)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        val synTop = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val synMeta = text("", 12f, C.highlight, 800).apply { letterSpacing = 0.06f }
        val synClock = text(timeFmt.format(Date()), 13f, C.muted, 700)
        synTop.addView(synMeta, lp(0, -2, 1f))
        synTop.addView(synClock)
        synCard.addView(synTop)
        val synTitle = text("Select a programme", 20f, Color.WHITE, 800, 1)
        synCard.addView(synTitle, lp(-1, -2, t = 6))
        val synDesc = text("", 13f, C.text2, 400, 2).apply { setLineSpacing(0f, 1.25f) }
        synCard.addView(synDesc, lp(-1, 0, 1f, t = 6))

        var focusedChannel: MediaItem? = null
        var focusedEntry: EpgEntry? = null
        var previewPending: Runnable? = null
        var previewingUrl = ""

        val synBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val watchBtn = pill("Watch channel", primary = true, iconRes = R.drawable.ic_play) {
            focusedChannel?.let { ch -> withPin(ch) { playLive(ch, visible) } }
        }
        val catchupBtn = pill("Catch-up", iconRes = R.drawable.ic_replay) {
            focusedChannel?.let { ch -> withPin(ch) { catchup(ch) } }
        }.apply { visibility = View.GONE }
        lateinit var favBtn: LinearLayout
        favBtn = pill("Favourite", iconRes = R.drawable.ic_star) {
            focusedChannel?.let { ch ->
                toggleFavourite(ch)
                toast(if (isFavourite(ch)) "★ Added to favourites" else "Removed from favourites")
                (favBtn.getChildAt(1) as? TextView)?.text = if (isFavourite(ch)) "Favourited" else "Favourite"
            }
        }
        synBtns.addView(watchBtn)
        synBtns.addView(catchupBtn, lp(-2, dp(40), l = 8))
        synBtns.addView(favBtn, lp(-2, dp(40), l = 8))
        watchBtn.layoutParams = lp(-2, dp(40))
        synCard.addView(synBtns, lp(-1, -2, t = 8))

        val topH = dp(184)
        topRow.addView(miniFrame, lp((topH * 16) / 9, topH, r = 14))
        topRow.addView(synCard, lp(0, topH, 1f))
        page.addView(topRow, lp(-1, topH, b = 10))

        clockTick = object : Runnable {
            override fun run() { synClock.text = timeFmt.format(Date()); main.postDelayed(this, 20_000) }
        }.also { main.postDelayed(it, 20_000) }

        val miniListener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                miniSpin.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    miniPv.visibility = View.VISIBLE; miniLogo.visibility = View.GONE
                    val q = LiveSession.qualityLabel(LiveSession.player)
                    miniQual.text = q; miniQual.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                }
            }
            override fun onRenderedFirstFrame() {
                miniPv.visibility = View.VISIBLE; miniLogo.visibility = View.GONE; miniSpin.visibility = View.GONE
                val q = LiveSession.qualityLabel(LiveSession.player)
                miniQual.text = q; miniQual.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
            }
            override fun onPlayerError(error: PlaybackException) {
                val u = focusedChannel?.url ?: return
                if (!LiveSession.triedFallback && u.endsWith(".m3u8")) {
                    LiveSession.tune(this@MainActivity, u.removeSuffix(".m3u8") + ".ts", fallback = true, muted = previewMuted)
                } else {
                    miniSpin.visibility = View.GONE; miniPv.visibility = View.INVISIBLE; miniLogo.visibility = View.VISIBLE
                }
            }
        }
        fun detachMini() {
            previewPending?.let { main.removeCallbacks(it) }; previewPending = null
            LiveSession.player?.removeListener(miniListener)
            miniPv.player = null
        }
        detachPreview = { detachMini() }
        LiveSession.previewWaiting = true
        clickable(miniFrame) { focusedChannel?.let { ch -> withPin(ch) { playLive(ch, visible) } } }

        fun tuneMini(ch: MediaItem, immediate: Boolean = false) {
            if (previewMode == "off") { miniPv.visibility = View.INVISIBLE; miniLogo.visibility = View.VISIBLE; return }
            if (prefs.getString("pin", null) != null && isRestricted(ch)) { detachMini(); LiveSession.releaseNow(); miniPv.visibility = View.INVISIBLE; return }
            if (LiveSession.isSameStream(ch.url)) {
                previewingUrl = ch.url
                val pl = LiveSession.claimPlayer(this)
                pl.removeListener(miniListener); pl.addListener(miniListener)
                pl.volume = if (previewMuted) 0f else 1f
                miniPv.player = pl
                val ready = pl.playbackState == Player.STATE_READY
                miniPv.visibility = if (ready) View.VISIBLE else View.INVISIBLE
                miniLogo.visibility = if (ready) View.GONE else View.VISIBLE
                miniSpin.visibility = if (pl.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                val q = LiveSession.qualityLabel(pl); miniQual.text = q; miniQual.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                return
            }
            if (previewMode == "click" && !immediate) return
            previewPending?.let { main.removeCallbacks(it) }
            previewPending = Runnable {
                if (focusedChannel?.url != ch.url) return@Runnable
                previewingUrl = ch.url
                miniQual.visibility = View.GONE; miniPv.visibility = View.INVISIBLE; miniLogo.visibility = View.VISIBLE; miniSpin.visibility = View.VISIBLE
                val pl = LiveSession.tune(this, ch.url, fallback = false, muted = previewMuted)
                pl.removeListener(miniListener); pl.addListener(miniListener)
                miniPv.player = pl
            }.also { main.postDelayed(it, if (immediate) 0L else 500L) }
        }

        fun updateSynopsis(ch: MediaItem, entry: EpgEntry?) {
            val chChanged = focusedChannel?.let { sameItem(it, ch) } != true
            focusedChannel = ch
            focusedEntry = entry
            miniChName.text = displayName(ch.name)
            if (chChanged) {
                miniLogo.tag = ch.logoUrl; miniLogo.setImageDrawable(null)
                if (ch.logoUrl.isNotBlank()) loadLogo(ch.logoUrl, miniLogo, 96)
                tuneMini(ch)
            }
            val now = System.currentTimeMillis() / 1000
            if (entry != null) {
                val stateTag = when { entry.isNow(now) -> "ON NOW"; entry.isPast(now) -> "REPLAY"; else -> "UPCOMING" }
                synMeta.text = "$stateTag · ${timeFmt.format(Date(entry.start * 1000))} – ${timeFmt.format(Date(entry.stop * 1000))} · ${displayName(ch.name)}"
                synTitle.text = entry.title
                synDesc.text = entry.description.ifBlank { ch.category }
            } else {
                synMeta.text = "LIVE · ${displayName(ch.name)}"
                synTitle.text = displayName(ch.name)
                synDesc.text = "No guide data available for this time slot."
            }
            catchupBtn.visibility = if (ch.catchup) View.VISIBLE else View.GONE
            ((favBtn.getChildAt(1)) as? TextView)?.text = if (isFavourite(ch)) "Favourited" else "Favourite"
        }

        // ---- Control bar: Group picker chip + Timeline shift buttons + hint
        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lateinit var rebuildGrid: () -> Unit
        val groupBtn = pill("Groups", iconRes = R.drawable.ic_list) {
            showDrawer(
                titleText = "TV Guide groups",
                rows = groups.mapIndexed { idx, g ->
                    DrawerRow(g.name, "%,d".format(g.count), idx == groupIndex) {
                        groupIndex = idx
                        closeDrawer()
                        rebuildGrid()
                    }
                },
                focusIndex = groupIndex
            )
        }
        groupBtn.layoutParams = lp(-2, dp(38), r = 10)
        ctrlRow.addView(groupBtn)
        val earlierBtn = pill("◀ Earlier") { windowOffsetMin -= 90; rebuildGrid() }.apply { layoutParams = lp(-2, dp(38), r = 6) }
        val nowBtn = pill("Now") { windowOffsetMin = 0; rebuildGrid() }.apply { layoutParams = lp(-2, dp(38), r = 6) }
        val laterBtn = pill("Later ▶") { windowOffsetMin += 90; rebuildGrid() }.apply { layoutParams = lp(-2, dp(38), r = 10) }
        ctrlRow.addView(earlierBtn); ctrlRow.addView(nowBtn); ctrlRow.addView(laterBtn)
        ctrlRow.addView(text("▲▼ Channels · ◀▶ Time slots · OK Watch", 12f, C.faint, 500).apply { gravity = Gravity.END }, lp(0, -2, 1f))
        page.addView(ctrlRow, lp(-1, -2, b = 8))

        // ---- Timeline container (Header + ListView)
        val gridWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(C.rail, 14, C.border)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val timeHeader = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(2), 0, dp(8)) }
        val headerGroupLbl = text("", 12f, C.accent, 800).apply { letterSpacing = 0.08f }
        timeHeader.addView(headerGroupLbl, lp(dp(190), -2, r = 10))
        val slotLabels = (0 until 6).map { text("", 12f, C.muted, 700) }
        slotLabels.forEach { timeHeader.addView(it, lp(0, -2, 1f)) }
        gridWrap.addView(timeHeader)
        gridWrap.addView(View(this).apply { setBackgroundColor(C.line) }, lp(-1, dp(1), b = 6))

        val epgLoading = HashSet<String>()
        lateinit var gridAdapter: BaseAdapter
        val epgRefresh = Runnable { gridAdapter.notifyDataSetChanged() }

        fun epgFor(ch: MediaItem): List<EpgEntry>? {
            LiveSession.epgCache[ch.id]?.let { return it }
            if (ch.id.isBlank()) return emptyList()
            synchronized(epgLoading) { if (!epgLoading.add(ch.id)) return null }
            epgPool.execute {
                val list = try { Source.epg(p, ch.id) } catch (_: Exception) { emptyList() }
                LiveSession.epgCache[ch.id] = list
                list.firstOrNull { it.isNow() }?.let { LiveSession.nowCache[ch.id] = it }
                synchronized(epgLoading) { epgLoading.remove(ch.id) }
                main.removeCallbacks(epgRefresh)
                main.postDelayed(epgRefresh, 220L)
            }
            return null
        }

        gridAdapter = object : BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(pos: Int) = visible[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: ViewGroup?): View {
                val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    layoutParams = AbsListView.LayoutParams(-1, dp(56))
                    val chCell = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    val lBox = FrameLayout(this@MainActivity).apply { background = shape(C.panel2, 8) }
                    lBox.addView(text("", 10f, C.muted, 800).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                    lBox.addView(ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(3), dp(3), dp(3), dp(3)) }, FrameLayout.LayoutParams(-1, -1))
                    chCell.addView(lBox, lp(dp(38), dp(38), r = 8))
                    chCell.addView(text("", 13f, C.text, 700), lp(0, -2, 1f))
                    addView(chCell, lp(dp(190), -1, r = 10))
                    val slotsRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    addView(slotsRow, lp(0, -1, 1f))
                }
                val ch = visible[pos]
                val chCell = row.getChildAt(0) as LinearLayout
                val lBox = chCell.getChildAt(0) as FrameLayout
                val initTv = lBox.getChildAt(0) as TextView
                val logoImg = lBox.getChildAt(1) as ImageView
                val nameTv = chCell.getChildAt(1) as TextView
                initTv.text = LiveSession.initialsOf(ch.name)
                initTv.visibility = if (ch.logoUrl.isBlank() || synchronized(failedLogos) { ch.logoUrl in failedLogos }) View.VISIBLE else View.INVISIBLE
                logoImg.tag = ch.logoUrl; logoImg.setImageDrawable(null)
                if (ch.logoUrl.isNotBlank()) loadLogo(ch.logoUrl, logoImg, 44)
                nameTv.text = displayName(ch.name)

                val slotsRow = row.getChildAt(1) as LinearLayout
                slotsRow.removeAllViews()
                val winStart = windowStartSec()
                val winEnd = winStart + windowDurationSec
                val now = System.currentTimeMillis() / 1000
                val entries = epgFor(ch)
                val overlapping = entries?.filter { it.stop > winStart && it.start < winEnd }.orEmpty()

                fun addBlock(titleText: String, subText: String, weight: Float, isNow: Boolean, entry: EpgEntry?) {
                    val block = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        val bg = if (isNow) Color.argb(42, Color.red(C.highlight), Color.green(C.highlight), Color.blue(C.highlight)) else C.panel
                        val border = if (isNow) C.highlight else C.border
                        background = focusable(bg, 10, border)
                        isClickable = true; isFocusable = true
                    }
                    block.addView(text(titleText, 13f, if (entry == null) C.muted else Color.WHITE, if (entry == null) 500 else 700))
                    if (subText.isNotBlank()) block.addView(text(subText, 11f, if (isNow) C.highlight else C.muted, 500).apply { setPadding(0, dp(2), 0, 0) })
                    block.setOnFocusChangeListener { _, has -> if (has) updateSynopsis(ch, entry) }
                    block.setOnClickListener {
                        if (entry == null || entry.isNow(now)) withPin(ch) { playLive(ch, visible) }
                        else if (entry.isPast(now) && ch.catchup) {
                            val url = Source.timeshiftUrl(p, ch.id, entry.serverStart, entry.durationMinutes)
                            if (url != null) { detachMini(); LiveSession.releaseNow(); addRecent(ch); startPlayer(url, "${displayName(ch.name)} · ${entry.title}", live = false) }
                            else epgDetails(ch, entry, visible)
                        } else epgDetails(ch, entry, visible)
                    }
                    slotsRow.addView(block, lp(0, dp(48), weight, r = 5))
                }

                if (entries == null) {
                    addBlock("Loading guide…", "", 1f, false, null)
                } else if (overlapping.isEmpty()) {
                    addBlock("No guide data · Watch live", displayName(ch.name), 1f, false, null)
                } else {
                    var cursor = winStart
                    overlapping.take(6).forEach { e ->
                        val s = e.start.coerceAtLeast(winStart)
                        val end = e.stop.coerceAtMost(winEnd)
                        if (s > cursor + 300) {
                            val gapW = ((s - cursor).toFloat() / windowDurationSec).coerceAtLeast(0.08f)
                            addBlock("—", "", gapW, false, null)
                        }
                        val w = ((end - s).toFloat() / windowDurationSec).coerceAtLeast(0.12f)
                        addBlock(e.title, timeFmt.format(Date(e.start * 1000)), w, e.isNow(now), e)
                        cursor = end
                    }
                    if (cursor < winEnd - 600) {
                        val rem = ((winEnd - cursor).toFloat() / windowDurationSec).coerceAtLeast(0.10f)
                        addBlock("—", "", rem, false, null)
                    }
                }
                return row
            }
        }

        val gridList = ListView(this).apply {
            divider = null; dividerHeight = dp(6); adapter = gridAdapter
            itemsCanFocus = true; isVerticalScrollBarEnabled = false
            selector = ColorDrawableTransparent()
        }
        gridWrap.addView(gridList, lp(-1, 0, 1f))
        page.addView(gridWrap, lp(-1, 0, 1f))

        fun publishGroups() {
            LiveSession.groups = groups.map { g ->
                val list = when (g.name) {
                    "All channels" -> base
                    "Favourites" -> favourites().filter { it.kind == "live" }
                    "Recently watched" -> recent().filter { it.kind == "live" }
                    else -> cats[g.name] ?: emptyList()
                }
                ChannelGroup(g.name, list)
            }
            LiveSession.activeGroupName = groups.getOrNull(groupIndex)?.name ?: "All channels"
        }

        rebuildGrid = {
            val g = groups.getOrNull(groupIndex)?.name ?: "All channels"
            liveGroupName = g
            ((groupBtn.getChildAt(1)) as? TextView)?.text = "$g ▾"
            headerGroupLbl.text = g.uppercase()
            val ws = windowStartSec()
            val now = System.currentTimeMillis() / 1000
            slotLabels.forEachIndexed { i, tv ->
                val t0 = ws + i * 1800L
                val isCurrentSlot = now in t0 until (t0 + 1800L)
                tv.text = timeFmt.format(Date(t0 * 1000)) + if (isCurrentSlot) " ●" else ""
                tv.setTextColor(if (isCurrentSlot) C.highlight else C.muted)
            }
            visible = when (g) {
                "All channels" -> base
                "Favourites" -> favourites().filter { it.kind == "live" }
                "Recently watched" -> recent().filter { it.kind == "live" }
                else -> cats[g] ?: emptyList()
            }
            publishGroups()
            gridAdapter.notifyDataSetChanged()
            visible.firstOrNull()?.let { ch ->
                val cur = LiveSession.epgCache[ch.id]?.firstOrNull { it.isNow() } ?: LiveSession.nowCache[ch.id]
                updateSynopsis(ch, cur)
            }
        }

        resumePreview = {
            val url = prefs.getString("last_live_url", null)
            val ch = visible.firstOrNull { it.url == url } ?: focusedChannel
            if (ch != null) tuneMini(ch, immediate = true)
        }
        rebuildGrid()
        gridList.post { gridList.requestFocus() }
    }

    private fun ColorDrawableTransparent() = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)

    // ---------------------------------------------------------------- browse screen (groups | list or grid | preview)

    private fun hiddenKey(kind: String) = "hidden_groups_$kind"
    private fun hiddenGroups(kind: String): Set<String> = prefs.getStringSet(hiddenKey(kind), null)?.toSet()
        ?: (if (kind == "live") prefs.getStringSet("hidden_groups", emptySet())?.toSet() else null) ?: emptySet()

    private data class Group(val name: String, val count: Int)

    /**
     * [kind]: live / vod / series / episode, or favs / recent / search for mixed lists.
     * Live uses a channel list with a preview pane on wide screens; movies and series use a poster grid with a details card.
     */
    private fun browse(kind: String, data: List<MediaItem>, title: String, guide: Boolean = false, active: String = kind, onBack: () -> Unit = { home() }) {
        val content = shell(active)
        back = onBack
        val grid = kind == "vod" || kind == "series"
        val mixed = kind in setOf("favs", "recent", "search")
        val hidden = if (kind in setOf("live", "vod", "series")) hiddenGroups(kind) else emptySet()
        val base = data.filter { it.category !in hidden }
        val allLabel = when (kind) { "live" -> "All channels"; "vod" -> "All movies"; "series" -> "All series"; "episode" -> "All episodes"; else -> "All" }
        val specials = if (kind in setOf("live", "vod", "series")) listOf("Favourites", "Recently watched") else emptyList()
        val cats = base.groupBy { it.category }
        val groups = listOf(Group(allLabel, base.size)) +
            specials.map { s -> Group(s, (if (s == "Favourites") favourites() else recent()).count { it.kind == kind || (kind == "series" && it.kind == "episode") }) } +
            (if (kind == "episode") cats.keys.toList() else orderedGroups(kind, cats.keys)).map { Group(it, cats[it]!!.size) }
        // Live TV opens on Favourites (when there are some), with the remote on the first favourite channel.
        val startOnFavs = kind == "live" && !guide && specials.isNotEmpty() && favourites().any { it.kind == "live" && it.category !in hidden }
        var groupIndex = if (startOnFavs) groups.indexOfFirst { it.name == "Favourites" }.coerceAtLeast(0) else 0
        var query = ""
        var sort = 0 // 0 provider order, 1 recently added, 2 A–Z
        var selected: MediaItem? = null
        var visible = base

        // See-through style (TV): the chosen channel plays full screen behind semi-transparent panels.
        val overlay = kind == "live" && wide && !guide && prefs.getBoolean("live_overlay", true)
        fun glass(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val stack = FrameLayout(this)
        if (overlay) { content.addView(stack, lp(-1, -1)); stack.addView(row, FrameLayout.LayoutParams(-1, -1)) }
        else content.addView(row, lp(-1, -1))

        // Groups pane (or a spinner on phones).
        val groupAdapter = object : BaseAdapter() {
            override fun getCount() = groups.size
            override fun getItem(position: Int) = groups[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val v = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
                    addView(text("", 15f, C.text2, 600), lp(0, -2, 1f)); addView(text("", 12f, C.faint, 500))
                    layoutParams = AbsListView.LayoutParams(-1, dp(46))
                }
                val g = groups[position]; val on = position == groupIndex
                (v.getChildAt(0) as TextView).apply { text = g.name; setTextColor(if (on) C.onAccent else C.text2) }
                (v.getChildAt(1) as TextView).apply { text = "%,d".format(g.count); setTextColor(if (on) C.onAccent else C.faint) }
                v.background = shape(if (on) C.accent else Color.TRANSPARENT, 12)
                return v
            }
        }
        var groupList: ListView? = null
        var groupSpinner: Spinner? = null
        var groupPane: View? = null
        var groupLine: View? = null
        val mainPane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 18 else 12), dp(18), dp(if (medium) 18 else 12), 0) }

        if (medium) {
            val gp = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(if (overlay) glass(C.rail, 225) else C.rail); setPadding(dp(12), dp(18), dp(12), dp(12)) }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, 0, dp(12)) }
            head.addView(iconButton(R.drawable.ic_back, "Back", 44, C.panel2) { onBack() })
            head.addView(text(title, 21f, C.text, 800).apply { setPadding(dp(10), 0, 0, 0) }, lp(0, -2, 1f))
            gp.addView(head)
            val gl = ListView(this).apply {
                id = View.generateViewId(); divider = null; dividerHeight = dp(4); adapter = groupAdapter
                selector = tvSelector(12); setDrawSelectorOnTop(true); isVerticalScrollBarEnabled = false
            }
            gp.addView(gl, lp(-1, 0, 1f))
            row.addView(gp, LinearLayout.LayoutParams(dp(if (wide) 250 else 210), -1))
            val gLine = View(this).apply { setBackgroundColor(C.line) }
            row.addView(gLine, LinearLayout.LayoutParams(dp(1), -1))
            groupList = gl; groupPane = gp; groupLine = gLine
        } else {
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(iconButton(R.drawable.ic_back, "Back", 44, C.panel2) { onBack() })
            head.addView(text(title, 20f, C.text, 800).apply { setPadding(dp(10), 0, 0, 0) }, lp(0, -2, 1f))
            mainPane.addView(head, lp(-1, -2, b = 10))
            if (groups.size > 2) {
                val sp = Spinner(this).apply {
                    adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, groups.map { "${it.name}  (${it.count})" })
                    background = shape(C.panel, 14, C.border)
                }
                mainPane.addView(sp, lp(-1, dp(44), b = 10))
                groupSpinner = sp
            }
        }
        if (overlay) {
            mainPane.setBackgroundColor(glass(C.bg, 205))
            row.addView(mainPane, lp(dp(440), -1))
        } else row.addView(mainPane, lp(0, -1, if (grid) 1f else (if (wide && kind == "live") 1.05f else 1f)))

        // Search + sort.
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lateinit var render: () -> Unit
        val (box, searchInput) = searchBox(if (medium) "Search in ${title.lowercase()}" else "Search", { q -> query = q; render() })
        // Live TV on TV/tablet: after a group is chosen the groups column folds away; Left (or this chip) brings it back.
        val foldable = kind == "live" && groupPane != null
        var folded = false
        val foldChip = pill("Groups", iconRes = R.drawable.ic_back) {}
        foldChip.visibility = View.GONE
        fun fold(on: Boolean) {
            if (!foldable) return
            folded = on
            groupPane?.visibility = if (on) View.GONE else View.VISIBLE
            groupLine?.visibility = if (on) View.GONE else View.VISIBLE
            foldChip.visibility = if (on) View.VISIBLE else View.GONE
            (foldChip.getChildAt(1) as TextView).text = groups.getOrNull(groupIndex)?.name ?: allLabel
        }
        fun showGroups() { fold(false); groupList?.let { gl -> gl.post { gl.requestFocus(); gl.setSelection(groupIndex) } } }
        foldChip.setOnClickListener { showGroups() }
        if (foldable) tools.addView(foldChip, lp(-2, dp(44), r = 10))
        tools.addView(box, lp(0, dp(44), 1f))
        // Preview pane for live TV on wide screens (created before tools so mute button can wire to it).
        val previewPane = if (kind == "live" && wide) PreviewPane(overlay) else null
        var muteBtn: FrameLayout? = null
        fun syncMuteIcon() {
            val img = muteBtn?.getChildAt(0) as? ImageView ?: return
            img.setImageResource(if (previewMuted) R.drawable.ic_mute else R.drawable.ic_audio)
            img.imageTintList = ColorStateList.valueOf(if (previewMuted) C.muted else C.text)
        }

        if (grid) {
            val sortBtn = pill("Default order") {}
            sortBtn.setOnClickListener {
                sort = (sort + 1) % 3
                ((sortBtn.getChildAt(0)) as TextView).text = when (sort) { 1 -> "Recently added"; 2 -> "A–Z"; else -> "Default order" }
                render()
            }
            tools.addView(sortBtn, lp(-2, dp(44), l = 10))
        } else if (kind == "live") {
            if (previewPane != null) {
                val mb = iconButton(if (previewMuted) R.drawable.ic_mute else R.drawable.ic_audio, "Mute preview") {
                    previewPane.toggleMute(); syncMuteIcon()
                }
                muteBtn = mb
                tools.addView(mb, lp(dp(44), dp(44), l = 10))
                onMuteKey = { previewPane.toggleMute(); syncMuteIcon() }
            }
            tools.addView(iconButton(R.drawable.ic_sort, "Sort A to Z") { sort = if (sort == 2) 0 else 2; render(); toast(if (sort == 2) "Sorted A–Z" else "Provider order") }, lp(dp(44), dp(44), l = 10))
        }
        if (kind in setOf("live", "vod", "series")) tools.addView(iconButton(R.drawable.ic_replay, "Refresh") { load(kind, guide, refresh = true) }, lp(dp(44), dp(44), l = 10))
        mainPane.addView(tools, lp(-1, -2, b = 12))

        // Details card for movies/series (tablets and TVs).
        val details = if (grid && medium) DetailsCard(kind) else null
        details?.let { mainPane.addView(it.view, lp(-1, -2, b = 14)); it.view.visibility = View.GONE }

        val countLabel = text("", 12f, C.muted).apply { setPadding(dp(4), 0, 0, dp(8)) }
        mainPane.addView(countLabel)

        previewPane?.let {
            if (overlay) {
                stack.addView(it.video, 0, FrameLayout.LayoutParams(-1, -1))
                row.addView(View(this), lp(0, 1, 1f))
                row.addView(it.view, lp(dp(430), -2, r = 24, b = 24).apply { gravity = Gravity.BOTTOM })
            } else {
                row.addView(View(this).apply { setBackgroundColor(C.line) }, LinearLayout.LayoutParams(dp(1), -1))
                row.addView(it.view, lp(0, -1, 1f))
            }
            LiveSession.previewWaiting = true
            detachPreview = { it.detach() }
        }

        fun publishLiveGroups() {
            if (kind != "live") return
            LiveSession.groups = groups.map { g ->
                val list = when (g.name) {
                    allLabel -> base
                    "Favourites" -> if (specials.isNotEmpty()) favourites().filter { it.kind == "live" } else base.filter { it.category == g.name }
                    "Recently watched" -> if (specials.isNotEmpty()) recent().filter { it.kind == "live" } else base.filter { it.category == g.name }
                    else -> cats[g.name] ?: emptyList()
                }
                ChannelGroup(g.name, list)
            }
            LiveSession.activeGroupName = groups.getOrNull(groupIndex)?.name ?: allLabel
        }

        fun select(item: MediaItem) {
            selected = item
            details?.show(item)
            previewPane?.show(item, visible)
        }

        val adapter: BaseAdapter
        val collection: AbsListView
        if (grid) {
            adapter = PosterAdapter { visible }
            collection = GridView(this).apply {
                numColumns = GridView.AUTO_FIT; columnWidth = dp(if (medium) 124 else 104); stretchMode = GridView.STRETCH_COLUMN_WIDTH
                horizontalSpacing = dp(12); verticalSpacing = dp(14); this.adapter = adapter; clipToPadding = false; setPadding(0, 0, 0, dp(16))
                selector = tvSelector(14); setDrawSelectorOnTop(true)
            }
        } else {
            adapter = RowAdapter(kind, mixed) { visible to selected }
            collection = ListView(this).apply {
                divider = null; dividerHeight = dp(4); this.adapter = adapter; isFastScrollEnabled = true
                selector = tvSelector(12); setDrawSelectorOnTop(true); clipToPadding = false; setPadding(0, 0, 0, dp(12))
            }
        }
        mainPane.addView(collection, lp(-1, 0, 1f))

        if (kind == "live" && medium) {
            val okHint = if (previewPane != null && previewMode == "click") "OK Preview / Watch" else "OK Watch"
            mainPane.addView(text("$okHint · Hold OK ★ · ◀ Groups · ☰ Options", 11f, C.faint, 500).apply {
                gravity = Gravity.CENTER; setPadding(dp(4), dp(6), dp(4), dp(8))
            }, lp(-1, -2))
        }

        // TV remote: arrows move between the groups column, the search bar and the list.
        collection.id = View.generateViewId()
        if (searchInput.id == View.NO_ID) searchInput.id = View.generateViewId()
        collection.nextFocusUpId = searchInput.id
        collection.nextFocusRightId = if (overlay) collection.id else previewPane?.videoId ?: collection.id
        previewPane?.linkLeft(collection.id)
        if (overlay && previewPane != null) {
            previewPane.onFirstRow = { id -> collection.nextFocusRightId = if (id != View.NO_ID) id else collection.id }
        }
        searchInput.nextFocusDownId = collection.id
        groupList?.let { gl ->
            gl.nextFocusRightId = collection.id
            collection.nextFocusLeftId = gl.id
            searchInput.nextFocusLeftId = gl.id
        }

        render = {
            val g = groups.getOrNull(groupIndex)?.name ?: allLabel
            liveGroupName = when (kind) { "live" -> g; "favs" -> "Favourites"; "recent" -> "Recently watched"; else -> liveGroupName }
            var list = when (g) {
                allLabel -> base
                "Favourites" -> if (specials.isNotEmpty()) favourites().filter { it.kind == kind } else base.filter { it.category == g }
                "Recently watched" -> if (specials.isNotEmpty()) recent().filter { it.kind == kind || (kind == "series" && it.kind == "episode") } else base.filter { it.category == g }
                else -> cats[g] ?: emptyList()
            }
            if (query.isNotEmpty()) list = list.filter { it.name.contains(query, true) || it.category.contains(query, true) }
            list = when (sort) { 1 -> list.sortedByDescending { it.added }; 2 -> list.sortedBy { it.name.lowercase() }; else -> list }
            visible = list
            adapter.notifyDataSetChanged()
            publishLiveGroups()
            val noun = when (kind) { "live" -> "channels"; "vod" -> "movies"; "series" -> "series"; "episode" -> "episodes"; else -> "items" }
            countLabel.text = if (list.isEmpty()) "Nothing here yet" else "%,d %s".format(list.size, noun)
            if (selected == null || list.none { sameItem(it, selected!!) }) list.firstOrNull()?.let { if (details != null || previewPane != null) select(it) }
        }
        refreshList = { adapter.notifyDataSetChanged() }

        groupList?.setOnItemClickListener { _, _, position, _ ->
            groupIndex = position; groupAdapter.notifyDataSetChanged(); selected = null; render()
            if (foldable) { fold(true); collection.post { collection.requestFocus(); collection.setSelection(0) } }
        }
        groupSpinner?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { if (position != groupIndex) { groupIndex = position; selected = null; render() } }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val sidePane = details != null || previewPane != null
        collection.setOnItemClickListener { _, _, position, _ ->
            val item = visible.getOrNull(position) ?: return@setOnItemClickListener
            val again = selected?.let { sameItem(it, item) } == true
            if (kind == "live" && !guide && previewPane != null) {
                when (previewMode) {
                    "click" -> if (!previewPane.isPreviewing(item)) {
                        selected = item
                        previewPane.show(item, visible, triggerNow = true)
                        adapter.notifyDataSetChanged()
                        return@setOnItemClickListener
                    }
                    "auto" -> if (!again) {
                        select(item); adapter.notifyDataSetChanged(); return@setOnItemClickListener
                    }
                    // "off": 1st OK opens full screen directly
                }
            } else if (sidePane && !again && !(kind == "live" && guide)) {
                select(item); adapter.notifyDataSetChanged(); return@setOnItemClickListener
            }
            when {
                mixed -> openMixed(item, visible)
                kind == "live" && guide && !wide -> withPin(item) { showEpg(item, visible) }
                kind == "live" && guide -> { select(item); adapter.notifyDataSetChanged() }
                else -> { publishLiveGroups(); openItem(item, visible) { browse(kind, data, title, guide, active, onBack) } }
            }
        }
        collection.setOnItemLongClickListener { _, _, position, _ ->
            val item = visible.getOrNull(position) ?: return@setOnItemLongClickListener true
            if (item.kind == "live") {
                // Long press (or holding OK on the remote) adds/removes a favourite; the Menu key has the other options.
                toggleFavourite(item)
                toast(if (isFavourite(item)) "★ Added to favourites" else "Removed from favourites")
                adapter.notifyDataSetChanged()
                publishLiveGroups()
                if (groups.getOrNull(groupIndex)?.name == "Favourites") render()
            } else itemMenu(item, visible)
            true
        }
        collection.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_MENU && ev.action == KeyEvent.ACTION_UP) {
                visible.getOrNull(collection.selectedItemPosition)?.let { itemMenu(it, visible) }; true
            } else if (code == KeyEvent.KEYCODE_DPAD_LEFT && folded) {
                if (ev.action == KeyEvent.ACTION_DOWN) showGroups(); true
            } else false
        }
        // TV remotes: moving focus over a row updates details / schedules live preview without black flashes.
        collection.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (sidePane) visible.getOrNull(position)?.let { select(it); adapter.notifyDataSetChanged() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        if (previewPane != null) resumePreview = {
            // Sync back if the user switched groups or zapped channels inside PlayerActivity.
            val activeGrp = LiveSession.activeGroupName
            val gi = if (activeGrp.isNotBlank()) groups.indexOfFirst { it.name == activeGrp } else -1
            if (gi >= 0 && gi != groupIndex) {
                groupIndex = gi
                groupAdapter.notifyDataSetChanged()
                if (folded) fold(true)
                render()
            }
            val url = prefs.getString("last_live_url", null)
            val item = visible.firstOrNull { it.url == url } ?: selected
            if (item != null) {
                selected = item
                previewPane.reclaimOrShow(item, visible)
                syncMuteIcon()
                adapter.notifyDataSetChanged()
                val pos = visible.indexOfFirst { sameItem(it, item) }
                if (pos >= 0) collection.setSelection(pos)
            }
        }
        if (startOnFavs) {
            fold(true)
            groupSpinner?.setSelection(groupIndex)
            collection.post { collection.requestFocus(); collection.setSelection(0) }
        }
        previewPane?.onWatch = { item -> publishLiveGroups(); openItem(item, visible) { browse(kind, data, title, guide, active, onBack) } }
        details?.onOpen = { item -> openItem(item, visible) { browse(kind, data, title, guide, active, onBack) } }
        render()
    }

    // ---------------------------------------------------------------- list rows

    private inner class RowHolder {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = AbsListView.LayoutParams(-1, dp(68))
        }
        val num = text("", 13f, C.faint, 600).apply { gravity = Gravity.END }
        val logoBox = FrameLayout(this@MainActivity).apply { background = shape(C.panel2, 10) }
        val logo = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(4), dp(4), dp(4), dp(4)) }
        val initials = text("", 11f, C.muted, 800).apply { gravity = Gravity.CENTER }
        val name = text("", 15f, C.text, 600)
        val now = text("", 12f, C.muted)
        val progress = FrameLayout(this@MainActivity).apply { background = shape(C.border, 2) }
        val bar = View(this@MainActivity).apply { background = shape(C.highlight, 2) }
        val star = icon(R.drawable.ic_star_filled, C.gold, 18)
        val replay = icon(R.drawable.ic_replay, C.muted, 16)
        init {
            row.addView(num, lp(dp(34), -2, r = 12))
            logoBox.addView(initials, FrameLayout.LayoutParams(-1, -1))
            logoBox.addView(logo, FrameLayout.LayoutParams(-1, -1))
            row.addView(logoBox, lp(dp(48), dp(48)))
            val info = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(8), 0) }
            info.addView(name); info.addView(now, lp(-1, -2, t = 4))
            progress.addView(bar, FrameLayout.LayoutParams(0, -1))
            info.addView(progress, lp(-1, dp(3), t = 6))
            row.addView(info, lp(0, -2, 1f))
            row.addView(replay, lp(dp(16), dp(16), r = 8))
            row.addView(star)
            row.tag = this
        }
    }

    private fun initialsOf(name: String) = displayName(name).split(' ', '-', '|', ':').filter { t -> t.any { it.isLetterOrDigit() } }.take(2).joinToString("") { it.take(if (it.length <= 3) 3 else 1) }.uppercase().take(4)

    private inner class RowAdapter(val kind: String, val mixed: Boolean, val source: () -> Pair<List<MediaItem>, MediaItem?>) : BaseAdapter() {
        override fun getCount() = source().first.size
        override fun getItem(position: Int) = source().first[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val h = (convertView?.tag as? RowHolder) ?: RowHolder()
            val (rows, sel) = source()
            val item = rows[position]
            val on = sel != null && sameItem(sel, item)
            h.row.background = if (on) shape(C.panel2, 12, C.accent, 2) else shape(Color.TRANSPARENT, 12)
            h.num.text = "" // no channel numbers in the list (the user asked for a cleaner list)
            h.num.visibility = if (h.num.text.isEmpty()) View.GONE else View.VISIBLE
            h.name.text = if (item.kind == "live") displayName(item.name) else item.name
            h.initials.text = initialsOf(h.name.text.toString())
            // Letters only when there is no logo, so they never show through a see-through logo.
            h.initials.visibility = if (item.logoUrl.isBlank() || synchronized(failedLogos) { item.logoUrl in failedLogos }) View.VISIBLE else View.INVISIBLE
            h.logo.tag = item.logoUrl
            h.logo.setImageDrawable(null)
            if (item.logoUrl.isNotBlank()) loadLogo(item.logoUrl, h.logo)
            h.star.visibility = if (isFavourite(item)) View.VISIBLE else View.GONE
            h.replay.visibility = if (item.catchup) View.VISIBLE else View.GONE
            var frac = -1f
            h.now.text = when (item.kind) {
                "live" -> {
                    val e = nowFor(item)
                    if (e != null) { val n = System.currentTimeMillis() / 1000; frac = ((n - e.start).toFloat() / (e.stop - e.start)).coerceIn(0f, 1f); e.title }
                    else if (mixed) item.category else (if (profile?.type == "xtream") "" else item.category)
                }
                "vod", "episode" -> { val f = progressOf(item); if (f > 0f) frac = f; if (mixed) "${kindTitle(item.kind)} · ${remainingLine(item)}" else remainingLine(item) }
                else -> if (mixed) "${kindTitle(item.kind)} · ${item.category}" else item.category
            }
            h.now.visibility = if (h.now.text.isEmpty()) View.GONE else View.VISIBLE
            h.progress.visibility = if (frac >= 0f) View.VISIBLE else View.GONE
            if (frac >= 0f) h.progress.post { h.bar.layoutParams = FrameLayout.LayoutParams((h.progress.width * frac).toInt(), -1); h.bar.requestLayout() }
            return h.row
        }
    }

    /** Current programme for a live channel; loaded lazily and cached until it ends. */
    private fun nowFor(item: MediaItem): EpgEntry? {
        val p = profile ?: return null
        if (p.type != "xtream") return null
        val now = System.currentTimeMillis() / 1000
        if (nowCache.containsKey(item.id)) {
            val e = nowCache[item.id]
            if (e == null || e.stop > now) return e
        }
        synchronized(nowLoading) { if (!nowLoading.add(item.id)) return null }
        epgPool.execute {
            val e = try { Source.epg(p, item.id).firstOrNull { it.isNow() } } catch (_: Exception) { null }
            runOnUiThread {
                nowCache[item.id] = e
                synchronized(nowLoading) { nowLoading.remove(item.id) }
                main.removeCallbacks(listRefresher); main.postDelayed(listRefresher, 250)
            }
        }
        return null
    }

    private val listRefresher = Runnable { refreshList?.invoke() }

    // ---------------------------------------------------------------- poster grid

    private inner class PosterHolder {
        val cell = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val frame = FrameLayout(this@MainActivity).apply { background = shape(C.panel2, 12) }
        val img = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = shape(C.panel2, 12) }
        val placeholder = text("", 12f, C.faint, 600, 3).apply { gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), 0) }
        val rating = badge("", C.bg, C.gold)
        val bar = View(this@MainActivity).apply { setBackgroundColor(C.highlight) }
        val title = text("", 13f, C.text, 600)
        init {
            frame.addView(placeholder, FrameLayout.LayoutParams(-1, -1))
            frame.addView(img, FrameLayout.LayoutParams(-1, -1))
            frame.addView(rating, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
            frame.addView(bar, FrameLayout.LayoutParams(0, dp(4), Gravity.BOTTOM))
            cell.addView(frame, lp(-1, dp(if (medium) 176 else 150)))
            cell.addView(title, lp(-1, -2, t = 8))
            cell.tag = this
        }
    }

    private inner class PosterAdapter(val source: () -> List<MediaItem>) : BaseAdapter() {
        override fun getCount() = source().size
        override fun getItem(position: Int) = source()[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val h = (convertView?.tag as? PosterHolder) ?: PosterHolder()
            val item = source()[position]
            h.title.text = item.name
            h.placeholder.text = item.name
            h.rating.text = "★ ${item.rating.take(3)}"
            h.rating.visibility = if (item.rating.isNotBlank()) View.VISIBLE else View.GONE
            h.img.tag = item.logoUrl; h.img.setImageDrawable(null)
            if (item.logoUrl.isNotBlank()) loadLogo(item.logoUrl, h.img, 240)
            val f = progressOf(item)
            h.bar.visibility = if (f > 0f) View.VISIBLE else View.GONE
            if (f > 0f) h.frame.post { h.bar.layoutParams = FrameLayout.LayoutParams((h.frame.width * f).toInt(), dp(4), Gravity.BOTTOM); h.bar.requestLayout() }
            h.cell.background = focusable(Color.TRANSPARENT, 14, null)
            return h.cell
        }
    }

    // ---------------------------------------------------------------- details card (movies / series)

    private inner class DetailsCard(val kind: String) {
        val view = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; background = shape(C.panel, 18, C.border); setPadding(dp(16), dp(16), dp(16), dp(16)) }
        private val poster = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = shape(C.panel2, 12) }
        private val title = text("", 22f, C.text, 800)
        private val meta = text("", 13f, C.muted)
        private val plot = text("", 13f, C.text2, 400, 3).apply { setLineSpacing(0f, 1.25f) }
        private val playBtn: LinearLayout
        private val favBtn: FrameLayout
        private var current: MediaItem? = null
        var onOpen: ((MediaItem) -> Unit)? = null
        init {
            view.addView(poster, lp(dp(104), dp(150)))
            val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), 0, 0, 0) }
            col.addView(title); col.addView(meta, lp(-1, -2, t = 8)); col.addView(plot, lp(-1, -2, t = 8))
            val btns = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            playBtn = pill("Play", true, R.drawable.ic_play) { current?.let { onOpen?.invoke(it) } }
            favBtn = iconButton(R.drawable.ic_star, "Add to favourites", 44, C.panel2) { current?.let { toggleFavourite(it); show(it); refreshList?.invoke() } }
            btns.addView(playBtn); btns.addView(favBtn, lp(dp(44), dp(44), l = 10))
            col.addView(btns, lp(-2, -2, t = 12))
            view.addView(col, lp(0, -2, 1f))
        }
        fun show(item: MediaItem) {
            current = item
            view.visibility = View.VISIBLE
            title.text = item.name
            poster.tag = item.logoUrl; poster.setImageDrawable(null)
            if (item.logoUrl.isNotBlank()) loadLogo(item.logoUrl, poster, 240)
            val pos = prefs.getLong(Source.resumeKey(item.url), 0L)
            ((playBtn.getChildAt(1)) as TextView).text = when { kind == "series" -> "Episodes"; pos > 0 -> "Resume ${clockTime(pos)}"; else -> "Play" }
            ((favBtn.getChildAt(0)) as ImageView).setImageResource(if (isFavourite(item)) R.drawable.ic_star_filled else R.drawable.ic_star)
            ((favBtn.getChildAt(0)) as ImageView).imageTintList = ColorStateList.valueOf(if (isFavourite(item)) C.gold else C.text)
            fill(item, detailsCache[item.kind + item.id])
            if (!detailsCache.containsKey(item.kind + item.id)) {
                val p = profile ?: return
                epgPool.execute {
                    val d = try { Source.details(p, item) } catch (_: Exception) { null }
                    runOnUiThread { detailsCache[item.kind + item.id] = d; if (current?.let { sameItem(it, item) } == true) fill(item, d) }
                }
            }
        }
        private fun fill(item: MediaItem, d: Details?) {
            val parts = mutableListOf<String>()
            d?.year?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            d?.duration?.takeIf { it.isNotBlank() }?.let { parts.add(it.removePrefix("00:").replace(Regex("^(\\d+):(\\d+):\\d+$"), "$1h $2m")) }
            (item.rating.ifBlank { d?.rating.orEmpty() }).takeIf { it.isNotBlank() }?.let { parts.add("★ ${it.take(3)}") }
            parts.add(d?.genre?.takeIf { it.isNotBlank() } ?: item.category)
            meta.text = parts.joinToString("   ")
            plot.text = d?.plot?.takeIf { it.isNotBlank() } ?: if (d == null && detailsCache.containsKey(item.kind + item.id)) "" else "Loading details…"
            if (item.logoUrl.isBlank() && !d?.cover.isNullOrBlank()) { poster.tag = d!!.cover; loadLogo(d.cover, poster, 240) }
        }
    }

    private fun clockTime(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

    // ---------------------------------------------------------------- live preview pane

    private inner class PreviewPane(val seeThrough: Boolean = false) {
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(12))
            if (seeThrough) background = shape(Color.argb(200, Color.red(C.bg), Color.green(C.bg), Color.blue(C.bg)), 20, C.border)
        }
        val video = FrameLayout(this@MainActivity).apply { background = if (seeThrough) shape(Color.BLACK, 0) else shape(Color.rgb(5, 7, 11), 16, C.border); clipToOutline = true }
        var onFirstRow: ((Int) -> Unit)? = null
        private val playerView = PlayerView(this@MainActivity).apply { useController = false; setShutterBackgroundColor(Color.TRANSPARENT); visibility = View.INVISIBLE }
        private val logoBackdrop = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; alpha = 0.55f }
        private val bufferSpinner = ProgressBar(this@MainActivity).apply { isIndeterminate = true; visibility = View.GONE; indeterminateTintList = ColorStateList.valueOf(C.accent) }
        private val hint = text("", 13f, C.muted).apply { gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0) }
        private val qualityBadge = badge("", C.panel2, C.text).apply { visibility = View.GONE }
        private val muteBadge = badge("MUTED", C.panel2, C.muted).apply { visibility = if (previewMuted) View.VISIBLE else View.GONE }
        private val chName = text("", 15f, C.text, 700)
        private val bigName = text("", 22f, C.text, 800, 2)
        private val nowLabel = text("", 11f, C.highlight, 800).apply { letterSpacing = 0.08f }
        private val nowTitle = text("", 20f, C.text, 700, 2)
        private val nowDesc = text("", 13f, C.muted, 400, 2).apply { setLineSpacing(0f, 1.25f) }
        private val upcoming = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        private var current: MediaItem? = null
        private var playingItem: MediaItem? = null
        private var pending: Runnable? = null
        private var leftId = View.NO_ID
        var onWatch: ((MediaItem) -> Unit)? = null
        val videoId: Int get() = video.id

        private val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                bufferSpinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    playerView.visibility = View.VISIBLE
                    logoBackdrop.visibility = View.GONE
                    hint.visibility = View.GONE
                    refreshQuality()
                }
            }
            override fun onRenderedFirstFrame() {
                playerView.visibility = View.VISIBLE
                logoBackdrop.visibility = View.GONE
                bufferSpinner.visibility = View.GONE
                hint.visibility = View.GONE
                refreshQuality()
            }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) = refreshQuality()
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) = refreshQuality()
            override fun onPlayerError(error: PlaybackException) {
                val url = playingItem?.url ?: return
                if (!LiveSession.triedFallback && url.endsWith(".m3u8")) {
                    LiveSession.tune(this@MainActivity, url.removeSuffix(".m3u8") + ".ts", fallback = true, muted = previewMuted)
                } else {
                    bufferSpinner.visibility = View.GONE
                    playerView.visibility = View.INVISIBLE
                    logoBackdrop.visibility = View.VISIBLE
                    hint.text = "Preview unavailable · press OK for full screen"
                    hint.visibility = View.VISIBLE
                }
            }
        }

        private fun refreshQuality() {
            val q = LiveSession.qualityLabel(LiveSession.player)
            if (q.isEmpty()) qualityBadge.visibility = View.GONE
            else { qualityBadge.text = q; qualityBadge.visibility = View.VISIBLE }
        }

        fun isPreviewing(item: MediaItem): Boolean =
            playingItem?.let { sameItem(it, item) } == true && LiveSession.isSameStream(item.url)

        fun toggleMute() {
            previewMuted = !previewMuted
            LiveSession.player?.volume = if (previewMuted) 0f else 1f
            muteBadge.visibility = if (previewMuted) View.VISIBLE else View.GONE
            toast(if (previewMuted) "Preview muted" else "Preview sound on")
        }

        fun detach() {
            pending?.let { main.removeCallbacks(it) }; pending = null
            LiveSession.player?.removeListener(listener)
            playerView.player = null
        }

        /** Remote: Right from the channel list lands on the small TV (OK = full screen), Down goes into the schedule, Left goes back. */
        fun linkLeft(id: Int) {
            leftId = id
            video.nextFocusLeftId = id; video.nextFocusRightId = video.id; video.nextFocusUpId = video.id
            for (i in 0 until upcoming.childCount) upcoming.getChildAt(i).nextFocusLeftId = id
        }

        init {
            video.addView(logoBackdrop, FrameLayout.LayoutParams(dp(110), dp(110), Gravity.CENTER))
            video.addView(playerView, FrameLayout.LayoutParams(-1, -1))
            video.addView(bufferSpinner, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
            video.addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(42) })
            val badges = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            badges.addView(badge("LIVE", C.red))
            badges.addView(qualityBadge, lp(-2, -2, l = 6))
            badges.addView(muteBadge, lp(-2, -2, l = 6))
            if (seeThrough) {
                badges.addView(chName.apply { setShadowLayer(6f, 0f, 1f, Color.BLACK) }, lp(-2, -2, l = 8))
                video.addView(badges, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(18), dp(24), 0) })
            } else {
                video.addView(badges, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(12), 0, 0) })
                video.addView(chName, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(14), 0, 0, dp(12)) })
            }
            clickable(video) { current?.let { onWatch?.invoke(it) } }
            video.id = View.generateViewId()
            video.nextFocusDownId = video.id
            if (seeThrough) { video.isFocusable = false; video.isClickable = false; view.addView(bigName, lp(-1, -2)) }
            else {
                video.foreground = tvSelector(16)
                view.addView(video, lp(-1, dp(260)))
                view.addView(bigName, lp(-1, -2, t = 16))
            }
            view.addView(nowLabel, lp(-1, -2, t = 8)); view.addView(nowTitle, lp(-1, -2, t = 6)); view.addView(nowDesc, lp(-1, -2, t = 6))
            view.addView(View(this@MainActivity).apply { setBackgroundColor(C.line) }, lp(-1, dp(1), t = 14))
            view.addView(text("SCHEDULE", 11f, C.soft, 800).apply { letterSpacing = 0.1f }, lp(-1, -2, t = 10))
            view.addView(ScrollView(this@MainActivity).apply { isFocusable = false; addView(upcoming) }, if (seeThrough) lp(-1, dp(4 * 42 + 4), t = 4) else lp(-1, 0, 1f, t = 4))
        }

        private fun updateBackdropLogo(item: MediaItem) {
            logoBackdrop.tag = item.logoUrl
            logoBackdrop.setImageDrawable(null)
            if (item.logoUrl.isNotBlank()) loadLogo(item.logoUrl, logoBackdrop, 140)
        }

        fun show(item: MediaItem, siblings: List<MediaItem>?, restartVideo: Boolean = true, force: Boolean = false, triggerNow: Boolean = false) {
            val changed = current?.let { sameItem(it, item) } != true
            current = item
            chName.text = displayName(item.name)
            bigName.text = displayName(item.name)
            if (changed || force) {
                nowLabel.text = ""; nowTitle.text = ""; nowDesc.text = item.category; upcoming.removeAllViews(); video.nextFocusDownId = video.id; onFirstRow?.invoke(View.NO_ID)
                loadGuide(item)
            }
            if (!restartVideo) return

            pending?.let { main.removeCallbacks(it) }; pending = null
            val restricted = prefs.getString("pin", null) != null && isRestricted(item)
            if (restricted) {
                detach(); LiveSession.releaseNow(); playingItem = null
                playerView.visibility = View.INVISIBLE; bufferSpinner.visibility = View.GONE; qualityBadge.visibility = View.GONE
                logoBackdrop.visibility = View.GONE
                hint.text = "Protected by parental PIN"; hint.visibility = View.VISIBLE
                return
            }

            if (previewMode == "off") {
                detach(); LiveSession.releaseNow(); playingItem = null
                playerView.visibility = View.INVISIBLE; bufferSpinner.visibility = View.GONE; qualityBadge.visibility = View.GONE
                updateBackdropLogo(item); logoBackdrop.visibility = View.VISIBLE
                hint.text = if (seeThrough) "" else "Preview off · press OK to watch full screen"
                hint.visibility = if (seeThrough) View.GONE else View.VISIBLE
                return
            }

            // If this channel is already playing in LiveSession, attach immediately with zero re-buffer.
            if (LiveSession.isSameStream(item.url)) {
                attachRunning(item)
                return
            }

            if (previewMode == "click" && !triggerNow) {
                if (playingItem == null) {
                    updateBackdropLogo(item); logoBackdrop.visibility = View.VISIBLE
                    hint.text = if (seeThrough) "" else "Press OK to preview · OK again for full screen"
                    hint.visibility = if (seeThrough) View.GONE else View.VISIBLE
                }
                return
            }

            // Smooth scroll: do NOT stop the current preview immediately! Only switch once highlight settles (~500 ms).
            val delay = if (triggerNow) 0L else if (force) 150L else 500L
            pending = Runnable { startPreview(item) }.also { main.postDelayed(it, delay) }
        }

        /** Reclaims the still-playing ExoPlayer on return from PlayerActivity with zero re-buffer. */
        fun reclaimOrShow(item: MediaItem, siblings: List<MediaItem>?) {
            muteBadge.visibility = if (previewMuted) View.VISIBLE else View.GONE
            if (LiveSession.isSameStream(item.url) && previewMode != "off") {
                current = item
                chName.text = displayName(item.name)
                bigName.text = displayName(item.name)
                loadGuide(item)
                attachRunning(item)
            } else {
                show(item, siblings, force = true)
            }
        }

        private fun attachRunning(item: MediaItem) {
            playingItem = item
            val pl = LiveSession.claimPlayer(this@MainActivity)
            pl.removeListener(listener)
            pl.addListener(listener)
            pl.volume = if (previewMuted) 0f else 1f
            playerView.player = pl
            muteBadge.visibility = if (previewMuted) View.VISIBLE else View.GONE
            val ready = pl.playbackState == Player.STATE_READY
            playerView.visibility = if (ready) View.VISIBLE else View.INVISIBLE
            bufferSpinner.visibility = if (pl.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            logoBackdrop.visibility = if (ready) View.GONE else View.VISIBLE
            hint.visibility = View.GONE
            refreshQuality()
        }

        private fun startPreview(item: MediaItem) {
            if (current?.let { sameItem(it, item) } != true) return
            if (LiveSession.isSameStream(item.url)) { attachRunning(item); return }
            playingItem = item
            qualityBadge.visibility = View.GONE
            updateBackdropLogo(item)
            logoBackdrop.visibility = View.VISIBLE
            playerView.visibility = View.INVISIBLE
            bufferSpinner.visibility = View.VISIBLE
            hint.visibility = View.GONE
            muteBadge.visibility = if (previewMuted) View.VISIBLE else View.GONE
            val pl = LiveSession.tune(this@MainActivity, item.url, fallback = false, muted = previewMuted)
            pl.removeListener(listener)
            pl.addListener(listener)
            playerView.player = pl
        }

        private fun loadGuide(item: MediaItem) {
            val p = profile ?: return
            if (p.type != "xtream") return
            epgPool.execute {
                val list = try { Source.epg(p, item.id) } catch (_: Exception) { emptyList() }
                runOnUiThread {
                    if (current?.let { sameItem(it, item) } != true) return@runOnUiThread
                    val now = System.currentTimeMillis() / 1000
                    val cur = list.firstOrNull { it.isNow(now) }
                    if (cur != null) {
                        nowCache[item.id] = cur
                        nowLabel.text = "NOW · ${timeFmt.format(Date(cur.start * 1000))} – ${timeFmt.format(Date(cur.stop * 1000))}"
                        nowTitle.text = cur.title; nowDesc.text = cur.description
                    } else { nowLabel.text = ""; nowTitle.text = ""; nowDesc.text = "No guide data for this channel" }
                    upcoming.removeAllViews()
                    val shown = (listOfNotNull(cur) + list.filter { it.start >= (cur?.stop ?: now) }).take(9)
                    shown.forEach { e ->
                        val r = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(10), 0)
                            id = View.generateViewId(); isFocusable = true; isClickable = true; background = tvSelector(10)
                            nextFocusLeftId = leftId; nextFocusRightId = id
                        }
                        r.addView(text(if (e === cur) "Now" else timeFmt.format(Date(e.start * 1000)), 14f, if (e === cur) C.highlight else C.muted, 600), lp(dp(56), -2))
                        r.addView(text(e.title, 14f, C.text2), lp(0, -2, 1f))
                        r.setOnClickListener { epgDetails(item, e, null) } // OK on the remote (or a tap) shows the details
                        upcoming.addView(r, lp(-1, dp(42)))
                    }
                    val rows = (0 until upcoming.childCount).map { upcoming.getChildAt(it) }
                    rows.firstOrNull()?.let { video.nextFocusDownId = it.id; it.nextFocusUpId = if (seeThrough) it.id else video.id }
                    onFirstRow?.invoke(rows.firstOrNull()?.id ?: View.NO_ID)
                    rows.lastOrNull()?.let { it.nextFocusDownId = it.id }
                }
            }
        }
    }

    private fun stopPreview() { detachPreview?.invoke(); LiveSession.releaseNow() }

    // ---------------------------------------------------------------- images

    private fun loadLogo(url: String, target: ImageView, sizeDp: Int = 96) =
        LiveSession.loadLogo(this, url, target, sizeDp)

    private fun groupOrderKey(kind: String) = "group_order|$kind|${profile?.base}"
    private fun groupOrder(kind: String): List<String> = try {
        JSONArray(prefs.getString(groupOrderKey(kind), "[]")).let { a -> (0 until a.length()).map { a.getString(it) } }
    } catch (_: Exception) { emptyList() }

    /** Groups in the user's chosen order; groups never arranged follow A–Z. */
    private fun orderedGroups(kind: String, names: Collection<String>): List<String> {
        val order = groupOrder(kind)
        if (order.isEmpty()) return names.sortedBy { it.lowercase() }
        val rank = order.withIndex().associate { it.value to it.index }
        return names.sortedWith(compareBy({ rank[it] ?: Int.MAX_VALUE }, { it.lowercase() }))
    }

    private fun chooseArrange() {
        val p = profile ?: run { configure(); return }
        val kinds = if (p.type == "xtream") listOf("live", "vod", "series") else listOf("live")
        val labels = kinds.map { when (it) { "live" -> "Live TV groups"; "vod" -> "Movie groups"; else -> "Series groups" } } + "Favourite channels"
        AlertDialog.Builder(this).setTitle("Arrange order").setItems(labels.toTypedArray()) { _, which ->
            if (which == kinds.size) { val f = favourites(); arrange("Favourite channels", f.map { it.name }) { order -> storeList("fav_items", order.mapNotNull { i -> f.getOrNull(i) }) }; return@setItems }
            val k = kinds[which]
            fun open(list: List<MediaItem>) {
                val hidden = hiddenGroups(k)
                val names = orderedGroups(k, list.map { it.category }.distinct().filter { it !in hidden })
                arrange(labels[which], names) { order -> prefs.edit().putString(groupOrderKey(k), JSONArray(order.map { names[it] }).toString()).apply() }
            }
            cache[k]?.let { open(it); return@setItems }
            toast("Loading…")
            pool.execute {
                val l = try { Source.load(p, k) } catch (_: Exception) { null }
                runOnUiThread { if (l == null) toast("Couldn't load the list") else { cache[k] = l; open(l) } }
            }
        }.setNegativeButton("Cancel", null).show()
    }

    /** A tick box for the settings lists. */
    private fun tickBox(on: Boolean) = text(if (on) "✓" else "", 14f, C.onAccent, 800).apply {
        gravity = Gravity.CENTER; background = shape(if (on) C.accent else Color.TRANSPARENT, 6, if (on) C.accent else C.muted, 2)
    }

    /** Settings screen: a list on the left and its buttons in their own column on the right (one press of ▶ from the list). */
    private fun sideScreen(title: String, hint: String): Triple<LinearLayout, LinearLayout, TextView> {
        val content = shell("settings")
        back = { home() }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 40 else 16), dp(24), dp(if (medium) 40 else 16), dp(16)) }
        content.addView(page, lp(-1, -1))
        page.addView(text(title, 26f, C.text, 800))
        page.addView(text(hint, 14f, C.muted, 400, 3).apply { setPadding(0, dp(6), 0, dp(6)) })
        val status = text("", 13f, C.soft, 600, 2).apply { setPadding(0, 0, 0, dp(10)) }
        page.addView(status)
        val body = LinearLayout(this).apply { orientation = if (medium) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        page.addView(body, lp(-1, 0, 1f))
        return Triple(body, page, status)
    }

    private fun sideColumn(body: LinearLayout, list: ListView): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (medium) {
            body.addView(list, lp(0, -1, 1f))
            body.addView(ScrollView(this).apply { isFocusable = false; isVerticalScrollBarEnabled = false; addView(col) }, lp(dp(300), -1, l = 24))
        } else {
            body.addView(ScrollView(this).apply { isFocusable = false; addView(col) }, lp(-1, dp(170), b = 10))
            body.addView(list, lp(-1, 0, 1f))
        }
        return col
    }

    private fun sideTitle(label: String) = text(label, 11f, C.soft, 800).apply { letterSpacing = 0.1f; setPadding(dp(4), dp(6), 0, dp(8)) }

    /** Wire Left/Right between the list and the buttons column. */
    private fun linkSide(list: ListView, col: View) {
        if (list.id == View.NO_ID) list.id = View.generateViewId()
        val buttons = mutableListOf<View>()
        fun walk(v: View) { if (v.isFocusable && v !is ScrollView) buttons.add(v) else if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
        walk(col)
        buttons.forEach { b -> if (b.id == View.NO_ID) b.id = View.generateViewId(); val p = b.parent as? ViewGroup; if (p === col || p?.getChildAt(0) === b) b.nextFocusLeftId = list.id }
        buttons.firstOrNull()?.let { list.nextFocusRightId = it.id }
        if (!medium) list.nextFocusUpId = buttons.firstOrNull()?.id ?: View.NO_ID
    }

    /** Reorder screen. OK ticks items (or tick a whole country on the right) and the buttons move all ticked items together.
     *  Holding OK on one item picks it up: move it with Up / Down, OK drops it. [save] gets the new order as original indexes. */
    private fun arrange(title: String, names: List<String>, save: (List<Int>) -> Unit) {
        if (names.isEmpty()) { toast("Nothing to arrange yet"); return }
        val (body, _, status) = sideScreen(title, "Press OK to tick items, or pick a whole country on the right, then move them all together. Hold OK on one item to move just that one with ▲ / ▼. The order is saved straight away.")
        val order = names.indices.toMutableList()
        val ticked = mutableSetOf<Int>() // original indexes
        var held = -1
        var placing = false
        lateinit var list: ListView
        val adapter = object : BaseAdapter() {
            override fun getCount() = order.size
            override fun getItem(position: Int) = names[order[position]]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val v = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
                    addView(text("", 13f, C.faint, 700).apply { gravity = Gravity.END }, lp(dp(28), -2, r = 12))
                    addView(tickBox(false), lp(dp(24), dp(24), r = 12))
                    addView(text("", 15f, C.text, 600), lp(0, -2, 1f))
                    addView(text("", 11f, C.soft, 800).apply { letterSpacing = 0.06f })
                    layoutParams = AbsListView.LayoutParams(-1, dp(50))
                }
                val on = position == held
                val tick = order[position] in ticked
                (v.getChildAt(0) as TextView).text = (position + 1).toString()
                (v.getChildAt(1) as TextView).apply {
                    text = if (tick) "✓" else ""
                    background = shape(if (tick) C.accent else Color.TRANSPARENT, 6, if (tick) C.accent else C.muted, 2)
                }
                (v.getChildAt(2) as TextView).text = names[order[position]]
                (v.getChildAt(3) as TextView).text = if (on) "▲▼ MOVING" else ""
                v.background = shape(if (on || tick) C.accentTint else C.panel, 12, if (on) C.accent else C.border, if (on) 2 else 1)
                return v
            }
        }
        list = ListView(this).apply {
            divider = null; dividerHeight = dp(6); this.adapter = adapter
            selector = tvSelector(12); setDrawSelectorOnTop(true); clipToPadding = false; setPadding(0, 0, 0, dp(16))
        }
        val col = sideColumn(body, list)
        fun refresh() { adapter.notifyDataSetChanged() }
        fun saved(msg: String) { save(order.toList()); refresh(); status.text = msg }
        fun moveTo(to: Int) {
            if (held < 0 || to < 0 || to >= order.size || to == held) return
            order.add(to, order.removeAt(held)); held = to
            list.setSelection(to)
            saved("Moving “${names[order[to]]}” · now number ${to + 1}")
        }
        fun moveTicked(top: Boolean) {
            if (ticked.isEmpty()) { status.text = "Tick some items first, or pick a country."; return }
            val picked = order.filter { it in ticked }; val rest = order.filter { it !in ticked }
            order.clear(); order.addAll(if (top) picked + rest else rest + picked)
            val n = picked.size; ticked.clear(); placing = false
            saved("$n moved to the ${if (top) "top" else "bottom"}, keeping their order. Saved.")
            list.setSelection(if (top) 0 else order.size - n)
        }
        fun placeTicked(position: Int) {
            val target = order[position]
            if (target in ticked) { status.text = "Choose an item that isn't ticked: the ticked ones go just above it."; return }
            val picked = order.filter { it in ticked }; val rest = order.filter { it !in ticked }
            val at = rest.indexOf(target)
            order.clear(); order.addAll(rest.take(at) + picked + rest.drop(at))
            val n = picked.size; ticked.clear(); placing = false
            saved("$n moved above “${names[target]}”, keeping their order. Saved.")
            list.setSelection(at)
        }
        list.setOnItemClickListener { _, _, position, _ ->
            when {
                held >= 0 -> { if (held != position) moveTo(position); held = -1; status.text = "Dropped. Saved." }
                placing -> placeTicked(position)
                else -> { val i = order[position]; if (!ticked.remove(i)) ticked.add(i); status.text = if (ticked.isEmpty()) "" else "${ticked.size} ticked · press ▶ for the buttons" }
            }
            refresh()
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            held = if (held == position) -1 else position; placing = false
            status.text = if (held >= 0) "Move “${names[order[position]]}” with ▲ / ▼, then press OK to drop it." else ""
            refresh(); true
        }
        list.setOnKeyListener { _, code, ev ->
            if (held < 0 || ev.action != KeyEvent.ACTION_DOWN) false
            else when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> { moveTo(held - 1); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { moveTo(held + 1); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }
        // Countries: "All UK", "All FR"… tick (or untick) every item of that country.
        val countries = linkedMapOf<String, MutableList<Int>>()
        names.forEachIndexed { i, n -> countryOf(n)?.let { countries.getOrPut(it) { mutableListOf() }.add(i) } }
        countries.entries.removeAll { it.value.size < 2 }
        if (countries.isNotEmpty()) {
            col.addView(sideTitle("SELECT A COUNTRY"))
            countries.entries.chunked(3).forEach { line ->
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                line.forEach { (code, idx) ->
                    r.addView(pill("All $code") {
                        val all = ticked.containsAll(idx)
                        if (all) ticked.removeAll(idx.toSet()) else ticked.addAll(idx)
                        placing = false; refresh()
                        status.text = if (all) "$code unticked." else "All $code ticked (${idx.size}). Now choose where to put them."
                    }.apply { setPadding(dp(12), 0, dp(12), 0) }, lp(0, dp(42), 1f, r = 6))
                }
                repeat(3 - line.size) { r.addView(View(this), lp(0, 1, 1f, r = 6)) }
                col.addView(r, lp(-1, -2, b = 8))
            }
        }
        col.addView(sideTitle("MOVE TICKED"))
        col.addView(pill("⤒  Move ticked to the top", primary = true) { moveTicked(true) }, lp(-1, dp(44), b = 8))
        col.addView(pill("⤓  Move ticked to the bottom") { moveTicked(false) }, lp(-1, dp(44), b = 8))
        col.addView(pill("↕  Move ticked to a place…") {
            if (ticked.isEmpty()) { status.text = "Tick some items first, or pick a country."; return@pill }
            placing = true
            status.text = "Now press OK on the item where they should go: the ticked ones go just above it."
            list.requestFocus()
        }, lp(-1, dp(44), b = 8))
        col.addView(pill("Clear ticks") { ticked.clear(); placing = false; refresh(); status.text = "" }, lp(-1, dp(44), b = 8))
        col.addView(pill("Done") { home() }, lp(-1, dp(44), b = 8))
        linkSide(list, col)
        list.post { list.requestFocus(); list.setSelection(0) }
    }

    private fun chooseGroupsToManage() {
        val p = profile ?: run { configure(); return }
        val kinds = if (p.type == "xtream") listOf("live", "vod", "series") else listOf("live")
        val labels = kinds.map { when (it) { "live" -> "Live TV"; "vod" -> "Movies"; else -> "Series" } }
        AlertDialog.Builder(this).setTitle("Hide / show groups").setItems(labels.toTypedArray()) { _, which ->
            val k = kinds[which]
            cache[k]?.let { manageGroups(it, k); return@setItems }
            toast("Loading ${labels[which].lowercase()}…")
            pool.execute {
                val l = try { Source.load(p, k) } catch (_: Exception) { null }
                runOnUiThread { if (l == null) toast("Couldn't load the list") else { cache[k] = l; manageGroups(l, k) } }
            }
        }.setNegativeButton("Cancel", null).show()
    }

    private fun manageGroups(source: List<MediaItem> = cache["live"] ?: emptyList(), kind: String = "live", after: () -> Unit = {}) {
        val groups = source.map { it.category }.distinct().sorted()
        if (groups.isEmpty()) { toast("Load a playlist first"); return }
        val hidden = hiddenGroups(kind).toMutableSet()
        val (body, _, status) = sideScreen("Show or hide ${kindTitle(kind)} groups", "Press OK to tick or untick a group: ticked groups are shown. The buttons are in the column on the right, one press of ▶ away.")
        val adapter = object : BaseAdapter() {
            override fun getCount() = groups.size
            override fun getItem(position: Int) = groups[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val v = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
                    addView(tickBox(false), lp(dp(24), dp(24), r = 14))
                    addView(text("", 15f, C.text, 600), lp(0, -2, 1f))
                    layoutParams = AbsListView.LayoutParams(-1, dp(50))
                }
                val on = groups[position] !in hidden
                (v.getChildAt(0) as TextView).apply {
                    text = if (on) "✓" else ""
                    background = shape(if (on) C.accent else Color.TRANSPARENT, 6, if (on) C.accent else C.muted, 2)
                }
                (v.getChildAt(1) as TextView).apply { text = groups[position]; setTextColor(if (on) C.text else C.muted) }
                v.background = shape(C.panel, 12, C.border)
                return v
            }
        }
        val list = ListView(this).apply {
            divider = null; dividerHeight = dp(6); this.adapter = adapter
            selector = tvSelector(12); setDrawSelectorOnTop(true); clipToPadding = false; setPadding(0, 0, 0, dp(16))
        }
        val col = sideColumn(body, list)
        lateinit var toggle: LinearLayout
        fun update() {
            adapter.notifyDataSetChanged()
            (toggle.getChildAt(0) as TextView).text = if (hidden.isEmpty()) "Hide all" else "Show all"
            status.text = "${groups.size - hidden.size} of ${groups.size} groups shown"
        }
        list.setOnItemClickListener { _, _, position, _ -> val g = groups[position]; if (!hidden.remove(g)) hidden.add(g); update() }
        col.addView(sideTitle("ACTIONS"))
        // "Hide all" unticks every group (then tick the ones you want and Save); "Show all" ticks them all again.
        toggle = pill("Hide all") {
            val showAll = hidden.isNotEmpty()
            hidden.clear(); if (!showAll) hidden.addAll(groups)
            update()
        }
        col.addView(toggle, lp(-1, dp(44), b = 8))
        col.addView(pill("Save", primary = true) {
            prefs.edit().putStringSet(hiddenKey(kind), hidden).remove("hidden_groups").apply()
            toast("Saved"); after(); home()
        }, lp(-1, dp(44), b = 8))
        col.addView(pill("Cancel") { home() }, lp(-1, dp(44), b = 8))
        linkSide(list, col)
        update()
        list.post { list.requestFocus(); list.setSelection(0) }
    }

    // ---------------------------------------------------------------- favourites & recent

    private fun storedList(key: String): List<MediaItem> = LiveSession.storedList(prefs, key, profile?.base)
    private fun storeList(key: String, list: List<MediaItem>) = LiveSession.storeList(prefs, key, list, profile?.base)
    private fun sameItem(a: MediaItem, b: MediaItem) = LiveSession.sameItem(a, b)
    private fun favourites() = LiveSession.favourites(prefs, profile?.base)
    private fun isFavourite(item: MediaItem) = LiveSession.isFavourite(prefs, item, profile?.base)
    private fun toggleFavourite(item: MediaItem) { LiveSession.toggleFavourite(prefs, item, profile?.base) }
    private fun recent() = storedList("recent_items")
    private fun addRecent(item: MediaItem) = LiveSession.addRecent(prefs, item, profile?.base)

    // ---------------------------------------------------------------- opening items

    private fun isRestricted(item: MediaItem) = LiveSession.isRestricted(item)

    private fun withPin(item: MediaItem, go: () -> Unit) {
        val pin = prefs.getString("pin", null)
        if (pin == null || !isRestricted(item)) { go(); return }
        val entry = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD }
        AlertDialog.Builder(this).setTitle("Parental PIN").setView(entry).setPositiveButton("Unlock") { _, _ -> if (entry.text.toString() == pin) go() else toast("Incorrect PIN") }.setNegativeButton("Cancel", null).show()
    }

    private fun openMixed(item: MediaItem, list: List<MediaItem>) = openItem(item, list) { home() }

    private fun openItem(item: MediaItem, siblings: List<MediaItem>, returnTo: () -> Unit) = withPin(item) {
        val p = profile ?: return@withPin
        when (item.kind) {
            "series" -> {
                val content = shell("series")
                back = returnTo
                content.addView(ProgressBar(this).apply { isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(C.accent) }, lp(dp(48), dp(48)).apply { gravity = Gravity.CENTER; topMargin = dp(80) })
                pool.execute {
                    try {
                        val eps = Source.episodes(p, item.seriesId.ifBlank { item.id }).map { it.copy(logoUrl = it.logoUrl.ifBlank { item.logoUrl }) }
                        runOnUiThread { browse("episode", eps, item.name, active = "series", onBack = returnTo) }
                    } catch (e: Exception) { runOnUiThread { toast(e.message ?: "Episodes unavailable"); returnTo() } }
                }
            }
            "live" -> playLive(item, siblings)
            else -> { addRecent(item); startPlayer(item.url, item.name, live = false) }
        }
    }

    private fun itemMenu(item: MediaItem, siblings: List<MediaItem>) {
        val rows = mutableListOf<DrawerRow>()
        val primaryLabel = when { item.kind == "live" -> "Watch now"; item.kind == "series" -> "Episodes"; else -> "Play" }
        rows.add(DrawerRow(primaryLabel) { closeDrawer(false); openItem(item, siblings) { home() } })
        val fav = isFavourite(item)
        rows.add(DrawerRow(if (fav) "★  Remove from favourites" else "☆  Add to favourites") {
            toggleFavourite(item); refreshList?.invoke()
            toast(if (isFavourite(item)) "★ Added to favourites" else "Removed from favourites")
            closeDrawer()
        })
        if (item.kind == "live") {
            if (profile?.type == "xtream") rows.add(DrawerRow("Programme guide", "Schedule") { closeDrawer(false); withPin(item) { showEpg(item, siblings) } })
            if (item.catchup && profile?.type == "xtream") rows.add(DrawerRow("Catch-up / replay", "Archive") { closeDrawer(false); withPin(item) { catchup(item) } })
            rows.add(DrawerRow("Record channel", "30m – 3h") { closeDrawer(false); recordLive(item) })
        } else if (item.kind != "series") {
            rows.add(DrawerRow("Download to device") {
                RecordingService.start(this, item.url, item.name, 0)
                toast("Download started · see Recordings")
                closeDrawer()
            })
        }
        showDrawer(
            titleText = if (item.kind == "live") displayName(item.name) else item.name,
            subtitleText = item.category,
            rows = rows
        )
    }

    private fun ensureLiveGroups(siblings: List<MediaItem>) {
        if (LiveSession.groups.isNotEmpty()) return
        val allLive = cache["live"] ?: siblings.filter { it.kind == "live" }
        if (allLive.isEmpty()) return
        val hidden = hiddenGroups("live")
        val base = allLive.filter { it.category !in hidden }
        val cats = base.groupBy { it.category }
        val built = mutableListOf<ChannelGroup>()
        built.add(ChannelGroup("All channels", base))
        built.add(ChannelGroup("Favourites", favourites().filter { it.kind == "live" }))
        built.add(ChannelGroup("Recently watched", recent().filter { it.kind == "live" }))
        orderedGroups("live", cats.keys).forEach { name -> built.add(ChannelGroup(name, cats[name] ?: emptyList())) }
        LiveSession.groups = built
    }

    private fun playLive(item: MediaItem, siblings: List<MediaItem>) {
        // Zero-rebuffer hand-off: keep the running ExoPlayer alive if it is already playing this channel.
        detachPreview?.invoke()
        if (LiveSession.isSameStream(item.url)) {
            LiveSession.prepareHandoff()
        } else {
            LiveSession.releaseNow()
        }
        addRecent(item)
        ensureLiveGroups(siblings)
        val channels = siblings.filter { it.kind == "live" }.ifEmpty { listOf(item) }
        val grp = liveGroupName ?: LiveSession.activeGroupName.ifBlank { "All channels" }
        LiveSession.activeGroupName = grp
        val idx = channels.indexOfFirst { sameItem(it, item) }.coerceAtLeast(0)
        val list = if (channels.size > 1200) { val from = (idx - 600).coerceAtLeast(0); channels.subList(from, (from + 1200).coerceAtMost(channels.size)) } else channels
        val i = list.indexOfFirst { sameItem(it, item) }.coerceAtLeast(0)
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra("url", item.url).putExtra("name", item.name).putExtra("live", true)
            .putExtra("urls", list.map { it.url }.toTypedArray())
            .putExtra("names", list.map { it.name }.toTypedArray())
            .putExtra("ids", list.map { it.id }.toTypedArray())
            .putExtra("logos", list.map { it.logoUrl }.toTypedArray())
            .putExtra("nums", list.mapIndexed { n, c -> if (c.num > 0) c.num else n + 1 }.toIntArray())
            .putExtra("index", i)
            .putExtra("group", grp))
    }

    private fun epgDetails(item: MediaItem, e: EpgEntry, siblings: List<MediaItem>?) {
        AlertDialog.Builder(this).setTitle(e.title)
            .setMessage("${dayFmt.format(Date(e.start * 1000))}  ${timeFmt.format(Date(e.start * 1000))}–${timeFmt.format(Date(e.stop * 1000))}\n\n${e.description.ifBlank { "No description." }}")
            .setPositiveButton("Watch channel") { _, _ -> playLive(item, siblings ?: listOf(item)) }
            .setNegativeButton("Close", null).show()
    }

    private fun showEpg(item: MediaItem, siblings: List<MediaItem>) {
        val p = profile ?: return
        toast("Loading guide…")
        pool.execute {
            try {
                val now = System.currentTimeMillis() / 1000
                val entries = Source.epg(p, item.id).filter { it.stop > now }
                runOnUiThread {
                    val b = AlertDialog.Builder(this).setTitle(item.name + " · TV Guide")
                    if (entries.isEmpty()) b.setMessage("No guide data available for this channel.")
                    else b.setItems(entries.map { (if (it.isNow(now)) "▶ NOW  " else "") + "${timeFmt.format(Date(it.start * 1000))}–${timeFmt.format(Date(it.stop * 1000))}  ${it.title}" }.toTypedArray()) { _, which -> epgDetails(item, entries[which], siblings) }
                    b.setPositiveButton("Watch now") { _, _ -> playLive(item, siblings) }
                    if (item.catchup) b.setNeutralButton("Catch-up") { _, _ -> catchup(item) }
                    b.setNegativeButton("Close", null).show()
                }
            } catch (e: Exception) { runOnUiThread { toast("Guide unavailable: ${e.message}") } }
        }
    }

    /** Lists past programmes that the provider keeps in its archive and plays them via timeshift. */
    private fun catchup(item: MediaItem) {
        val p = profile ?: return
        toast("Loading archive…")
        pool.execute {
            try {
                val now = System.currentTimeMillis() / 1000
                val limit = now - (item.archiveDays.coerceAtLeast(1) * 86400L)
                val past = Source.epg(p, item.id, full = true).filter { it.isPast(now) && it.start >= limit && (it.hasArchive || item.catchup) }.reversed()
                runOnUiThread {
                    if (past.isEmpty()) { toast("No replay programmes available for this channel"); return@runOnUiThread }
                    val labels = past.map { "${dayFmt.format(Date(it.start * 1000))}  ${timeFmt.format(Date(it.start * 1000))}  ${it.title}" }
                    AlertDialog.Builder(this).setTitle("Replay · ${item.name}").setItems(labels.toTypedArray()) { _, which ->
                        val e = past[which]
                        val url = Source.timeshiftUrl(p, item.id, e.serverStart, e.durationMinutes)
                        if (url == null) toast("This programme can't be replayed") else { stopPreview(); addRecent(item); startPlayer(url, "${item.name} · ${e.title}", live = false) }
                    }.setNegativeButton("Close", null).show()
                }
            } catch (e: Exception) { runOnUiThread { toast("Replay unavailable: ${e.message}") } }
        }
    }

    private fun startPlayer(url: String, name: String, live: Boolean) {
        stopPreview()
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("url", url).putExtra("name", name).putExtra("live", live))
    }

    // ---------------------------------------------------------------- settings

    private fun showAccount() {
        val p = profile ?: run { configure(); return }
        if (p.type != "xtream") { toast("Account details are only available for Xtream accounts"); return }
        toast("Checking account…")
        pool.execute {
            try {
                val a = Source.account(p)
                runOnUiThread {
                    val expiry = if (a.expiry > 0) expFmt.format(Date(a.expiry * 1000)) else "Unlimited"
                    AlertDialog.Builder(this).setTitle("Xtream account")
                        .setMessage("Server: ${Source.base(p)}\nUser: ${p.username}\nStatus: ${a.status}${if (a.isTrial) " (trial)" else ""}\nExpires: $expiry\nConnections: ${a.activeConnections} / ${a.maxConnections}" +
                            (if (a.serverTimezone.isNotBlank()) "\nServer time zone: ${a.serverTimezone}" else ""))
                        .setPositiveButton("OK", null).show()
                }
            } catch (e: Exception) { runOnUiThread { toast(e.message ?: "Unable to reach server") } }
        }
    }

    private fun changePin() {
        val existing = prefs.getString("pin", null)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), 0) }
        val old = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD; hint = "Current PIN" }
        val entry = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD; hint = "New PIN, 4–8 digits" }
        if (existing != null) box.addView(old)
        box.addView(entry)
        val b = AlertDialog.Builder(this).setTitle("Parental PIN").setMessage("Basic category keyword protection. This is not a certified parental-control system.").setView(box).setPositiveButton("Save") { _, _ ->
            if (existing != null && old.text.toString() != existing) { toast("Incorrect current PIN"); return@setPositiveButton }
            val value = entry.text.toString(); if (value.matches(Regex("\\d{4,8}"))) { prefs.edit().putString("pin", value).apply(); toast("PIN saved") } else toast("Use 4–8 digits")
        }.setNegativeButton("Cancel", null)
        if (existing != null) b.setNeutralButton("Remove PIN") { _, _ -> if (old.text.toString() == existing) { prefs.edit().remove("pin").apply(); toast("PIN removed") } else toast("Incorrect current PIN") }
        b.show()
    }

    private fun settings(focusIndex: Int = 0) {
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }
        val previewVal = when (previewMode) { "click" -> "On 1st OK"; "off" -> "Off"; else -> "Auto" }
        val upDownVal = if (prefs.getString("tv_updown_mode", "zap") == "list") "Channel list" else "Zap straight"
        val startLastVal = if (prefs.getBoolean("start_on_last_live", false)) "On" else "Off"
        val doubleBackVal = if (prefs.getBoolean("double_back_exit", true)) "On" else "Off"
        val liveStyleVal = if (prefs.getBoolean("live_overlay", true)) "See-through" else "Small TV"
        val homeStyleVal = if (prefs.getBoolean("start_page", true)) "Suggestions" else "Classic"
        val pinVal = if (prefs.getString("pin", null) != null) "On" else "Off"
        val themeVal = C.presets.getOrNull(C.themeIndex)?.name ?: ""

        fun subChoice(title: String, choices: List<Pair<String, Boolean>>, parentIndex: Int, onPick: (Int) -> Unit) {
            showDrawer(
                titleText = title,
                subtitleText = "▲▼ Choose · OK Save · ◀ Back",
                rows = choices.mapIndexed { i, (label, isCur) ->
                    DrawerRow(label, "", isCur) { onPick(i); settings(parentIndex) }
                },
                focusIndex = choices.indexOfFirst { it.second }.coerceAtLeast(0),
                onBackInDrawer = { settings(parentIndex) }
            )
        }

        val rows = listOf(
            DrawerRow("Channel preview", previewVal) {
                subChoice("Channel preview", listOf(
                    "Auto-preview on highlight" to (previewMode == "auto"),
                    "Preview on 1st OK, watch on 2nd OK" to (previewMode == "click"),
                    "Off (watch full screen straight away)" to (previewMode == "off")
                ), 0) { w ->
                    prefs.edit().putString("preview_mode", when (w) { 1 -> "click"; 2 -> "off"; else -> "auto" }).apply()
                }
            },
            DrawerRow("Remote ▲ / ▼ in Live TV", upDownVal) {
                subChoice("Remote ▲ / ▼ in Live TV", listOf(
                    "Zap straight to next / previous channel" to (prefs.getString("tv_updown_mode", "zap") != "list"),
                    "Open channel list" to (prefs.getString("tv_updown_mode", "zap") == "list")
                ), 1) { w ->
                    prefs.edit().putString("tv_updown_mode", if (w == 1) "list" else "zap").apply()
                }
            },
            DrawerRow("Start on last live channel", startLastVal) {
                val next = !prefs.getBoolean("start_on_last_live", false)
                prefs.edit().putBoolean("start_on_last_live", next).apply()
                toast(if (next) "App will open straight to your last live channel" else "App will open on Home")
                settings(2)
            },
            DrawerRow("Double-press Back to exit", doubleBackVal) {
                val next = !prefs.getBoolean("double_back_exit", true)
                prefs.edit().putBoolean("double_back_exit", next).apply()
                settings(3)
            },
            DrawerRow("Live TV style", liveStyleVal) {
                subChoice("Live TV style", listOf(
                    "See-through over the live channel" to prefs.getBoolean("live_overlay", true),
                    "Classic with small TV" to !prefs.getBoolean("live_overlay", true)
                ), 4) { w ->
                    prefs.edit().putBoolean("live_overlay", w == 0).apply()
                }
            },
            DrawerRow("Home screen style", homeStyleVal) {
                subChoice("Home screen style", listOf(
                    "Full-screen suggestions" to prefs.getBoolean("start_page", true),
                    "Classic tiles" to !prefs.getBoolean("start_page", true)
                ), 5) { w ->
                    prefs.edit().putBoolean("start_page", w == 0).apply(); closeDrawer(false); home()
                }
            },
            DrawerRow("Hide / show groups") { closeDrawer(false); chooseGroupsToManage() },
            DrawerRow("Arrange order") { closeDrawer(false); chooseArrange() },
            DrawerRow("Colours", themeVal) { closeDrawer(false); colours() },
            DrawerRow("Playlists") { closeDrawer(false); configure() },
            DrawerRow("Account information") { closeDrawer(false); showAccount() },
            DrawerRow("Parental PIN", pinVal) { closeDrawer(false); changePin() },
            DrawerRow("Recently watched") { closeDrawer(false); browse("recent", recent(), "Recently watched") },
            DrawerRow("Refresh playlist data") {
                cache.clear(); detailsCache.clear(); LiveSession.clearCaches()
                prefs.edit().remove("acct_time|${profile?.base}").apply()
                toast("Playlist data will reload"); closeDrawer()
            },
            DrawerRow("Network safety") { closeDrawer(false); networkSafety() },
            DrawerRow("About YepPlayer", "v$ver") {
                closeDrawer(false)
                AlertDialog.Builder(this).setTitle("YepPlayer $ver")
                    .setMessage("A personal IPTV player for authorised playlists.\n\nTV Remote tips:\n• ▲ / ▼ or CH±: zap channels instantly\n• OK: open channel list (◀ inside list switches groups)\n• Hold OK: add/remove ★ Favourite\n• ◀: flip to previous channel (A ↔ B)\n• ▶ / Menu: Audio, Subtitles, Aspect, Guide & Record\n• 0–9: direct channel number")
                    .setPositiveButton("OK", null).show()
            }
        )
        showDrawer(
            titleText = "Settings",
            badgeText = if (ver.isNotBlank()) "v$ver" else "",
            rows = rows,
            focusIndex = focusIndex
        )
    }

    private fun recordLive(item: MediaItem) {
        val url = if (item.url.endsWith(".m3u8") && item.url.contains("/live/")) item.url.removeSuffix(".m3u8") + ".ts" else item.url
        if (url.substringBefore('?').endsWith(".m3u8")) { toast("This channel's stream type can't be recorded"); return }
        val mins = intArrayOf(30, 60, 120, 180)
        AlertDialog.Builder(this).setTitle("Record ${item.name}").setItems(arrayOf("30 minutes", "1 hour", "2 hours", "3 hours")) { _, which ->
            stopPreview()
            RecordingService.start(this, url, item.name, mins[which]); toast("Recording started · see Recordings")
        }.setNegativeButton("Cancel", null).show()
    }

    /** Recorded channels and downloaded films, stored in the app's own folder. */
    private fun recordings() {
        val content = shell("recordings")
        back = { home() }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 28 else 14), dp(20), dp(if (medium) 28 else 14), 0) }
        content.addView(page, lp(-1, -1))
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(iconButton(R.drawable.ic_back, "Back", 44, C.panel2) { home() })
        head.addView(text("Recordings", 24f, C.text, 800).apply { setPadding(dp(12), 0, 0, 0) }, lp(0, -2, 1f))
        page.addView(head)
        page.addView(text("Record a channel from the player (the ● button) or by long-pressing a channel. Films and episodes can be downloaded the same way. Recording uses one extra connection of your account.", 13f, C.muted, 400, 3).apply { setPadding(0, dp(12), 0, dp(12)) })
        val dir = RecordingService.dir(this)
        var files = listOf<java.io.File>()
        val sizeFmt = { b: Long -> if (b > 1024L * 1024 * 1024) "%.1f GB".format(b / 1073741824.0) else "${b / 1048576} MB" }
        val adapter = object : BaseAdapter() {
            override fun getCount() = files.size
            override fun getItem(position: Int) = files[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val f = files[position]
                val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(10)); background = shape(C.panel, 14, C.border) }
                val active = RecordingService.isRecording(f)
                row.addView(icon(if (active) R.drawable.ic_record else R.drawable.ic_play, if (active) C.red else C.text, 22))
                val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
                col.addView(text(f.nameWithoutExtension, 15f, C.text, 600))
                col.addView(text((if (active) "● Recording · " else "") + sizeFmt(f.length()) + " · " + dayFmt.format(Date(f.lastModified())) + " " + timeFmt.format(Date(f.lastModified())), 12f, if (active) C.highlight else C.muted).apply { setPadding(0, dp(4), 0, 0) })
                row.addView(col, lp(0, -2, 1f))
                return row
            }
        }
        val list = ListView(this).apply {
            divider = null; dividerHeight = dp(8); this.adapter = adapter
            selector = tvSelector(14); setDrawSelectorOnTop(true)
        }
        val empty = text("No recordings yet", 15f, C.muted).apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, 0) }
        page.addView(empty, lp(-1, -2))
        page.addView(list, lp(-1, 0, 1f))
        fun reload() {
            files = (dir.listFiles()?.filter { it.isFile } ?: emptyList()).sortedByDescending { it.lastModified() }
            empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
            adapter.notifyDataSetChanged()
        }
        reload()
        list.post { if (files.isNotEmpty()) { list.requestFocus(); list.setSelection(0) } }
        val ticker = object : Runnable { override fun run() { if (list.isAttachedToWindow) { reload(); main.postDelayed(this, 3000) } } }
        main.postDelayed(ticker, 3000)
        list.setOnItemClickListener { _, _, position, _ ->
            val f = files.getOrNull(position) ?: return@setOnItemClickListener
            startPlayer(android.net.Uri.fromFile(f).toString(), f.nameWithoutExtension, live = false)
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            val f = files.getOrNull(position) ?: return@setOnItemLongClickListener true
            val job = RecordingService.jobs.values.firstOrNull { it.file == f }
            val b = AlertDialog.Builder(this).setTitle(f.nameWithoutExtension)
            if (job != null) b.setPositiveButton("Stop recording") { _, _ -> RecordingService.stop(this, job.id); toast("Stopping…") }
            else b.setPositiveButton("Delete") { _, _ -> f.delete(); reload() }
            b.setNegativeButton("Cancel", null).show(); true
        }
    }

    // ---------------------------------------------------------------- colours

    private fun colours() {
        val content = shell("settings")
        back = { home() }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        content.addView(row, lp(-1, -1))
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 32 else 16), dp(24), dp(if (medium) 24 else 16), dp(24)) }
        scroll.addView(col)
        row.addView(scroll, lp(if (medium) dp(520) else -1, -1))
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(iconButton(R.drawable.ic_back, "Back", 44, C.panel2) { home() })
        head.addView(text("Colours", 26f, C.text, 800).apply { setPadding(dp(12), 0, 0, 0) })
        col.addView(head)
        col.addView(text("Choose how YepPlayer looks. Changes apply straight away.", 14f, C.muted, 400, 2).apply { setPadding(0, dp(8), 0, 0) })
        fun section(label: String) = col.addView(text(label, 12f, C.soft, 800).apply { letterSpacing = 0.1f; setPadding(0, dp(22), 0, dp(10)) })
        fun apply(theme: Int = C.themeIndex, accent: Int = C.accentIndex, bg: Int = C.backdropIndex) { C.save(prefs, theme, accent, bg); colours() }
        fun dot(color: Int, size: Int) = View(this).apply { background = shape(color, size / 2, C.border); layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { rightMargin = dp(6) } }

        section("THEME")
        val grid = GridLayoutCompat(if (medium) 3 else 2)
        C.presets.forEachIndexed { i, t ->
            val on = C.themeIndex == i && C.accentIndex < 0
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(12), dp(12))
                background = focusable(C.panel, 16, C.border)
            }
            if (on) tile.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape(C.panel2, 16, C.text, 2))
                addState(intArrayOf(), shape(C.panel, 16, t.accent, 2))
            }
            val sw = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            sw.addView(dot(t.accent, 22)); sw.addView(dot(C.panel2, 22)); sw.addView(dot(t.highlight, 22))
            tile.addView(sw); tile.addView(View(this), lp(1, 0, 1f))
            tile.addView(text(t.name, 14f, C.text, 700))
            clickable(tile) { apply(theme = i, accent = -1) }
            grid.add(tile, dp(88))
        }
        col.addView(grid.view)

        section("OR PICK YOUR OWN MAIN COLOUR")
        val accRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        C.accents.forEachIndexed { i, a ->
            val on = C.accentIndex == i
            val b = FrameLayout(this).apply {
                contentDescription = a.name
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), shape(a.color, 24, C.text, 3))
                    addState(intArrayOf(), shape(a.color, 24, if (on) C.text else null, 3))
                }
            }
            clickable(b) { apply(accent = i) }
            accRow.addView(b, lp(dp(48), dp(48), r = 12))
        }
        col.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(accRow) })

        section("BACKGROUND")
        val bgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        C.backdrops.forEachIndexed { i, b ->
            val on = C.backdropIndex == i
            val pill = LinearLayout(this).apply {
                gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0)
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), shape(b.panel, 22, C.text, 2))
                    addState(intArrayOf(), shape(b.panel, 22, if (on) C.accent else b.border, if (on) 2 else 1))
                }
                addView(text(b.name, 14f, C.text, 600))
            }
            clickable(pill) { apply(bg = i) }
            bgRow.addView(pill, lp(-2, dp(46), r = 12))
        }
        col.addView(bgRow)
        col.addView(pill("Reset to YepPlayer colours") { apply(0, -1, 0) }, lp(-2, dp(44), t = 26))

        if (medium) {
            val pv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(28), dp(24)) }
            pv.addView(text("PREVIEW", 12f, C.soft, 800).apply { letterSpacing = 0.1f })
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = shape(C.bg, 20, C.border); setPadding(dp(20), dp(20), dp(20), dp(20)) }
            card.addView(text(SpannableStringBuilder("YepPlayer").apply { setSpan(ForegroundColorSpan(C.accent), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }, 24f, C.text, 800))
            val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun tile(title: String, sub: String, primary: Boolean) = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM; setPadding(dp(16), dp(14), dp(14), dp(14))
                background = shape(if (primary) C.accent else C.panel, 18, if (primary) null else C.border)
                addView(text(title, 22f, if (primary) C.onAccent else C.text, 800))
                addView(text(sub, 13f, if (primary) C.onAccent else C.muted, 600))
            }
            tiles.addView(tile("Live TV", "Channels & groups", true), lp(0, dp(130), 1.3f, r = 6))
            tiles.addView(tile("Movies", "Your film library", false), lp(0, dp(130), 1f, l = 6))
            card.addView(tiles, lp(-1, -2, t = 14))
            val ch = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = shape(C.panel2, 12, C.accent, 2); setPadding(dp(12), 0, dp(12), 0) }
            ch.addView(View(this).apply { background = shape(C.panel, 9) }, lp(dp(38), dp(38)))
            val chCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), 0) }
            chCol.addView(text("Sample Sport 1", 14f, C.text, 600))
            val track = FrameLayout(this).apply { background = shape(C.border, 2) }
            track.addView(View(this).apply { background = shape(C.highlight, 2) }, FrameLayout.LayoutParams(dp(120), -1))
            chCol.addView(track, lp(-1, dp(3), t = 6))
            ch.addView(chCol, lp(0, -2, 1f))
            ch.addView(text("NOW", 11f, C.highlight, 800))
            card.addView(ch, lp(-1, dp(58), t = 14))
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            btns.addView(pill("Watch", true, R.drawable.ic_play) {}); btns.addView(pill("Catch-up") {}, lp(-2, dp(44), l = 10))
            card.addView(btns, lp(-2, -2, t = 14))
            pv.addView(card, lp(-1, -2, t = 12))
            row.addView(pv, lp(0, -1, 1f))
        }
    }

    // ---------------------------------------------------------------- sports

    private fun mySports(): Set<String> = prefs.getStringSet("my_sports", emptySet()) ?: emptySet()

    private fun sports(selectedSport: String = "All", force: Boolean = false) {
        val p = profile ?: run { configure(); return }
        if (p.type != "xtream") { toast("Sports needs an Xtream account with a TV guide"); return }
        val content = shell("sports")
        back = { home() }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (medium) 28 else 14), dp(20), dp(if (medium) 28 else 14), 0) }
        content.addView(page, lp(-1, -1))
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(iconButton(R.drawable.ic_back, "Back", 44, C.panel2) { home() })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        titles.addView(text("Sports", 26f, C.text, 800))
        if (medium) titles.addView(text("Live and upcoming sport on your channels, from the TV guide", 13f, C.muted).apply { setPadding(0, dp(4), 0, 0) })
        head.addView(titles, lp(0, -2, 1f))
        head.addView(pill("My sports") {
            val all = Sports.names.toTypedArray(); val mine = mySports().toMutableSet()
            AlertDialog.Builder(this).setTitle("My sports").setMultiChoiceItems(all, BooleanArray(all.size) { all[it] in mine }) { _, w, on -> if (on) mine.add(all[w]) else mine.remove(all[w]) }
                .setPositiveButton("Save") { _, _ -> prefs.edit().putStringSet("my_sports", mine).apply(); sports(selectedSport) }
                .setNegativeButton("Cancel", null).show()
        })
        head.addView(iconButton(R.drawable.ic_replay, "Refresh") { sports(selectedSport, force = true) }, lp(dp(44), dp(44), l = 10))
        page.addView(head)

        val mine = mySports()
        val order = listOf("All") + (if (mine.isNotEmpty()) listOf("My sports") else emptyList()) + Sports.names.sortedBy { if (it in mine) 0 else 1 }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        order.forEach { s ->
            val on = s == selectedSport
            val chip = LinearLayout(this).apply {
                gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0)
                background = if (on) focusable(C.accent, 21, null) else focusable(C.panel, 21, C.border)
                addView(text(s, 14f, if (on) C.onAccent else C.text, 700))
            }
            clickable(chip) { sports(s) }
            chips.addView(chip, lp(-2, dp(42), r = 10))
        }
        page.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, lp(-1, -2, t = 16, b = 12))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        body.addView(ProgressBar(this).apply { isIndeterminate = true; indeterminateTintList = ColorStateList.valueOf(C.accent) }, lp(dp(44), dp(44), t = 40))
        body.addView(text("Searching the TV guide for sport…", 14f, C.muted).apply { setPadding(0, dp(12), 0, 0) })
        page.addView(body, lp(-1, 0, 1f))

        pool.execute {
            try {
                val channels = cache["live"] ?: Source.load(p, "live").also { l -> runOnUiThread { cache["live"] = l } }
                val events = Sports.load(p, channels, force)
                runOnUiThread { if (body.isAttachedToWindow) showSports(body, events, selectedSport, mine) }
            } catch (e: Exception) {
                runOnUiThread {
                    body.removeAllViews()
                    body.addView(text(e.message ?: "TV guide unavailable", 14f, C.muted, 400, 3).apply { gravity = Gravity.CENTER; setPadding(0, dp(40), 0, dp(14)) })
                    body.addView(pill("Try again", true) { sports(selectedSport, true) })
                }
            }
        }
    }

    private fun showSports(body: LinearLayout, all: List<SportEvent>, selected: String, mine: Set<String>) {
        body.removeAllViews(); body.gravity = Gravity.NO_GRAVITY
        val now = System.currentTimeMillis() / 1000
        val events = all.filter { it.stop > now && when (selected) { "All" -> true; "My sports" -> it.sport in mine; else -> it.sport == selected } }
        val live = events.filter { it.isLive(now) }.take(80)
        val next = events.filter { it.start > now }.take(80)
        val liveChannels = live.map { it.channel }.distinctBy { it.id }
        fun liveCard(e: SportEvent): View {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = focusable(C.panel, 14, C.border) }
            val logo = FrameLayout(this).apply { background = shape(C.panel2, 10) }
            logo.addView(text(initialsOf(e.channel.name), 11f, C.muted, 800).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(dp(4), dp(4), dp(4), dp(4)); tag = e.channel.logoUrl }
            logo.addView(img, FrameLayout.LayoutParams(-1, -1)); if (e.channel.logoUrl.isNotBlank()) loadLogo(e.channel.logoUrl, img)
            r.addView(logo, lp(dp(46), dp(46)))
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(10), 0) }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            top.addView(text(e.sport.uppercase(), 11f, C.accent, 800).apply { letterSpacing = 0.06f })
            top.addView(text(e.channel.name, 12f, C.muted).apply { setPadding(dp(8), 0, 0, 0) })
            c.addView(top); c.addView(text(e.title, 15f, C.text, 700), lp(-1, -2, t = 4))
            val track = FrameLayout(this).apply { background = shape(C.border, 2) }
            val frac = ((now - e.start).toFloat() / (e.stop - e.start)).coerceIn(0f, 1f)
            val bar = View(this).apply { background = shape(C.highlight, 2) }
            track.addView(bar, FrameLayout.LayoutParams(0, -1)); track.post { bar.layoutParams = FrameLayout.LayoutParams((track.width * frac).toInt(), -1) }
            c.addView(track, lp(-1, dp(3), t = 6))
            r.addView(c, lp(0, -2, 1f))
            r.addView(pill("Watch", true) { withPin(e.channel) { playLive(e.channel, liveChannels) } })
            clickable(r) { withPin(e.channel) { playLive(e.channel, liveChannels) } }
            return r
        }
        fun nextRow(e: SportEvent): View {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = focusable(Color.TRANSPARENT, 12, null) }
            val day = if (dayFmt.format(Date(e.start * 1000)) == dayFmt.format(Date())) "" else dayFmt.format(Date(e.start * 1000)).substringBefore(' ') + " "
            r.addView(text(day + timeFmt.format(Date(e.start * 1000)), 15f, C.text, 700), lp(dp(if (day.isEmpty()) 56 else 90), -2))
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, 0, 0) }
            c.addView(text(e.title, 14f, C.text, 600)); c.addView(text("${e.sport} · ${e.channel.name}", 12f, C.muted).apply { setPadding(0, dp(3), 0, 0) })
            r.addView(c, lp(0, -2, 1f))
            clickable(r) {
                AlertDialog.Builder(this).setTitle(e.title)
                    .setMessage("${e.sport} · ${e.channel.name}\n${dayFmt.format(Date(e.start * 1000))}  ${timeFmt.format(Date(e.start * 1000))}–${timeFmt.format(Date(e.stop * 1000))}")
                    .setPositiveButton("Watch channel") { _, _ -> withPin(e.channel) { playLive(e.channel, listOf(e.channel)) } }
                    .setNegativeButton("Close", null).show()
            }
            return r
        }
        fun header(label: String, liveBadge: Boolean, count: String) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(10))
            if (liveBadge) addView(badge(label, C.red)) else addView(text(label, 13f, C.soft, 800).apply { letterSpacing = 0.08f })
            addView(text(count, 13f, C.muted).apply { setPadding(dp(10), 0, 0, 0) })
        }
        val liveCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        liveCol.addView(header("LIVE NOW", true, if (live.isEmpty()) "Nothing live right now" else "${live.size} events"))
        live.forEach { liveCol.addView(liveCard(it), lp(-1, -2, b = 8)) }
        val nextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nextCol.addView(header("COMING UP", false, if (next.isEmpty()) "Nothing found in the guide" else ""))
        next.forEach { nextCol.addView(nextRow(it)); nextCol.addView(View(this).apply { setBackgroundColor(C.line) }, lp(-1, 1)) }
        if (all.isEmpty()) liveCol.addView(text("No sport found. Your provider's TV guide may not list these channels.", 13f, C.muted, 400, 3))
        if (medium) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(ScrollView(this).apply { isFocusable = false; addView(liveCol) }, lp(0, -1, 1.15f, r = 12))
            row.addView(ScrollView(this).apply { isFocusable = false; addView(nextCol) }, lp(0, -1, 1f, l = 12))
            body.addView(row, lp(-1, -1))
        } else {
            val one = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(liveCol); addView(nextCol, lp(-1, -2, t = 16)) }
            body.addView(ScrollView(this).apply { isFocusable = false; addView(one) }, lp(-1, -1))
        }
        val firstCard = (1 until liveCol.childCount).map { liveCol.getChildAt(it) }.firstOrNull { it.isFocusable }
            ?: (1 until nextCol.childCount).map { nextCol.getChildAt(it) }.firstOrNull { it.isFocusable }
        firstCard?.post { firstCard.requestFocus() }
    }

    private fun networkSafety() {
        val on = prefs.getBoolean("allow_local", false)
        AlertDialog.Builder(this).setTitle("Network safety")
            .setMessage("YepPlayer only connects out to your IPTV provider. It opens no ports and accepts no connections from other devices.\n\n" +
                "For extra safety, playlists, logos and streams that point to devices on your home network (router, computers, cameras) are blocked.\n\n" +
                "Home network servers are currently " + (if (on) "ALLOWED." else "BLOCKED (recommended).") +
                "\n\nOnly allow them if your IPTV server really runs at home.")
            .setPositiveButton(if (on) "Block again" else "Allow home servers") { _, _ ->
                prefs.edit().putBoolean("allow_local", !on).apply(); NetGuard.load(prefs)
                toast(if (on) "Home network blocked" else "Home network servers allowed")
            }
            .setNegativeButton("Close", null).show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) { if (drawerOverlay != null) closeDrawer() else settings(); return true }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_MUTE && onMuteKey != null) { onMuteKey?.invoke(); return true }
        return super.onKeyDown(keyCode, event)
    }

    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    override fun onDestroy() { stopPreview(); clockTick?.let { main.removeCallbacks(it) }; heroTick?.let { main.removeCallbacks(it) }; pool.shutdownNow(); epgPool.shutdownNow(); super.onDestroy() }
}
