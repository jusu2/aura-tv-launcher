package com.gathin.tvhome.wallpaper

import android.content.Context
import android.os.SystemClock
import com.gathin.tvhome.core.UrlSafety
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Random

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
        val now = SystemClock.elapsedRealtime()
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
