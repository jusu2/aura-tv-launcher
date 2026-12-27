package com.gathin.tvhome.wallpaper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import com.gathin.tvhome.Config
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.R
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.LauncherPrefs
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Random

/** Coordinates wallpaper sources (Bing 4K, AIDL Plugins, Local folder, Online Feed, Carousel) and rejects stale requests. */
class UniversalWallpaperEngine internal constructor(context: Context, private val config: Config) {
    interface WallpaperListener {
        fun onPlayVideo(uriOrPath: String, title: String?)
        fun onPlayImage(file: File, title: String?)
        fun onClearWallpaper()
    }

    private val context = context.applicationContext
    private val prefs = LauncherPrefs.settings(this.context)
    private val bingManager = BingWallpaperManager(this.context)
    private val pluginManager = PluginWallpaperManager(this.context)
    private val random = Random()
    private val localLoader = LatestTaskExecutor.on(AppExecutors.wallpaper())
    private val mainHandler = AppExecutors.main()
    private val requests = WallpaperRequests()
    private var listener: WallpaperListener? = null
    @Volatile private var closed = false
    private var lastMood: String? = null
    @Volatile private var lastPluginUri: String? = null
    @Volatile private var prefetchedPluginItem: PluginWallpaperManager.WallpaperItem? = null

    init {
        prewarmSourceMetadata()
    }

    constructor(context: Context) : this(context, Config.cached(context) ?: Config.fastForColdStart(context))

    fun setListener(listener: WallpaperListener?) { this.listener = listener }
    fun getCurrentSource(): String = readSource(prefs, config)
    fun getRotationIntervalMinutes(): Int = readRotationIntervalMinutes(prefs, config)
    fun setRotationIntervalMinutes(minutes: Int) = writeRotationIntervalMinutes(prefs, minutes)
    fun setSource(source: String) = writeSource(prefs, source)

    fun onTick() {
        val src = getCurrentSource()
        if (src == SOURCE_LOCAL && config.wallpaperMoods.isNotEmpty()) {
            val mood = currentMood()
            if (lastMood != null && lastMood != mood) { rotateNext(); return }
        }
        val mins = getRotationIntervalMinutes()
        if (src != SOURCE_NONE && mins > 0 && WallpaperRotation.due(prefs.getLong(KEY_LAST_ROTATE_TIME, 0L), System.currentTimeMillis(), mins * 60_000L)) {
            rotateNext()
        }
    }

    fun rotateNext() {
        val l = listener
        if (closed || l == null) return
        val source = getCurrentSource()
        val req = requests.next()
        prefs.edit().putLong(KEY_LAST_ROTATE_TIME, System.currentTimeMillis()).apply()
        when (source) {
            SOURCE_NONE -> l.onClearWallpaper()
            SOURCE_BING_4K -> rotateBing(req, source) { rotateLocal(req, source) { l.onClearWallpaper() } }
            SOURCE_PLUGIN -> rotatePlugin(req, source) { rotateBing(req, source) { l.onClearWallpaper() } }
            SOURCE_LOCAL -> rotateLocal(req, source) { l.onClearWallpaper() }
            SOURCE_CUSTOM_URL -> rotateCustomUrl(req, source)
            SOURCE_CAROUSEL -> {
                val startIdx = if (!carouselSessionStarted) { carouselSessionStarted = true; 0 }
                else WallpaperCarousel.normalizeIndex(prefs.getInt(KEY_CAROUSEL_INDEX, 0))
                prefs.edit().putInt(KEY_CAROUSEL_INDEX, WallpaperCarousel.nextCursor(startIdx)).apply()
                rotateCarouselAttempt(req, source, startIdx, 0)
            }
            else -> l.onClearWallpaper()
        }
    }

    fun fallbackFromVideoError() {
        val l = listener
        if (closed || l == null) return
        val source = getCurrentSource(); val req = requests.next()
        if (source == SOURCE_CAROUSEL) {
            val nextIdx = WallpaperCarousel.normalizeIndex(prefs.getInt(KEY_CAROUSEL_INDEX, 0))
            prefs.edit().putInt(KEY_CAROUSEL_INDEX, WallpaperCarousel.nextCursor(nextIdx)).apply()
            rotateCarouselAttempt(req, source, nextIdx, 0)
        } else {
            rotateBing(req, source) { rotateLocal(req, source) { l.onClearWallpaper() } }
        }
    }

    private fun rotateCarouselAttempt(req: Int, outerSource: String, startIdx: Int, attempt: Int) {
        if (!current(req, outerSource)) return
        val slot = WallpaperCarousel.candidateAt(startIdx, attempt) ?: run { listener?.onClearWallpaper(); return }
        val next = { rotateCarouselAttempt(req, outerSource, startIdx, attempt + 1) }
        when (slot) {
            SOURCE_BING_4K -> rotateBing(req, outerSource, next)
            SOURCE_PLUGIN -> rotatePlugin(req, outerSource, next)
            SOURCE_LOCAL -> rotateLocal(req, outerSource, next)
            else -> next()
        }
    }

    fun close() {
        closed = true; requests.close(); listener = null
        bingManager.close(); pluginManager.close(); localLoader.shutdownNow()
    }

    private fun current(req: Int, source: String) = listener != null && requests.accepts(req, source, getCurrentSource())

    private fun rotateBing(req: Int, source: String, onUnavailable: (() -> Unit)?) {
        bingManager.getNextWallpaper(object : BingWallpaperManager.BingCallback {
            override fun onReady(file: File?, title: String?) {
                if (!current(req, source)) return
                if (file != null) listener?.onPlayImage(file, title) else onUnavailable?.invoke()
            }
            override fun onError(e: Exception?) {
                Log.w(TAG, "Bing wallpaper unavailable", e)
                if (current(req, source)) onUnavailable?.invoke()
            }
        })
    }

    private fun prewarmSourceMetadata() {
        val src = getCurrentSource()
        if (src == SOURCE_PLUGIN || src == SOURCE_CAROUSEL) {
            val comp = ComponentName.unflattenFromString(prefs.getString(KEY_PLUGIN_COMPONENT, "") ?: "")
            pluginManager.fetchWallpapers(comp, null)
        }
    }

    private fun pickDistinctPluginItem(
        items: List<PluginWallpaperManager.WallpaperItem>,
        avoidUri: String?
    ): PluginWallpaperManager.WallpaperItem? {
        if (items.isEmpty()) return null
        if (items.size == 1) return items[0]
        val candidates = items.filter { it.uri.isNotEmpty() && it.uri != avoidUri }
        val pool = candidates.ifEmpty { items }
        return pool[random.nextInt(pool.size)]
    }

    private fun rotatePlugin(req: Int, source: String, onUnavailable: (() -> Unit)?) {
        val fallback = onUnavailable ?: { rotateBing(req, source) { listener?.onClearWallpaper() } }
        val comp = ComponentName.unflattenFromString(prefs.getString(KEY_PLUGIN_COMPONENT, "") ?: "")
        pluginManager.fetchWallpapers(comp, object : PluginWallpaperManager.Callback {
            override fun onWallpapersReceived(items: List<PluginWallpaperManager.WallpaperItem>) {
                if (!current(req, source)) return
                val readyPrefetch = prefetchedPluginItem?.takeIf { p ->
                    p.uri.isNotEmpty() && p.uri != lastPluginUri && items.any { it.uri == p.uri }
                }
                prefetchedPluginItem = null
                val item = readyPrefetch ?: pickDistinctPluginItem(items, lastPluginUri) ?: run { fallback(); return }
                if (item.uri.isEmpty()) { fallback(); return }
                lastPluginUri = item.uri

                if (items.size > 1) {
                    val nextCandidate = pickDistinctPluginItem(items, item.uri)
                    if (nextCandidate != null) {
                        val nextIsVideo = nextCandidate.type == 4 || nextCandidate.type == 1 || MediaUrl.isVideo(nextCandidate.uri)
                        if (!nextIsVideo && (nextCandidate.uri.startsWith("https://") || nextCandidate.uri.startsWith("http://"))) {
                            prefetchedPluginItem = nextCandidate
                            UniversalWallpaperFeedEngine.prefetchImageAsync(context, nextCandidate.uri, "custom_wallpaper")
                        }
                    }
                }

                val video = item.type == 4 || item.type == 1 || MediaUrl.isVideo(item.uri)
                when {
                    video -> {
                        val cached = LocalVideoWallpaperManager.findCached(context, item.uri)
                        listener?.onPlayVideo(cached?.absolutePath ?: item.uri, item.title)
                    }
                    item.uri.startsWith("http://") || item.uri.startsWith("https://") ->
                        fetch(req, source, item.uri, item.title, fallback)
                    item.uri.startsWith("content://") ->
                        UniversalWallpaperFeedEngine.fetchContent(context, item.uri, object : UniversalWallpaperFeedEngine.FetchCallback {
                            override fun onSuccess(f: File, t: String) { if (current(req, source)) listener?.onPlayImage(f, item.title) }
                            override fun onStreamUrlAvailable(u: String, t: String, v: Boolean) = Unit
                            override fun onError(e: Exception) { Log.w(TAG, "Plugin image unavailable", e); if (current(req, source)) fallback() }
                        })
                    else -> {
                        val path = if (item.uri.startsWith("file://")) Uri.parse(item.uri).path else item.uri
                        val f = path?.let(::File)?.takeIf { it.isFile }
                        if (f != null) listener?.onPlayImage(f, item.title) else fallback()
                    }
                }
            }
            override fun onError(e: Exception) { Log.w(TAG, "Wallpaper plugin unavailable", e); if (current(req, source)) fallback() }
        })
    }

    private fun rotateLocal(req: Int, source: String, onUnavailable: (() -> Unit)?) {
        val mood = if (config.wallpaperMoods.isEmpty()) null else currentMood()
        lastMood = mood
        localLoader.executeLatest {
            if (closed) return@executeLatest
            val pinned = prefs.getString(Config.WALLPAPER_CHOICE_KEY, null)
            val files = if (pinned != null) {
                ArrayList(WallpaperRotation.chosen(WallpaperRotation.allAvailable(context, null), config.wallpaper, pinned).orEmpty())
            } else {
                ArrayList(config.wallpapers).apply {
                    if (prefs.contains(KEY_WALLPAPER_SOURCE) || isEmpty()) {
                        for (f in WallpaperRotation.allAvailable(context, null)) if (f !in this) add(f)
                    }
                }
            }
            val pool = if (mood != null) WallpaperMood.select(files, config.wallpaperMoods, mood) else files
            val prev = LauncherPrefs.wallpaperRotation(context).getString(WallpaperPrefs.KEY_IMAGE, "").orEmpty()
            val selected = WallpaperRotation.pick(pool, File(prev).name, config.wallpaperOrder, random)
            val title = selected?.let { sel ->
                if (LocalVideoWallpaperManager.isManagedVideo(sel)) sel.setLastModified(System.currentTimeMillis())
                if (config.wallpaperCaptions) {
                    WallpaperCaptions.read(sel.parentFile)[sel.name]
                        ?: if (LocalVideoWallpaperManager.isManagedVideo(sel)) LocalVideoWallpaperManager.titleFor(context, sel) else null
                } else null
            }
            mainHandler.post {
                if (!current(req, source)) return@post
                when {
                    selected == null -> if (onUnavailable != null) onUnavailable() else listener?.onClearWallpaper()
                    MediaUrl.isVideoFile(selected) -> listener?.onPlayVideo(selected.absolutePath, title)
                    else -> listener?.onPlayImage(selected, title)
                }
            }
        }
    }

    private fun currentMood(): String {
        val now = LocalDateTime.now()
        val sun = WallpaperMood.sun(now.toLocalDate(), context.getString(R.string.latitude), context.getString(R.string.longitude), ZoneId.systemDefault())
        return WallpaperMood.timeOfDay(now.hour * 60 + now.minute, sun[0], sun[1])
    }

    private fun rotateCustomUrl(req: Int, source: String) {
        val url = prefs.getString(Config.KEY_CUSTOM_WALLPAPER_FEED_URL, "").orEmpty()
        val fb = { rotateBing(req, source) { listener?.onClearWallpaper() } }
        if (url.isEmpty()) fb() else fetch(req, source, url, null, fb)
    }

    private fun fetch(req: Int, source: String, url: String, suppliedTitle: String?, onUnavailable: (() -> Unit)?) {
        val fb = onUnavailable ?: { rotateBing(req, source) { listener?.onClearWallpaper() } }
        UniversalWallpaperFeedEngine.fetch(context, url, object : UniversalWallpaperFeedEngine.FetchCallback {
            override fun onSuccess(file: File, title: String) { if (current(req, source)) listener?.onPlayImage(file, suppliedTitle ?: title) }
            override fun onStreamUrlAvailable(stream: String, title: String, video: Boolean) {
                if (!current(req, source)) return
                if (video) listener?.onPlayVideo(stream, suppliedTitle ?: title) else fb()
            }
            override fun onError(e: Exception) { Log.w(TAG, "Wallpaper feed unavailable", e); if (current(req, source)) fb() }
        })
    }

    companion object {
        private const val TAG = "WallpaperEngine"
        const val PREF_SETTINGS = Config.SETTINGS_NAME
        const val KEY_WALLPAPER_SOURCE = "wallpaper_source_mode"
        const val KEY_ROTATION_INTERVAL = "wallpaper_rotation_interval_min"
        const val KEY_PLUGIN_COMPONENT = "wallpaper_plugin_component"
        const val KEY_LAST_ROTATE_TIME = "wallpaper_last_rotate_ms"
        const val ACTION_WALLPAPER_ROTATED = "com.gathin.tvhome.action.WALLPAPER_ROTATED"
        const val SOURCE_BING_4K = "bing_4k"
        const val SOURCE_PLUGIN = "plugin"
        const val SOURCE_LOCAL = "local"
        const val SOURCE_CUSTOM_URL = "custom_url"
        const val SOURCE_CAROUSEL = "carousel"
        const val SOURCE_NONE = "none"
        private const val KEY_CAROUSEL_INDEX = "wallpaper_carousel_index"
        const val DEFAULT_INTERVAL_MIN = 30
        private var carouselSessionStarted = false

        internal fun readSource(prefs: SharedPreferences, config: Config): String =
            prefs.getString(KEY_WALLPAPER_SOURCE, config.wallpaperSource) ?: config.wallpaperSource

        fun writeSource(prefs: SharedPreferences, source: String) {
            prefs.edit().putString(KEY_WALLPAPER_SOURCE, source).apply {
                if (source == SOURCE_CAROUSEL) { carouselSessionStarted = false; putInt(KEY_CAROUSEL_INDEX, 0) }
            }.apply()
        }

        internal fun readRotationIntervalMinutes(prefs: SharedPreferences, config: Config): Int =
            prefs.getInt(KEY_ROTATION_INTERVAL, if (config.wallpaperRotationMinutes > 0) config.wallpaperRotationMinutes else DEFAULT_INTERVAL_MIN)

        fun writeRotationIntervalMinutes(prefs: SharedPreferences, minutes: Int) =
            prefs.edit().putInt(KEY_ROTATION_INTERVAL, minutes).apply()

        fun broadcastRotateNext(context: Context) {
            context.sendBroadcast(Intent(ACTION_WALLPAPER_ROTATED).setPackage(context.packageName))
        }
    }
}
