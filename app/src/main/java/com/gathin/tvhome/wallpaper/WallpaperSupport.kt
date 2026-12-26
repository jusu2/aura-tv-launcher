package com.gathin.tvhome.wallpaper

import com.gathin.tvhome.ClockScene
import com.gathin.tvhome.RustCore
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.Sun
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Shared SharedPreferences keys for active wallpaper state across player, sources, and screensaver. */
internal object WallpaperPrefs {
    const val ROTATION_PREFS = "wallpaper_rotation"
    const val KEY_IMAGE = "image"
    const val KEY_LAST_IMAGE = "last_image"
    const val KEY_CHANGED = "changed"
}

/** Resolves an explicit source before the theme's default wallpaper. */
object WallpaperPolicy {
    fun source(selected: String?, themeEnabled: Boolean, themeHasFiles: Boolean): String =
        selected ?: if (themeEnabled && themeHasFiles) "local" else "none"
}

/** Single source of truth for media extension & URL/file classification, locale-independent. */
object MediaUrl {
    private val VIDEO_EXTS = arrayOf(".mp4", ".mov", ".mkv", ".webm")
    private val IMAGE_EXTS = arrayOf(".jpg", ".jpeg", ".png", ".webp")

    fun isVideo(value: String?): Boolean {
        if (value == null) return false
        return try {
            val path = URI.create(value).path?.lowercase(Locale.ROOT) ?: return false
            VIDEO_EXTS.any(path::endsWith)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    fun isVideoFile(file: File?): Boolean {
        file ?: return false
        val name = file.name.lowercase(Locale.ROOT)
        if (name.endsWith(".tmp") || IMAGE_EXTS.any(name::endsWith)) return false
        val path = file.path.lowercase(Locale.ROOT)
        return VIDEO_EXTS.any { name.endsWith(it) || path.contains(it) }
    }

    fun isImageName(name: String?): Boolean {
        val lower = name?.lowercase(Locale.ROOT) ?: return false
        return IMAGE_EXTS.any(lower::endsWith)
    }

    fun videoExtensionOf(urlOrPath: String?): String {
        val raw = urlOrPath?.trim().orEmpty()
        if (raw.isEmpty()) return ".mp4"
        val path = try { URI.create(raw).path ?: raw } catch (_: IllegalArgumentException) { raw.substringBefore('?') }
        val lower = path.lowercase(Locale.ROOT)
        return VIDEO_EXTS.firstOrNull(lower::endsWith) ?: ".mp4"
    }
}

/** Single unified image & video-frame decoder shared by WallpaperPlayer and ClockScene. */
internal object MediaDecoder {
    fun decodeBounds(file: File): IntArray? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) intArrayOf(opts.outWidth, opts.outHeight) else null
    }

    fun decodeCoverImage(
        file: File,
        screenW: Int,
        screenH: Int,
        preferredConfig: Bitmap.Config,
        preferHardware: Boolean = false,
        preBounds: IntArray? = null
    ): Bitmap? {
        val b = preBounds ?: decodeBounds(file) ?: return null
        val sample = WallpaperSize.sampleSize(b[0], b[1], screenW, screenH)
        if (!WallpaperSize.accepted(b[0] / sample, b[1] / sample)) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = false
            inPreferredConfig = if (preferHardware && preferredConfig == Bitmap.Config.ARGB_8888) Bitmap.Config.HARDWARE else preferredConfig
            WallpaperSize.coverScale(b[0] / sample, b[1] / sample, screenW, screenH)?.let {
                inScaled = true; inDensity = it[0]; inTargetDensity = it[1]
            }
        }
        return BitmapFactory.decodeFile(file.path, opts)
            ?: if (opts.inPreferredConfig != preferredConfig) BitmapFactory.decodeFile(file.path, opts.apply { inPreferredConfig = preferredConfig }) else null
    }

    fun decodeTinyThumb(file: File, srcW: Int, srcH: Int, minW: Int = 240, minH: Int = 135): Bitmap? {
        var s = 1
        while (srcW / (s * 2) >= minW && srcH / (s * 2) >= minH) s *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = s; inPreferredConfig = Bitmap.Config.RGB_565; inMutable = false
        })
    }

    fun extractVideoFrame(
        context: Context?,
        source: String,
        maxW: Int,
        maxH: Int,
        fallbackZeroUs: Boolean = false
    ): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            when {
                source.startsWith("/") || source.startsWith("file://") -> mmr.setDataSource(source.removePrefix("file://"))
                source.startsWith("content://") -> mmr.setDataSource(context ?: return null, Uri.parse(source))
                else -> mmr.setDataSource(source, HashMap())
            }
            frameAt(mmr, 1_000_000L, maxW, maxH)
                ?: if (fallbackZeroUs) frameAt(mmr, 0L, maxW, maxH) else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun frameAt(mmr: MediaMetadataRetriever, timeUs: Long, maxW: Int, maxH: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= 27) mmr.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxW, maxH)
        else mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
}

/** Public facade for wallpaper dynamic color extraction, backed by [ColorEngine]. */
object WallpaperColorExtractor {
    const val DEFAULT_ACCENT: Int = ColorEngine.DEFAULT_WALLPAPER_ACCENT

    fun extractAccentColor(source: Bitmap?): Int = ColorEngine.extractWallpaperAccent(source)
}

/** Rejects results from superseded requests and from a closed player. */
class WallpaperRequests {
    private var generation = 0
    private var closed = false

    fun next(): Int = ++generation
    fun accepts(request: Int, requestedSource: String, currentSource: String): Boolean =
        !closed && request == generation && requestedSource == currentSource
    fun close() { closed = true; generation++ }
}

/** A decoder released in the background may resume only the same media, once. Worker-thread owned. */
class VideoResumePoint {
    private var source: String? = null
    private var position = 0L

    fun remember(source: String?, position: Long) {
        this.source = source
        this.position = maxOf(0L, position)
    }

    fun take(source: String?): Long {
        val result = if (source != null && source == this.source) position else 0L
        clear()
        return result
    }

    fun clear() { source = null; position = 0L }
}

/** Copies a bounded media response without buffering it in memory. */
object MediaLimits {
    const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    @Throws(IOException::class)
    fun copy(input: InputStream, output: OutputStream, limit: Long): Long {
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buf)
            if (count == -1) return total
            if (count > limit - total) throw IOException("Media exceeds the size limit")
            output.write(buf, 0, count)
            total += count
        }
    }
}

/** Keeps downloaded images bounded while retaining the file just selected. */
object WallpaperCache {
    const val MAX_BYTES = 100L * 1024 * 1024

    @Synchronized
    fun trim(directory: File, keep: File?, limit: Long) {
        val files = directory.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
        files.sortBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= limit) break
            if (file == keep) continue
            val len = file.length()
            if (file.delete()) total -= len
        }
    }
}

/** Cross-thread state for accepting only the latest video source preparation. */
class VideoPrepareState {
    private var generation = 0
    private var pending = false

    @Synchronized fun begin(): Int { pending = true; return ++generation }
    @Synchronized fun pending(): Boolean = pending
    @Synchronized fun current(request: Int): Boolean = request == generation
    @Synchronized fun finish(request: Int): Boolean {
        if (!pending || request != generation) return false
        pending = false
        return true
    }
    @Synchronized fun cancel(): Int { pending = false; return ++generation }
    @Synchronized fun cancelIfCurrent(request: Int): Boolean {
        if (request != generation) return false
        cancel()
        return true
    }
}

/** Bounds wallpaper decode dimensions so low-RAM TVs never OOM on oversized images. */
object WallpaperSize {
    const val MAX_PIXELS = 8_400_000L

    fun accepted(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS

    fun sampleSize(width: Int, height: Int, screenW: Int, screenH: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= screenW && height / (sample * 2) >= screenH) sample *= 2
        return sample
    }

    fun coverScale(width: Int, height: Int, screenW: Int, screenH: Int): IntArray? =
        if (screenW.toLong() * height >= screenH.toLong() * width) {
            if (width > screenW) intArrayOf(width, screenW) else null
        } else {
            if (height > screenH) intArrayOf(height, screenH) else null
        }
}

/** Cyclic scheduler for the 4-source wallpaper carousel. */
object WallpaperCarousel {
    private val SOURCES = arrayOf(
        UniversalWallpaperEngine.SOURCE_NONE,
        UniversalWallpaperEngine.SOURCE_BING_4K,
        UniversalWallpaperEngine.SOURCE_PLUGIN,
        UniversalWallpaperEngine.SOURCE_LOCAL
    )

    fun size(): Int = SOURCES.size
    fun normalizeIndex(index: Int): Int = Math.floorMod(index, SOURCES.size)
    fun sourceAt(index: Int): String = SOURCES[normalizeIndex(index)]
    fun nextCursor(currentIndex: Int): Int = (normalizeIndex(currentIndex) + 1) % SOURCES.size
    fun candidateAt(startIndex: Int, attempt: Int): String? =
        if (attempt in SOURCES.indices) SOURCES[(normalizeIndex(startIndex) + attempt) % SOURCES.size] else null
}

/** Small blurred wallpaper texture prepared on the decode worker via zero-copy RustCore. */
object DockBackdrop {
    const val WIDTH = 128

    fun create(source: Bitmap, viewportWidth: Int, viewportHeight: Int): Bitmap {
        val height = Math.round(WIDTH * viewportHeight / maxOf(1, viewportWidth).toFloat()).coerceIn(1, WIDTH * 2)
        val result = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val scale = maxOf(WIDTH / source.width.toFloat(), height / source.height.toFloat())
        val left = (WIDTH - source.width * scale) * 0.5f
        val top = (height - source.height * scale) * 0.5f
        Canvas(result).drawBitmap(
            source, null, RectF(left, top, WIDTH - left, height - top),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        )
        RustCore.blurBitmapInPlace(result, 2)
        return result
    }
}

/** Names for a wallpaper collection from wallpapers/captions.txt ("filename\tname"). */
object WallpaperCaptions {
    const val FILE_NAME = "captions.txt"
    const val MAX_LENGTH = 80

    fun parse(lines: List<String?>): Map<String, String> = HashMap<String, String>().apply {
        for (line in lines) {
            val trimmed = line?.trim() ?: continue
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val file = line.substring(0, tab).trim()
            var name = line.substring(tab + 1).trim()
            if (file.isEmpty() || name.isEmpty()) continue
            if (name.length > MAX_LENGTH) name = name.substring(0, MAX_LENGTH).trim()
            put(file, name)
        }
    }

    fun read(folder: File?): Map<String, String> {
        val file = folder?.let { File(it, FILE_NAME) }
        if (file == null || !file.isFile || file.length() > 256 * 1024) return emptyMap()
        return runCatching { parse(Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) }.getOrDefault(emptyMap())
    }
}

/** Time-of-day wallpaper mood grouping using offline sunrise/sunset calculation. */
object WallpaperMood {
    const val MORNING = "morning"
    const val EVENING = "evening"
    const val NIGHT = "night"
    val ALL = arrayOf(MORNING, EVENING, NIGHT)
    const val DEFAULT_SUNRISE = 7 * 60
    const val DEFAULT_SUNSET = 18 * 60 + 30
    private const val NOON = 12 * 60
    private const val DUSK_MINUTES = 30

    fun timeOfDay(minute: Int, sunrise: Int, sunset: Int): String = when {
        minute in sunrise until NOON -> MORNING
        minute in NOON until (sunset + DUSK_MINUTES) -> EVENING
        else -> NIGHT
    }

    fun sun(day: LocalDate, latitude: String, longitude: String, zone: ZoneId): IntArray {
        val times = try {
            val lat = latitude.trim(); val lon = longitude.trim()
            if (lat.isNotEmpty() && lon.isNotEmpty()) Sun.riseAndSet(day, lat.toDouble(), lon.toDouble(), zone) else null
        } catch (_: NumberFormatException) { null }
        return times ?: intArrayOf(DEFAULT_SUNRISE, DEFAULT_SUNSET)
    }

    fun select(all: List<File>, groups: Map<String, Set<String>>, mood: String): List<File> {
        val names = groups[mood] ?: return all
        return all.filter { it.name in names }.ifEmpty { all }
    }
}
