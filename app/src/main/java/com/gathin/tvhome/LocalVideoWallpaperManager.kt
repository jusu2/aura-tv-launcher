package com.gathin.tvhome

import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.UrlSafety
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/** Managed local dynamic video cache with 200 MB quota, 250 MB free-space reserve, and LRU eviction. */
internal object LocalVideoWallpaperManager {
    private const val TAG = "LocalVideoCache"
    const val MAX_CACHE_BYTES = 200L * 1024 * 1024
    const val MIN_FREE_RESERVE_BYTES = 250L * 1024 * 1024
    const val MAX_SINGLE_VIDEO_BYTES = 120L * 1024 * 1024
    const val CACHE_PREFIX = "aura_vid_"
    private const val PREF_TITLES = "local_video_titles"
    private val inFlight = HashSet<String>()

    data class Preset(val id: String, val titleRes: Int, val approxMb: Int, val url: String)
    data class StorageStats(val managedCount: Int, val managedBytes: Long,
                            val usableSpaceBytes: Long, val managedFiles: List<File>)

    interface DownloadCallback {
        fun onProgress(title: String, percent: Int)
        fun onSuccess(file: File, title: String)
        fun onError(message: String)
    }

    interface PackCallback {
        fun onProgress(index: Int, total: Int, title: String, percent: Int)
        fun onComplete(downloadedCount: Int, skippedCount: Int, errorMessage: String?)
    }

    val PRESETS = listOf(
        Preset("dunhuang_zhaoying_1080p", R.string.preset_video_dunhuang_1080p, 36, "https://github.com/jusu2/aura-tv-launcher/releases/download/v4.4/dunhuang_zhaoying_1080p_loop.mp4"),
        Preset("magdalena_sunset", R.string.preset_video_magdalena, 7, "https://aebcs-cdn-prod-na.services.firetv.amazon.dev/content/FHD/content-82f845c1-85ae-4eba-b57a-7860f1e8e998.mp4"),
        Preset("california_sunrise", R.string.preset_video_california, 9, "https://github.com/glouel/AerialCommunity/releases/download/mw2-1080p-h264/video_inspire_california_vineyard_sierra-mar_sunrise_110.1080-h264.mov"),
        Preset("dunhuang_zhaoying_4k", R.string.preset_video_dunhuang_4k, 76, "https://github.com/jusu2/aura-tv-launcher/releases/download/v4.4/dunhuang_zhaoying_4k_loop.mp4"),
        Preset("oregon_beach", R.string.preset_video_oregon, 16, "https://github.com/glouel/AerialCommunity/releases/download/mw2-1080p-h264/video_inspire_oregon_lone-ranch-beach_00015.1080-h264.mov"),
        Preset("las_vegas_night", R.string.preset_video_vegas, 22, "https://github.com/glouel/AerialCommunity/releases/download/mw2-1080p-h264/video_inspire_nevada_lasvegas_northstrip_021.1080-h264.mov"),
        Preset("miami_sunset", R.string.preset_video_miami, 33, "https://github.com/glouel/AerialCommunity/releases/download/mw2-1080p-h264/video_inspire_florida_miami_brickell_sunset_00036.1080-h264.mov"),
        Preset("china_aerial", R.string.preset_video_china, 45, "https://sylvan.apple.com/itunes-assets/Aerials116/v4/97/e9/06/97e90616-1227-c670-6118-bd5ae991b43b/comp_GMT329_113NC_396B_1105_CHINA_v04_SDR_FINAL_20180706_F900F2700_SDR_2K_AVC.mov")
    )

    fun directory(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "wallpapers")

    fun cachedFileName(url: String?): String {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val path = try { URI.create(raw).path ?: raw } catch (_: IllegalArgumentException) { raw.substringBefore('?') }
        val lower = path.lowercase(Locale.ROOT)
        val ext = when { lower.endsWith(".mov") -> ".mov"; lower.endsWith(".webm") -> ".webm"; lower.endsWith(".mkv") -> ".mkv"; else -> ".mp4" }
        val hash = try {
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
                .take(6).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        } catch (_: Exception) { Integer.toHexString(raw.hashCode()) }
        return "$CACHE_PREFIX$hash$ext"
    }

    fun isManagedVideo(file: File?) =
        file != null && file.isFile && file.name.startsWith(CACHE_PREFIX) && WallpaperRotation.isVideo(file)

    fun canFit(incomingBytes: Long, currentManagedBytes: Long, usableSpaceBytes: Long, maxCacheBytes: Long, minFreeReserveBytes: Long): Boolean =
        incomingBytes in 1..minOf(MAX_SINGLE_VIDEO_BYTES, maxCacheBytes) &&
            usableSpaceBytes + maxOf(0L, currentManagedBytes) - incomingBytes >= minFreeReserveBytes

    @Synchronized fun evictToMakeRoom(
        dir: File?, incomingBytes: Long, keep: File?, maxCacheBytes: Long, minFreeReserveBytes: Long, usableSpaceBytes: Long
    ): Long {
        val raw = dir?.takeIf { it.isDirectory }?.listFiles() ?: return 0L
        var freed = 0L; var managedTotal = 0L
        val managed = ArrayList<File>()
        for (f in raw) {
            if (f.isFile && f.name.endsWith(".tmp")) { val len = f.length(); if (f.delete()) freed += len }
            else if (isManagedVideo(f)) { managedTotal += f.length(); if (f != keep) managed.add(f) }
        }
        managed.sortBy { it.lastModified() }
        val targetQuota = maxOf(0L, maxCacheBytes - maxOf(0L, incomingBytes))
        for (v in managed) {
            if (managedTotal <= targetQuota && usableSpaceBytes + freed - maxOf(0L, incomingBytes) >= minFreeReserveBytes) break
            val len = v.length()
            if (v.delete()) { managedTotal -= len; freed += len }
        }
        return freed
    }

    fun inspect(dir: File?, usableSpaceBytes: Long): StorageStats {
        val files = dir?.listFiles()?.filter(::isManagedVideo)?.sortedByDescending { it.lastModified() } ?: emptyList()
        return StorageStats(files.size, files.sumOf { it.length() }, maxOf(0L, usableSpaceBytes), files)
    }

    fun inspect(ctx: Context): StorageStats {
        val dir = directory(ctx)
        val usable = if (dir.exists()) dir.usableSpace else dir.parentFile?.usableSpace ?: 0L
        return inspect(dir, usable)
    }

    fun isCached(ctx: Context?, url: String?): Boolean {
        val name = if (ctx != null) cachedFileName(url) else ""
        if (name.isEmpty()) return false
        val f = File(directory(ctx!!), name)
        return f.isFile && f.length() > 0L
    }

    fun findCached(ctx: Context?, url: String?): File? {
        val name = if (ctx != null) cachedFileName(url) else ""
        if (name.isEmpty()) return null
        val f = File(directory(ctx!!), name)
        return if (f.isFile && f.length() > 0L) f.apply { setLastModified(System.currentTimeMillis()) } else null
    }

    fun titleFor(ctx: Context?, file: File?): String {
        file ?: return ""
        ctx?.getSharedPreferences(PREF_TITLES, Context.MODE_PRIVATE)?.getString(file.name, null)
            ?.takeIf { it.isNotEmpty() }?.let { return it }
        return file.name.substringBeforeLast('.')
    }

    fun deleteManagedVideo(ctx: Context?, file: File?): Boolean {
        if (!isManagedVideo(file) || !file!!.delete()) return false
        ctx?.getSharedPreferences(PREF_TITLES, Context.MODE_PRIVATE)?.edit()?.remove(file.name)?.apply()
        return true
    }

    fun clearManagedCache(ctx: Context): Int {
        val entries = directory(ctx).listFiles() ?: return 0
        val editor = ctx.getSharedPreferences(PREF_TITLES, Context.MODE_PRIVATE).edit()
        var count = 0
        for (e in entries) {
            if (e.isFile && e.name.endsWith(".tmp")) e.delete()
            else if (isManagedVideo(e) && e.delete()) { editor.remove(e.name); count++ }
        }
        editor.apply()
        return count
    }

    fun downloadVideo(ctx: Context, url: String, title: String?, cb: DownloadCallback?) {
        val app = ctx.applicationContext
        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: "Dynamic Video"
        AppExecutors.download().execute {
            try {
                val res = downloadBlocking(app, url, safeTitle) { p -> cb?.let { post { it.onProgress(safeTitle, p) } } }
                cb?.let { post { it.onSuccess(res, safeTitle) } }
            } catch (e: Exception) {
                Log.w(TAG, "Download failed: $url", e)
                val msg = e.message ?: app.getString(R.string.local_video_download_failed)
                cb?.let { post { it.onError(msg) } }
            }
        }
    }

    fun downloadStarterPack(ctx: Context, presets: List<Preset>, titles: List<String>, cb: PackCallback?) {
        val app = ctx.applicationContext
        AppExecutors.download().execute {
            var downloaded = 0; var skipped = 0; var firstErr: String? = null
            presets.forEachIndexed { i, p ->
                val title = titles[i]
                if (findCached(app, p.url) != null) { skipped++; return@forEachIndexed }
                try {
                    downloadBlocking(app, p.url, title) { pct -> cb?.let { post { it.onProgress(i + 1, presets.size, title, pct) } } }
                    downloaded++
                } catch (e: Exception) {
                    Log.w(TAG, "Starter pack item failed: ${p.id}", e)
                    if (firstErr == null) firstErr = e.message
                }
            }
            cb?.let { post { it.onComplete(downloaded, skipped, firstErr) } }
        }
    }

    fun cacheFromPlugin(ctx: Context, component: ComponentName?, cb: DownloadCallback?) {
        val app = ctx.applicationContext
        val manager = PluginWallpaperManager(app)
        manager.fetchWallpapers(component, object : PluginWallpaperManager.Callback {
            override fun onWallpapersReceived(items: List<PluginWallpaperManager.WallpaperItem>) {
                manager.close()
                AppExecutors.download().execute { pickAndDownloadPluginItem(app, items, cb) }
            }
            override fun onError(e: Exception) {
                manager.close()
                cb?.let { post { it.onError(app.getString(R.string.local_video_plugin_unavailable)) } }
            }
        })
    }

    private fun pickAndDownloadPluginItem(app: Context, items: List<PluginWallpaperManager.WallpaperItem>?, cb: DownloadCallback?) {
        if (items.isNullOrEmpty()) { cb?.let { post { it.onError(app.getString(R.string.local_video_plugin_empty)) } }; return }
        val candidates = items.filter {
            it.uri.isNotEmpty() && (it.type == 4 || it.type == 1 || MediaUrl.isVideo(it.uri)) &&
                (it.uri.startsWith("http://") || it.uri.startsWith("https://")) && !isCached(app, it.uri)
        }.shuffled()
        if (candidates.isEmpty()) { cb?.let { post { it.onError(app.getString(R.string.local_video_plugin_all_cached)) } }; return }
        val stats = inspect(app)
        var chosen: PluginWallpaperManager.WallpaperItem? = null
        for (c in candidates.take(10)) {
            val len = probeLength(c.uri)
            if (len > 0 && canFit(len, stats.managedBytes, stats.usableSpaceBytes, MAX_CACHE_BYTES, MIN_FREE_RESERVE_BYTES)) { chosen = c; break }
            if (len < 0 && chosen == null) chosen = c
        }
        if (chosen == null) { cb?.let { post { it.onError(app.getString(R.string.local_video_plugin_too_large)) } }; return }
        val title = chosen.title.ifEmpty { "Aerial Video" }
        try {
            val file = downloadBlocking(app, chosen.uri, title) { p -> cb?.let { post { it.onProgress(title, p) } } }
            cb?.let { post { it.onSuccess(file, title) } }
        } catch (e: Exception) {
            cb?.let { post { it.onError(e.message ?: app.getString(R.string.local_video_download_failed)) } }
        }
    }

    private fun downloadBlocking(app: Context, url: String, title: String, progress: ((Int) -> Unit)?): File {
        findCached(app, url)?.let { return it }
        synchronized(inFlight) { if (!inFlight.add(url)) throw IOException(app.getString(R.string.local_video_busy)) }
        var conn: HttpURLConnection? = null; var temp: File? = null
        try {
            val dir = directory(app)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Unable to create wallpaper cache directory")
            conn = UrlSafety.openSafeConnection(url, "GET", 10_000, 30_000, UrlSafety.DEFAULT_MAX_REDIRECTS)
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            val expected = conn.contentLengthLong
            val before = inspect(dir, dir.usableSpace)
            if (expected > 0) {
                if (expected > MAX_SINGLE_VIDEO_BYTES || expected > MAX_CACHE_BYTES) throw IOException(app.getString(R.string.local_video_too_large))
                if (!canFit(expected, before.managedBytes, before.usableSpaceBytes, MAX_CACHE_BYTES, MIN_FREE_RESERVE_BYTES)) {
                    throw IOException(app.getString(R.string.local_video_no_space))
                }
                evictToMakeRoom(dir, expected, null, MAX_CACHE_BYTES, MIN_FREE_RESERVE_BYTES, dir.usableSpace)
            } else {
                evictToMakeRoom(dir, 0L, null, MAX_CACHE_BYTES, MIN_FREE_RESERVE_BYTES, dir.usableSpace)
            }
            val limit = minOf(MAX_SINGLE_VIDEO_BYTES, minOf(MAX_CACHE_BYTES, maxOf(0L, dir.usableSpace - MIN_FREE_RESERVE_BYTES)))
            if (limit <= 1024L * 1024L) throw IOException(app.getString(R.string.local_video_no_space))
            temp = File.createTempFile("dl_", ".tmp", dir)
            val target = File(dir, cachedFileName(url))
            conn.inputStream.use { input ->
                FileOutputStream(temp).use { fos ->
                    val buf = ByteArray(32 * 1024); var total = 0L; var lastPct = -1; var lastMs = 0L; var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        if (total + n > limit) throw IOException(app.getString(R.string.local_video_no_space))
                        fos.write(buf, 0, n); total += n
                        if (expected > 0 && progress != null) {
                            val pct = minOf(99, ((total * 100L) / expected).toInt())
                            val now = System.currentTimeMillis()
                            if (pct - lastPct >= 5 || now - lastMs >= 300L) { lastPct = pct; lastMs = now; progress(pct) }
                        }
                    }
                    fos.flush()
                    if (total < 64 * 1024) throw IOException("Downloaded file too small")
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            target.setLastModified(System.currentTimeMillis())
            app.getSharedPreferences(PREF_TITLES, Context.MODE_PRIVATE).edit().putString(target.name, title).apply()
            evictToMakeRoom(dir, 0L, target, MAX_CACHE_BYTES, MIN_FREE_RESERVE_BYTES, dir.usableSpace)
            return target
        } finally {
            synchronized(inFlight) { inFlight.remove(url) }
            runCatching { conn?.disconnect() }
            if (temp != null && temp.exists()) temp.delete()
        }
    }

    private fun probeLength(url: String): Long {
        var conn: HttpURLConnection? = null
        return try {
            conn = UrlSafety.openSafeConnection(url, "HEAD", 10_000, 30_000, UrlSafety.DEFAULT_MAX_REDIRECTS)
            if (conn.responseCode == HttpURLConnection.HTTP_OK) conn.contentLengthLong else -1L
        } catch (_: Exception) { -1L } finally { runCatching { conn?.disconnect() } }
    }

    private inline fun post(crossinline block: () -> Unit) { AppExecutors.main().post { block() } }
}
