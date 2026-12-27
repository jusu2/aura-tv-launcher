package com.gathin.tvhome.wallpaper

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.LauncherPrefs
import com.gathin.tvhome.core.UrlSafety
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.RejectedExecutionException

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
                val file = WallpaperNet.saveStreamAtomic(
                    stream, File(app.cacheDir, "wallpaper_feed"),
                    "plugin_${Integer.toHexString(uri.hashCode())}.jpg", 0, true
                )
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
                    val file = WallpaperNet.saveStreamAtomic(
                        conn.inputStream, File(app.cacheDir, "wallpaper_feed"),
                        "custom_${Integer.toHexString(target.hashCode())}.jpg", 0, true
                    )
                    h.post { callback?.onSuccess(file, file.name) }; return@submit
                }
                if (ct.startsWith("video/")) { h.post { callback?.onStreamUrlAvailable(target, "Video Wallpaper", true) }; return@submit }
                if (conn.responseCode != 200) throw IOException("HTTP status ${conn.responseCode}")

                val items = parseJson(WallpaperNet.readText(conn, 1024 * 1024).trim())
                if (items.isEmpty()) throw IOException("No valid image/video URL found in JSON response")
                val state = LauncherPrefs.wallpaperFeed(app)
                val idx = Math.floorMod(state.getInt(target, 0), items.size)
                state.edit().putInt(target, (idx + 1) % items.size).apply()
                val sel = items[idx]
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

    private fun submit(h: Handler, cb: FetchCallback?, task: () -> Unit) {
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
