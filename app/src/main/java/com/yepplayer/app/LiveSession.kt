package com.yepplayer.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** One named channel group kept in memory for zero-rebuffer hand-off and in-player group switching. */
data class ChannelGroup(val name: String, val channels: List<MediaItem>)

/**
 * Shared live-TV session between [MainActivity] (previews) and [PlayerActivity] (full screen).
 * Keeps the active [ExoPlayer] alive across the preview <-> full-screen transition so the stream
 * never has to stop and re-buffer, and shares channel groups, logos, EPG now-playing cache and
 * previous-channel recall without hitting Android's 1 MB Intent limit.
 */
@OptIn(UnstableApi::class)
object LiveSession {
    private val main = Handler(Looper.getMainLooper())
    private val logoPool = Executors.newFixedThreadPool(4)

    val logoCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    val failedLogos = HashSet<String>()
    val nowCache = HashMap<String, EpgEntry?>()
    val epgCache = HashMap<String, List<EpgEntry>>()

    var player: ExoPlayer? = null
        private set
    /** The original channel URL requested (e.g. .m3u8 before any .ts fallback). */
    var originalUrl: String = ""
        private set
    /** The actual stream URL currently loaded into [player] (may be .ts after fallback). */
    var activeUrl: String = ""
        private set
    var triedFallback: Boolean = false

    private var handoffPending: Boolean = false
    private val handoffTimeout = Runnable {
        if (handoffPending) {
            handoffPending = false
            releaseNow()
        }
    }

    /** Full list of visible live groups for the in-player channel/group overlay. */
    var groups: List<ChannelGroup> = emptyList()
    var activeGroupName: String = ""
    /** Whether MainActivity currently has a live preview screen waiting to reclaim the player on Back. */
    var previewWaiting: Boolean = false

    /** Channel recall (A <-> B) across zaps and groups. */
    var currentItem: MediaItem? = null
        private set
    var previousItem: MediaItem? = null
        private set

    fun buildPlayer(context: Context): ExoPlayer {
        val app = context.applicationContext
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(Source.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(20000)
        // MPEG-TS streams: look for CEA-608/708 closed captions as well as DVB subtitles.
        val captions = listOf(
            Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA608).setAccessibilityChannel(1).build(),
            Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_CEA708).setAccessibilityChannel(1).build()
        )
        val extractors = DefaultExtractorsFactory().setTsSubtitleFormats(captions)
        val sources = DefaultMediaSourceFactory(Source.guarded(DefaultDataSource.Factory(app, http)), extractors)
        return ExoPlayer.Builder(app).setMediaSourceFactory(sources).build()
    }

    /** Returns the existing shared player (clearing any pending hand-off) or creates a new one. */
    fun claimPlayer(context: Context): ExoPlayer {
        handoffPending = false
        main.removeCallbacks(handoffTimeout)
        return player ?: buildPlayer(context).also { player = it }
    }

    /** Marks the shared player for seamless hand-off to the other activity (with a safety release timeout). */
    fun prepareHandoff() {
        if (player == null) return
        handoffPending = true
        main.removeCallbacks(handoffTimeout)
        main.postDelayed(handoffTimeout, 4500L)
    }

    /** Releases the player unless a hand-off to the other activity is in flight. */
    fun releaseIfNotHandedOff() {
        if (!handoffPending) releaseNow()
    }

    /** Releases the player if a hand-off was scheduled for a preview screen that is no longer active. */
    fun releaseIfUnclaimed() {
        if (handoffPending) {
            handoffPending = false
            main.removeCallbacks(handoffTimeout)
            releaseNow()
        }
    }

    fun releaseNow() {
        handoffPending = false
        main.removeCallbacks(handoffTimeout)
        player?.release()
        player = null
        originalUrl = ""
        activeUrl = ""
        triedFallback = false
    }

    fun isSameStream(url: String): Boolean =
        player != null && url.isNotEmpty() && (originalUrl == url || activeUrl == url)

    fun tune(context: Context, url: String, fallback: Boolean = false, muted: Boolean = false): ExoPlayer {
        val pl = claimPlayer(context)
        if (!fallback) {
            originalUrl = url
            triedFallback = false
        } else {
            triedFallback = true
        }
        activeUrl = url
        pl.volume = if (muted) 0f else 1f
        pl.setMediaItem(ExoItem.fromUri(url))
        pl.prepare()
        pl.playWhenReady = true
        return pl
    }

    /** Records a newly tuned live channel so the Previous Channel (Recall) button flips A <-> B. */
    fun recordTuned(item: MediaItem) {
        val cur = currentItem
        if (cur != null && !sameItem(cur, item)) previousItem = cur
        currentItem = item
    }

    /** Concise quality badge (e.g. "4K", "1080p · 50fps", "720p", "SD") from ExoPlayer's current video format. */
    fun qualityLabel(pl: ExoPlayer?): String {
        pl ?: return ""
        val vf = pl.videoFormat
        val vs = pl.videoSize
        val h = maxOf(vf?.height ?: 0, vs.height)
        val w = maxOf(vf?.width ?: 0, vs.width)
        if (h <= 0 && w <= 0) return ""
        val res = when {
            h >= 2000 || w >= 3600 -> "4K"
            h >= 1000 || w >= 1800 -> "FHD"
            h >= 680 || w >= 1200 -> "HD"
            else -> "SD"
        }
        val fps = vf?.frameRate ?: Format.NO_VALUE.toFloat()
        return if (fps >= 47f) "$res · ${fps.toInt()}fps" else res
    }

    // ---------------------------------------------------------------- shared helpers

    fun sameItem(a: MediaItem, b: MediaItem) = a.kind == b.kind && a.id == b.id

    fun isRestricted(item: MediaItem) =
        Regex("adult|xxx|18\\+|porn", RegexOption.IGNORE_CASE).containsMatchIn(item.category + " " + item.name)

    fun initialsOf(name: String) = displayName(name)
        .split(' ', '-', '|', ':')
        .filter { t -> t.any { it.isLetterOrDigit() } }
        .take(2)
        .joinToString("") { it.take(if (it.length <= 3) 3 else 1) }
        .uppercase()
        .take(4)

    fun loadLogo(context: Context, url: String, target: ImageView, sizeDp: Int = 96) {
        if (url.isBlank()) return
        logoCache.get(url)?.let { target.setImageBitmap(it); return }
        if (synchronized(failedLogos) { url in failedLogos }) return
        val want = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(32)
        logoPool.execute {
            if (target.tag != url) return@execute
            try {
                val bytes = Source.fetch(url, 5000, 8000)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= want && bounds.outHeight / (sample * 2) >= want) sample *= 2
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                if (bitmap != null) {
                    logoCache.put(url, bitmap)
                    main.post { if (target.tag == url) target.setImageBitmap(bitmap) }
                } else synchronized(failedLogos) { failedLogos.add(url) }
            } catch (_: Exception) {
                synchronized(failedLogos) { failedLogos.add(url) }
            }
        }
    }

    // ---------------------------------------------------------------- shared favourites & recent

    fun itemJson(i: MediaItem): JSONObject = JSONObject()
        .put("id", i.id).put("name", i.name).put("url", i.url).put("category", i.category)
        .put("kind", i.kind).put("epgId", i.epgId).put("catchup", i.catchup)
        .put("seriesId", i.seriesId).put("logoUrl", i.logoUrl)
        .put("archiveDays", i.archiveDays).put("rating", i.rating).put("num", i.num)

    fun jsonItem(o: JSONObject) = MediaItem(
        o.optString("id"), o.optString("name"), o.optString("url"), o.optString("category"),
        o.optString("kind"), o.optString("epgId"), o.optBoolean("catchup"), o.optString("seriesId"),
        o.optString("logoUrl"), o.optInt("archiveDays"), o.optString("rating"), 0L, o.optInt("num")
    )

    private fun baseOf(prefs: SharedPreferences): String? = Source.readProfile(prefs)?.base

    fun storedList(prefs: SharedPreferences, key: String, base: String? = baseOf(prefs)): List<MediaItem> = try {
        val arr = JSONArray(prefs.getString("$key|$base", "[]"))
        (0 until arr.length()).map { jsonItem(arr.getJSONObject(it)) }
    } catch (_: Exception) { emptyList() }

    fun storeList(prefs: SharedPreferences, key: String, list: List<MediaItem>, base: String? = baseOf(prefs)) {
        val arr = JSONArray(); list.forEach { arr.put(itemJson(it)) }
        prefs.edit().putString("$key|$base", arr.toString()).apply()
    }

    fun favourites(prefs: SharedPreferences, base: String? = baseOf(prefs)): List<MediaItem> =
        storedList(prefs, "fav_items", base)

    fun isFavourite(prefs: SharedPreferences, item: MediaItem, base: String? = baseOf(prefs)): Boolean =
        favourites(prefs, base).any { sameItem(it, item) }

    /** Toggles [item] in favourites and syncs the in-memory Favourites group. Returns true if now favourited. */
    fun toggleFavourite(prefs: SharedPreferences, item: MediaItem, base: String? = baseOf(prefs)): Boolean {
        val list = favourites(prefs, base).toMutableList()
        val added = if (list.removeAll { sameItem(it, item) }) false else { list.add(item); true }
        storeList(prefs, "fav_items", list, base)
        syncFavouritesGroup(list)
        return added
    }

    fun addRecent(prefs: SharedPreferences, item: MediaItem, base: String? = baseOf(prefs)) {
        if (item.kind == "series") return
        val updated = (listOf(item) + storedList(prefs, "recent_items", base).filterNot { sameItem(it, item) }).take(30)
        storeList(prefs, "recent_items", updated, base)
        syncRecentGroup(updated)
    }

    fun syncFavouritesGroup(favs: List<MediaItem>) {
        val liveFavs = favs.filter { it.kind == "live" }
        groups = groups.map { if (it.name == "Favourites") it.copy(channels = liveFavs) else it }
    }

    private fun syncRecentGroup(recents: List<MediaItem>) {
        val liveRec = recents.filter { it.kind == "live" }
        groups = groups.map { if (it.name == "Recently watched") it.copy(channels = liveRec) else it }
    }

    /** Clears memory caches on profile switch or manual refresh. */
    fun clearCaches() {
        nowCache.clear()
        epgCache.clear()
        logoCache.evictAll()
        synchronized(failedLogos) { failedLogos.clear() }
        groups = emptyList()
        activeGroupName = ""
        currentItem = null
        previousItem = null
    }
}
