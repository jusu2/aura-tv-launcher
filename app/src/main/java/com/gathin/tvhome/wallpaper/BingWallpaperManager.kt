package com.gathin.tvhome.wallpaper

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.R
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.LauncherPrefs
import com.gathin.tvhome.core.UrlSafety
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/** Self-refreshing Microsoft Bing 4K UHD Wallpaper Manager with process-wide poll de-duplication. */
class BingWallpaperManager(context: Context) {
    interface BingCallback { fun onReady(currentWallpaper: File?, title: String?); fun onError(e: Exception?) }
    private class PendingWaiter(val owner: BingWallpaperManager, val callback: BingCallback)

    private val context = context.applicationContext
    private val prefs = LauncherPrefs.bingState(this.context)
    private val mainHandler = AppExecutors.main()
    private val closed = AtomicBoolean(false)
    private val cacheReader = LatestTaskExecutor.on(AppExecutors.io())

    fun getCachedWallpapers(): List<File> {
        val now = SystemClock.elapsedRealtime()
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
