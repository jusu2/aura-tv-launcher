package com.gathin.tvhome

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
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

/** Resolves an explicit source before the theme's default wallpaper. */
object WallpaperPolicy {
    fun source(selected: String?, themeEnabled: Boolean, themeHasFiles: Boolean): String =
        selected ?: if (themeEnabled && themeHasFiles) "local" else "none"
}

/** Classifies media by URL path, independent of query parameters and device locale. */
object MediaUrl {
    fun isVideo(value: String?): Boolean {
        if (value == null) return false
        return try {
            val path = URI.create(value).path?.lowercase(Locale.ROOT) ?: return false
            path.endsWith(".mp4") || path.endsWith(".mov") || path.endsWith(".mkv") || path.endsWith(".webm")
        } catch (_: IllegalArgumentException) {
            false
        }
    }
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

/** Small blurred wallpaper texture prepared on the decode worker, never on the UI thread. */
object DockBackdrop {
    const val WIDTH = 128

    private class BlurScratch {
        var pixels = IntArray(0)
        var scratch = IntArray(0)
        fun ensure(size: Int) {
            if (pixels.size < size) { pixels = IntArray(size); scratch = IntArray(size) }
        }
    }

    private val scratch = ThreadLocal.withInitial { BlurScratch() }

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
        if (RustCore.blurBitmapInPlace(result, 2)) return result
        val s = scratch.get()!!.apply { ensure(WIDTH * height) }
        result.getPixels(s.pixels, 0, WIDTH, 0, 0, WIDTH, height)
        repeat(3) {
            HeroArt.boxBlur(s.pixels, s.scratch, WIDTH, height, 2, true)
            HeroArt.boxBlur(s.scratch, s.pixels, WIDTH, height, 2, false)
        }
        result.setPixels(s.pixels, 0, WIDTH, 0, 0, WIDTH, height)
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
