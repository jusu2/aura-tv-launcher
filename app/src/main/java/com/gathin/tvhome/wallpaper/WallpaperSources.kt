@file:JvmName("WallpaperSources")

package com.gathin.tvhome.wallpaper

import com.gathin.tvhome.AuraLog
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.UrlSafety
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.Random
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Shared safe HTTP text/file helpers eliminating duplicated download pipelines across wallpaper sources. */
internal object WallpaperNet {
    @Throws(Exception::class)
    fun readText(conn: HttpURLConnection, maxChars: Int): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { r ->
            val buf = CharArray(4096)
            var n: Int
            while (r.read(buf).also { n = it } != -1) {
                if (sb.length + n > maxChars) throw IOException("Response too large")
                sb.append(buf, 0, n)
            }
        }
        return sb.toString()
    }

    @Throws(Exception::class)
    fun saveStreamAtomic(input: InputStream, dir: File, fileName: String, minBytes: Long, trimCache: Boolean): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create cache dir $dir")
        val temp = File.createTempFile("wp_", ".tmp", dir)
        val target = File(dir, fileName)
        try {
            input.use { src ->
                FileOutputStream(temp).use { fos ->
                    val size = MediaLimits.copy(src, fos, MediaLimits.MAX_IMAGE_BYTES)
                    fos.flush()
                    if (size <= minBytes) throw IOException("Download truncated ($size bytes)")
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (trimCache) WallpaperCache.trim(dir, target, WallpaperCache.MAX_BYTES)
            return target
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    @Throws(Exception::class)
    fun downloadImageAtomic(url: String, dir: File, fileName: String, minBytes: Long, trimCache: Boolean): File {
        val conn = UrlSafety.openSafeConnection(url, "GET", 8000, 15000, UrlSafety.DEFAULT_MAX_REDIRECTS)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            return saveStreamAtomic(conn.inputStream, dir, fileName, minBytes, trimCache)
        } finally { conn.disconnect() }
    }
}

/** Local wallpaper file discovery, O(1) presence check, and rotation policy. */
internal object WallpaperRotation {
    const val ORDER_SEQUENTIAL = "sequential"
    const val ORDER_SHUFFLE = "shuffle"
    const val CHOICE_NONE = "none"

    fun validOrder(order: String?) = order == ORDER_SEQUENTIAL || order == ORDER_SHUFFLE

    private const val SCAN_CACHE_TTL_MS = 60_000L
    @Volatile private var cachedDirKey: String? = null
    @Volatile private var cachedAtMs = 0L
    @Volatile private var cachedFiles: List<File>? = null

    fun invalidateCache() { cachedFiles = null; cachedAtMs = 0L }

    fun allAvailable(context: Context?, themeDir: File?): List<File> {
        val key = "${themeDir?.absolutePath.orEmpty()}|${context?.getExternalFilesDir(null)?.absolutePath.orEmpty()}"
        val now = android.os.SystemClock.elapsedRealtime()
        val snap = cachedFiles
        if (snap != null && cachedDirKey == key && (now - cachedAtMs) < SCAN_CACHE_TTL_MS) {
            return snap
        }
        val scanned = ArrayList<File>().apply {
            val seen = HashSet<String>(3)
            fun scan(dir: File?) {
                if (dir != null && dir.isDirectory && seen.add(dir.absolutePath)) addAll(images(dir))
            }
            themeDir?.let { scan(File(it, "wallpapers")) }
            context?.getExternalFilesDir(null)?.let { scan(File(it, "wallpapers")) }
            scan(File("/sdcard/Wallpapers"))
        }
        cachedDirKey = key
        cachedAtMs = now
        cachedFiles = scanned
        return scanned
    }

    fun hasAnyMedia(directory: File?): Boolean {
        if (directory == null || !directory.isDirectory) return false
        return try {
            Files.newDirectoryStream(directory.toPath()).use { stream -> stream.any { isAcceptedMedia(it.toFile()) } }
        } catch (_: Exception) { false }
    }

    private fun isAcceptedMedia(entry: File?): Boolean {
        if (entry == null || !entry.isFile) return false
        val name = entry.name.lowercase(Locale.ROOT)
        val len = entry.length()
        if (name.endsWith(".tmp") || len <= 0) return false
        if (MediaUrl.isVideoFile(entry) && len <= 4000L * 1024 * 1024) return true
        return len <= 20 * 1024 * 1024 && MediaUrl.isImageName(name)
    }

    fun images(directory: File?): List<File> =
        directory?.listFiles()?.sortedBy { it.name }?.filter(::isAcceptedMedia)?.take(200) ?: emptyList()

    fun find(images: List<File>, name: String?) =
        if (name == null) null else images.firstOrNull { it.name == name || it.absolutePath == name }

    fun chosen(collection: List<File>, single: File?, choice: String?): List<File>? {
        if (choice == null) return null
        if (choice == CHOICE_NONE) return emptyList()
        val picked = find(collection, choice)
            ?: single?.takeIf { choice == it.name || choice == it.absolutePath }
            ?: File(choice).takeIf { it.isFile }
        return picked?.let { listOf(it) }
    }

    fun pick(images: List<File>, previous: String?, random: Random): File? {
        val candidates = if (images.size > 1) images.filter { it.name != previous } else images
        return if (candidates.isEmpty()) null else candidates[random.nextInt(candidates.size)]
    }

    fun next(images: List<File>, previous: String?): File? {
        if (images.isEmpty()) return null
        val i = images.indexOfFirst { it.name == previous }
        return images[if (i >= 0) (i + 1) % images.size else 0]
    }

    fun pick(images: List<File>, previous: String?, order: String?, random: Random) =
        if (order == ORDER_SEQUENTIAL) next(images, previous) else pick(images, previous, random)

    fun due(previous: Long, now: Long, interval: Long) =
        interval > 0 && (previous == 0L || now < previous || now - previous >= interval)
}

/** Self-refreshing Microsoft Bing 4K UHD Wallpaper Manager with process-wide poll de-duplication. */
class BingWallpaperManager(context: Context) {
    interface BingCallback { fun onReady(currentWallpaper: File?, title: String?); fun onError(e: Exception?) }
    private class PendingWaiter(val owner: BingWallpaperManager, val callback: BingCallback)

    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("bing_wallpaper_state", Context.MODE_PRIVATE)
    private val mainHandler = AppExecutors.main()
    private val closed = AtomicBoolean(false)
    private val cacheReader = LatestTaskExecutor.on(AppExecutors.io())

    fun getCachedWallpapers(): List<File> {
        val now = android.os.SystemClock.elapsedRealtime()
        val snap = cachedBingFiles
        if (snap != null && (now - cachedBingAtMs) < BING_CACHE_TTL_MS) return snap
        val scanned = File(context.getExternalFilesDir(null), "bing_4k")
            .takeIf { it.isDirectory }
            ?.listFiles { _, n -> n.endsWith(".jpg") && !n.contains(".tmp") }
            ?.sortedByDescending { it.name } ?: emptyList()
        cachedBingFiles = scanned
        cachedBingAtMs = now
        return scanned
    }

    fun getNextWallpaper(callback: BingCallback?) {
        if (!closed.get()) cacheReader.executeLatest { readNextWallpaper(callback) }
    }

    private fun readNextWallpaper(callback: BingCallback?) {
        if (closed.get()) return
        val cached = getCachedWallpapers()
        if (cached.isNotEmpty()) {
            val idx = Math.floorMod(prefs.getInt(KEY_CURRENT_INDEX, 0) + 1, cached.size)
            prefs.edit().putInt(KEY_CURRENT_INDEX, idx).apply()
            val selected = cached[idx]
            val title = extractTitle(selected)
            if (callback != null) mainHandler.post { if (!closed.get()) callback.onReady(selected, title) }
        }
        val today = LocalDate.now().toString()
        if (today != prefs.getString(KEY_LAST_DATE, "") || cached.isEmpty()) {
            pollBingApi(if (cached.isEmpty()) callback else null)
        }
    }

    private fun bingMarket(): String {
        val loc = context.resources.configuration.locales[0] ?: return "en-US"
        val lang = loc.language.orEmpty()
        if (lang.isEmpty()) return "en-US"
        val country = loc.country.orEmpty()
        return if (country.isEmpty()) (if (lang == "zh") "zh-CN" else "en-US") else "$lang-$country"
    }

    private fun pollBingApi(callback: BingCallback?) {
        synchronized(GLOBAL_WAITING) {
            if (callback != null && !closed.get()) GLOBAL_WAITING.add(PendingWaiter(this, callback))
            if (!GLOBAL_POLLING.compareAndSet(false, true)) return
        }
        val app = context; val sp = prefs; val apiUrl = BING_API_BASE + bingMarket()
        AppExecutors.network().execute {
            var conn: HttpURLConnection? = null
            try {
                conn = UrlSafety.openSafeConnection(apiUrl, "GET", 8000, 12000, UrlSafety.DEFAULT_MAX_REDIRECTS)
                if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Bing API HTTP ${conn.responseCode}")
                val images = JSONObject(WallpaperNet.readText(conn, 1024 * 1024)).optJSONArray("images")
                if (images == null || images.length() == 0) throw IOException("Empty images array from Bing API")
                val dir = File(app.getExternalFilesDir(null), "bing_4k")
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create Bing cache dir")

                var first: File? = null
                val expected = minOf(images.length(), 8)
                var downloaded = 0
                for (i in 0 until expected) {
                    val img = images.getJSONObject(i)
                    val urlbase = img.optString("urlbase", "")
                    val enddate = img.optString("enddate", "img_$i").takeIf { it.matches(Regex("[0-9]{8}")) } ?: "img_$i"
                    val title = img.optString("title", img.optString("copyright", "Bing 4K"))
                    sp.edit().putString("title_$enddate", title).apply()
                    val uhdUrl = if (urlbase.isNotEmpty()) "https://www.bing.com${urlbase}_UHD.jpg" else "https://www.bing.com${img.optString("url", "")}"
                    val target = File(dir, "bing_$enddate.jpg")
                    if (!target.exists() || target.length() == 0L) {
                        try { WallpaperNet.downloadImageAtomic(uhdUrl, dir, target.name, 1024, false) }
                        catch (_: Exception) {
                            val fb = if (urlbase.isNotEmpty()) "https://www.bing.com${urlbase}_1920x1080.jpg" else uhdUrl
                            runCatching { WallpaperNet.downloadImageAtomic(fb, dir, target.name, 1024, false) }
                        }
                    }
                    if (target.exists() && target.length() > 0L) {
                        invalidateBingCache()
                        downloaded++
                        if (first == null) { first = target; deliverWaiters { it.onReady(target, title) } }
                    }
                }
                dir.listFiles { _, n -> n.endsWith(".jpg") }?.sortedBy { it.name }?.let { list ->
                    for (i in 0 until maxOf(0, list.size - 14)) list[i].delete()
                }
                if (downloaded == expected) sp.edit().putString(KEY_LAST_DATE, LocalDate.now().toString()).apply()
                if (first == null) deliverWaiters { it.onError(IOException("No Bing images could be downloaded")) }
            } catch (e: Exception) {
                Log.w(TAG, "Bing poll error: ${e.message}")
                deliverWaiters { it.onError(e) }
            } finally {
                GLOBAL_POLLING.set(false)
                runCatching { conn?.disconnect() }
            }
        }
    }

    fun close() {
        closed.set(true)
        cacheReader.shutdownNow()
        synchronized(GLOBAL_WAITING) { GLOBAL_WAITING.removeAll { it.owner === this } }
    }

    private fun extractTitle(file: File?): String {
        val enddate = file?.name?.removeSuffix(".jpg")?.removePrefix("bing_") ?: return context.getString(R.string.wallpaper_bing_default_title)
        return prefs.getString("title_$enddate", null)?.takeIf { it.isNotEmpty() }
            ?: context.getString(R.string.wallpaper_bing_default_title)
    }

    companion object {
        private const val TAG = "BingManager"
        private const val KEY_LAST_DATE = "last_poll_date"
        private const val KEY_CURRENT_INDEX = "current_carousel_idx"
        private const val BING_API_BASE = "https://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt="
        private const val BING_CACHE_TTL_MS = 30_000L
        @Volatile private var cachedBingFiles: List<File>? = null
        @Volatile private var cachedBingAtMs = 0L
        private val GLOBAL_POLLING = AtomicBoolean(false)
        private val GLOBAL_WAITING = ArrayList<PendingWaiter>()

        private fun invalidateBingCache() { cachedBingFiles = null; cachedBingAtMs = 0L }

        private fun deliverWaiters(action: (BingCallback) -> Unit) {
            val waiters = synchronized(GLOBAL_WAITING) { GLOBAL_WAITING.toList().also { GLOBAL_WAITING.clear() } }
            val main = AppExecutors.main()
            for (w in waiters) if (!w.owner.closed.get()) main.post { if (!w.owner.closed.get()) action(w.callback) }
        }
    }
}

/** Universal Plugin Manager for tv.projectivy.plugin.WALLPAPER_PROVIDER AIDL plugins. */
class PluginWallpaperManager(context: Context) {
    class ProviderInfo(val packageName: String, val serviceName: String, val label: String) {
        fun toComponentName() = ComponentName(packageName, serviceName)
        override fun toString() = "$label ($packageName)"
    }

    class WallpaperItem(uri: String?, val type: Int, val displayMode: Int, title: String?, author: String?) {
        val uri = uri.orEmpty()
        val title = title.orEmpty()
        val author = author.orEmpty()
    }

    interface Callback { fun onWallpapersReceived(items: List<WallpaperItem>); fun onError(e: Exception) }

    private val appContext = context.applicationContext
    private val mainHandler = AppExecutors.main()
    private val cancellations = HashSet<Runnable>()
    @Volatile private var closed = false

    fun fetchWallpapers(targetComponent: ComponentName?, callback: Callback?) {
        if (closed) return
        if (targetComponent != null) {
            cachedItemsFor(targetComponent)?.let { items ->
                notify(callback) { it.onWallpapersReceived(items) }
                return
            }
            mainHandler.post { bindAndQuery(targetComponent, callback) }; return
        }
        try {
            AppExecutors.network().execute {
                if (closed) return@execute
                val discovered = discoverProviders(appContext)
                val selected = selectDefaultProvider(discovered)
                if (selected == null) notify(callback) { it.onError(Exception("No explicit or unambiguous wallpaper plugin configured")) }
                else {
                    val comp = selected.toComponentName()
                    val cached = cachedItemsFor(comp)
                    if (cached != null) notify(callback) { it.onWallpapersReceived(cached) }
                    else mainHandler.post { bindAndQuery(comp, callback) }
                }
            }
        } catch (e: RejectedExecutionException) { notify(callback) { it.onError(e) } }
    }

    private fun bindAndQuery(target: ComponentName, callback: Callback?) {
        if (closed) return
        val intent = Intent(ACTION_WALLPAPER_PROVIDER).setComponent(target)
        val finished = AtomicBoolean(); val bound = AtomicBoolean()
        lateinit var conn: ServiceConnection; lateinit var cancel: Runnable
        val unbind = { if (bound.compareAndSet(true, false)) runCatching { appContext.unbindService(conn) } }
        val timeout = Runnable {
            if (finished.compareAndSet(false, true)) {
                unbind(); synchronized(cancellations) { cancellations.remove(cancel) }
                notify(callback) { it.onError(Exception("Plugin connection timed out")) }
            }
        }
        cancel = Runnable { finished.set(true); mainHandler.removeCallbacks(timeout); unbind() }
        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    AppExecutors.network().execute {
                        if (finished.get() || closed) return@execute
                        try {
                            val items = queryWallpapers(service)
                            if (items.isNotEmpty()) putCachedItems(target, items)
                            mainHandler.removeCallbacks(timeout)
                            if (finished.compareAndSet(false, true)) notify(callback) { it.onWallpapersReceived(items) }
                        } catch (e: Exception) {
                            AuraLog.e(TAG, "Plugin query error", e)
                            mainHandler.removeCallbacks(timeout)
                            if (finished.compareAndSet(false, true)) notify(callback) { it.onError(e) }
                        } finally {
                            mainHandler.post { cancel.run(); synchronized(cancellations) { cancellations.remove(cancel) } }
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeout); cancel.run()
                        synchronized(cancellations) { cancellations.remove(cancel) }
                        notify(callback) { it.onError(e) }
                    }
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (finished.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeout); unbind()
                    synchronized(cancellations) { cancellations.remove(cancel) }
                    notify(callback) { it.onError(Exception("Plugin disconnected")) }
                }
            }
        }
        try {
            if (!appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                finished.set(true); notify(callback) { it.onError(Exception("Failed to bind to provider plugin")) }
            } else {
                bound.set(true)
                synchronized(cancellations) { cancellations.add(cancel) }
                mainHandler.postDelayed(timeout, TIMEOUT_MS)
            }
        } catch (e: Exception) {
            AuraLog.e(TAG, "bindService exception", e); finished.set(true); notify(callback) { it.onError(e) }
        }
    }

    fun close() {
        closed = true
        val pending = synchronized(cancellations) { cancellations.toList().also { cancellations.clear() } }
        pending.forEach(Runnable::run)
    }

    private fun queryWallpapers(binder: IBinder): List<WallpaperItem> {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR); data.writeInt(1); data.writeInt(1)
            if (!binder.transact(1, data, reply, 0)) throw IOException("Plugin Binder transaction failed")
            reply.readException()
            if (reply.dataAvail() < 4) throw IOException("Empty plugin reply payload")
            val size = reply.readInt()
            if (size !in 0..512) throw IOException("Invalid plugin wallpaper count: $size")
            return ArrayList<WallpaperItem>().apply {
                for (i in 0 until size) {
                    if (reply.dataAvail() < 4) break
                    val present = reply.readInt()
                    if (present == 0) continue
                    if (present != 1 || reply.dataAvail() <= 0) break // malformed parcel marker: abort rather than desync
                    val uri = reply.readString()?.trim().orEmpty()
                    if (uri.length > MAX_URI_LEN) break
                    val type = if (reply.dataAvail() >= 4) reply.readInt() else 0
                    val displayMode = if (reply.dataAvail() >= 4) reply.readInt() else 0
                    val title = if (reply.dataAvail() > 0) reply.readString().orEmpty().take(MAX_META_LEN) else ""
                    val author = if (reply.dataAvail() > 0) reply.readString().orEmpty().take(MAX_META_LEN) else ""
                    if (reply.dataAvail() > 0) reply.readString()
                    if (reply.dataAvail() > 0) reply.readString()
                    if (isAllowedPluginUri(uri)) add(WallpaperItem(uri, type, displayMode, title, author))
                }
            }
        } finally { data.recycle(); reply.recycle() }
    }

    private inline fun notify(callback: Callback?, crossinline block: (Callback) -> Unit) {
        if (callback != null && !closed) mainHandler.post { if (!closed) block(callback) }
    }

    companion object {
        private const val TAG = "PluginManager"
        const val ACTION_WALLPAPER_PROVIDER = "tv.projectivy.plugin.WALLPAPER_PROVIDER"
        private const val DESCRIPTOR = "tv.projectivy.plugin.wallpaperprovider.api.IWallpaperProviderService"
        private const val TIMEOUT_MS = 6000L
        private const val MAX_URI_LEN = 2048
        private const val MAX_META_LEN = 256
        private const val KNOWN_AERIAL_PKG = "com.neilturner.aerialviews"
        private const val PLUGIN_CACHE_TTL_MS = 10 * 60_000L

        private data class CachedPluginList(val fetchedAtMs: Long, val items: List<WallpaperItem>)
        private val pluginCache = java.util.concurrent.ConcurrentHashMap<String, CachedPluginList>()

        private fun cachedItemsFor(component: ComponentName): List<WallpaperItem>? {
            val entry = pluginCache[component.flattenToString()] ?: return null
            val age = android.os.SystemClock.elapsedRealtime() - entry.fetchedAtMs
            return if (age in 0..PLUGIN_CACHE_TTL_MS && entry.items.isNotEmpty()) entry.items else null
        }

        private fun putCachedItems(component: ComponentName, items: List<WallpaperItem>) {
            pluginCache[component.flattenToString()] = CachedPluginList(android.os.SystemClock.elapsedRealtime(), items)
        }

        /** Avoids blindly binding an arbitrary third-party plugin when multiple unchosen providers exist. */
        fun selectDefaultProvider(discovered: List<ProviderInfo>): ProviderInfo? = when {
            discovered.isEmpty() -> null
            discovered.size == 1 -> discovered[0]
            else -> discovered.firstOrNull { it.packageName == KNOWN_AERIAL_PKG }
        }

        fun isAllowedPluginUri(uri: String): Boolean {
            if (uri.isEmpty() || uri.length > MAX_URI_LEN) return false
            return uri.startsWith("https://") || uri.startsWith("http://")
                || uri.startsWith("content://") || uri.startsWith("file://") || uri.startsWith("/")
        }

        fun discoverProviders(context: Context?): List<ProviderInfo> {
            context ?: return emptyList()
            val pm = context.packageManager
            return pm.queryIntentServices(Intent(ACTION_WALLPAPER_PROVIDER), 0)
                .mapNotNull { ri -> ri.serviceInfo?.let { ProviderInfo(it.packageName, it.name, ri.loadLabel(pm).toString()) } }
        }
    }
}

/** Universal Online Wallpaper Feed Engine supporting direct media URLs and REST/JSON feeds. */
object UniversalWallpaperFeedEngine {
    private const val TAG = "FeedEngine"
    class FeedMediaItem(mediaUrl: String?, title: String?, val isVideo: Boolean) {
        val mediaUrl = mediaUrl.orEmpty()
        val title = title.orEmpty()
    }
    interface FetchCallback {
        fun onSuccess(downloadedFile: File, title: String)
        fun onStreamUrlAvailable(streamUrl: String, title: String, isVideo: Boolean)
        fun onError(e: Exception)
    }

    internal fun fetchContent(context: Context, uri: String, callback: FetchCallback) {
        val app = context.applicationContext; val h = AppExecutors.main()
        submit(h, callback) {
            try {
                val stream = app.contentResolver.openInputStream(Uri.parse(uri)) ?: throw IOException("No image data")
                val file = WallpaperNet.saveStreamAtomic(stream, File(app.cacheDir, "wallpaper_feed"),
                    "plugin_${Integer.toHexString(uri.hashCode())}.jpg", 0, true)
                h.post { callback.onSuccess(file, "") }
            } catch (e: Exception) { h.post { callback.onError(e) } }
        }
    }

    fun fetch(context: Context, feedUrlOrDirectMedia: String?, callback: FetchCallback?) {
        val target = feedUrlOrDirectMedia?.trim().orEmpty()
        if (target.isEmpty() || !UrlSafety.isSupportedRemoteUrl(target)) {
            callback?.onError(IllegalArgumentException("Unsupported or empty feed URL")); return
        }
        val app = context.applicationContext; val h = AppExecutors.main()
        submit(h, callback) {
            var conn: HttpURLConnection? = null
            try {
                val lowerPath = URL(target).path.lowercase(Locale.ROOT)
                if (MediaUrl.isVideo(target)) { h.post { callback?.onStreamUrlAvailable(target, "Video Wallpaper", true) }; return@submit }
                if (MediaUrl.isImageName(lowerPath)) {
                    val file = downloadMedia(app, target, "custom_wallpaper")
                    h.post { callback?.onSuccess(file, file.name) }; return@submit
                }
                conn = UrlSafety.openSafeConnection(target, "GET", 8000, 12000, UrlSafety.DEFAULT_MAX_REDIRECTS)
                val ct = conn.contentType.orEmpty()
                if (ct.startsWith("image/")) {
                    val file = WallpaperNet.saveStreamAtomic(conn.inputStream, File(app.cacheDir, "wallpaper_feed"),
                        "custom_${Integer.toHexString(target.hashCode())}.jpg", 0, true)
                    h.post { callback?.onSuccess(file, file.name) }; return@submit
                }
                if (ct.startsWith("video/")) { h.post { callback?.onStreamUrlAvailable(target, "Video Wallpaper", true) }; return@submit }
                if (conn.responseCode != 200) throw IOException("HTTP status ${conn.responseCode}")

                val items = parseJson(WallpaperNet.readText(conn, 1024 * 1024).trim())
                if (items.isEmpty()) throw IOException("No valid image/video URL found in JSON response")
                val state = app.getSharedPreferences("wallpaper_feed", Context.MODE_PRIVATE)
                val idx = Math.floorMod(state.getInt(target, 0), items.size)
                state.edit().putInt(target, (idx + 1) % items.size).apply()
                val sel = items[idx]
                // Proactively prefetch the next image item in background so subsequent "Next" clicks decode from flash in <40 ms.
                if (items.size > 1) {
                    val nextItem = items[(idx + 1) % items.size]
                    if (!nextItem.isVideo && nextItem.mediaUrl != sel.mediaUrl && UrlSafety.isSupportedRemoteUrl(nextItem.mediaUrl)) {
                        prefetchImageAsync(app, nextItem.mediaUrl, "online_wallpaper")
                    }
                }
                if (sel.isVideo) h.post { callback?.onStreamUrlAvailable(sel.mediaUrl, sel.title, true) }
                else { val file = downloadMedia(app, sel.mediaUrl, "online_wallpaper"); h.post { callback?.onSuccess(file, sel.title) } }
            } catch (e: Exception) {
                Log.e(TAG, "Fetch failed for $target: ${e.message}")
                h.post { callback?.onError(e) }
            } finally { runCatching { conn?.disconnect() } }
        }
    }

    private fun submit(h: android.os.Handler, cb: FetchCallback?, task: () -> Unit) {
        try { AppExecutors.network().execute(task) } catch (e: RejectedExecutionException) { h.post { cb?.onError(e) } }
    }

    internal fun prefetchImageAsync(app: Context, url: String, prefix: String = "plugin_wallpaper") {
        if (!UrlSafety.isSupportedRemoteUrl(url)) return
        runCatching {
            AppExecutors.download().execute {
                runCatching { downloadMedia(app.applicationContext, url, prefix) }
            }
        }
    }

    private fun downloadMedia(app: Context, url: String, prefix: String): File {
        val ext = when {
            url.lowercase(Locale.ROOT).contains(".png") -> ".png"
            url.lowercase(Locale.ROOT).contains(".webp") -> ".webp"
            else -> ".jpg"
        }
        val dir = File(app.cacheDir, "wallpaper_feed")
        val fileName = "${prefix}_${Integer.toHexString(url.hashCode())}$ext"
        val cached = File(dir, fileName)
        if (cached.isFile && cached.length() > 1024L) {
            runCatching { cached.setLastModified(System.currentTimeMillis()) }
            return cached
        }
        return WallpaperNet.downloadImageAtomic(url, dir, fileName, 1024L, true)
    }

    private fun parseJson(text: String): List<FeedMediaItem> = ArrayList<FeedMediaItem>().apply {
        try {
            when {
                text.startsWith("[") -> parseArray(JSONArray(text), this)
                text.startsWith("{") -> {
                    val o = JSONObject(text)
                    when {
                        o.has("images") -> o.getJSONArray("images").let { arr ->
                            for (i in 0 until minOf(arr.length(), 512)) {
                                val img = arr.getJSONObject(i)
                                val base = img.optString("urlbase", "")
                                val url = if (base.isNotEmpty()) "https://www.bing.com${base}_UHD.jpg" else "https://www.bing.com${img.optString("url", "")}"
                                if (url.isNotEmpty()) add(FeedMediaItem(url, img.optString("title", img.optString("copyright", "Bing 4K")), false))
                            }
                        }
                        o.has("assets") -> o.getJSONArray("assets").let { arr ->
                            for (i in 0 until minOf(arr.length(), 512)) {
                                val a = arr.getJSONObject(i)
                                val url = a.optString("url-4K-SDR", a.optString("url", ""))
                                if (url.isNotEmpty()) add(FeedMediaItem(url, a.optString("accessibilityLabel", "Apple Aerial"), true))
                            }
                        }
                        o.opt("data") is JSONArray -> parseArray(o.getJSONArray("data"), this)
                        else -> {
                            val url = o.optString("path", o.optString("url", o.optString("uri", "")))
                            if (url.isNotEmpty()) add(FeedMediaItem(url, o.optString("title", "Wallpaper"), MediaUrl.isVideo(url)))
                        }
                    }
                }
            }
        } catch (e: Exception) { Log.w(TAG, "JSON parse warning: ${e.message}") }
    }

    private fun parseArray(arr: JSONArray, out: MutableList<FeedMediaItem>) {
        for (i in 0 until minOf(arr.length(), 512)) {
            when (val item = arr.opt(i)) {
                is String -> if (item.startsWith("http://") || item.startsWith("https://")) out.add(FeedMediaItem(item, "Feed Wallpaper", MediaUrl.isVideo(item)))
                is JSONObject -> {
                    val url = item.optString("path", item.optString("url", item.optString("uri", "")))
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        out.add(FeedMediaItem(url, item.optString("title", item.optString("accessibilityLabel", "Feed")), MediaUrl.isVideo(url)))
                    }
                }
            }
        }
    }
}

/** Coordinates wallpaper sources and rejects superseded async requests. */
class UniversalWallpaperEngine internal constructor(context: Context, private val config: Config) {
    interface WallpaperListener {
        fun onPlayVideo(uriOrPath: String, title: String?)
        fun onPlayImage(file: File, title: String?)
        fun onClearWallpaper()
    }

    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences(PREF_SETTINGS, Context.MODE_PRIVATE)
    private val bingManager = BingWallpaperManager(context)
    private val pluginManager = PluginWallpaperManager(context)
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
            SOURCE_NONE -> listener?.onClearWallpaper()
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

                // Schedule background disk prefetch of the next remote HTTP image candidate for instant next click.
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
            val prev = context.getSharedPreferences(WallpaperPrefs.ROTATION_PREFS, Context.MODE_PRIVATE)
                .getString(WallpaperPrefs.KEY_IMAGE, "").orEmpty()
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

        internal fun readSource(prefs: android.content.SharedPreferences, config: Config): String =
            prefs.getString(KEY_WALLPAPER_SOURCE, config.wallpaperSource) ?: config.wallpaperSource

        fun writeSource(prefs: android.content.SharedPreferences, source: String) {
            prefs.edit().putString(KEY_WALLPAPER_SOURCE, source).apply {
                if (source == SOURCE_CAROUSEL) { carouselSessionStarted = false; putInt(KEY_CAROUSEL_INDEX, 0) }
            }.apply()
        }

        internal fun readRotationIntervalMinutes(prefs: android.content.SharedPreferences, config: Config): Int =
            prefs.getInt(KEY_ROTATION_INTERVAL, if (config.wallpaperRotationMinutes > 0) config.wallpaperRotationMinutes else DEFAULT_INTERVAL_MIN)

        fun writeRotationIntervalMinutes(prefs: android.content.SharedPreferences, minutes: Int) =
            prefs.edit().putInt(KEY_ROTATION_INTERVAL, minutes).apply()

        fun broadcastRotateNext(context: Context) {
            context.sendBroadcast(Intent(ACTION_WALLPAPER_ROTATED).setPackage(context.packageName))
        }
    }
}
