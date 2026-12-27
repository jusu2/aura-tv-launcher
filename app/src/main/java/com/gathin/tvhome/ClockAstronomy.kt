package com.gathin.tvhome

import android.content.Context
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** Offline NOAA solar sunrise/sunset equations (pure JVM math). */
object Sun {
    fun riseAndSet(date: LocalDate, latitude: Double, longitude: Double, zone: ZoneId): IntArray? {
        val offset = zone.rules.getOffset(date.atTime(12, 0)).totalSeconds / 60
        val g = 2 * PI / 365 * (date.dayOfYear - 1)
        val eqTime = 229.18 * (0.000075 + 0.001868 * cos(g) - 0.032077 * sin(g) - 0.014615 * cos(2 * g) - 0.040849 * sin(2 * g))
        val decl = 0.006918 - 0.399912 * cos(g) + 0.070257 * sin(g) - 0.006758 * cos(2 * g) + 0.000907 * sin(2 * g) -
            0.002697 * cos(3 * g) + 0.00148 * sin(3 * g)
        val lat = Math.toRadians(latitude)
        val cosHa = cos(Math.toRadians(90.833)) / (cos(lat) * cos(decl)) - tan(lat) * tan(decl)
        if (cosHa > 1 || cosHa < -1) return null
        val ha = Math.toDegrees(acos(cosHa))
        return intArrayOf(
            Math.round(720 - 4 * (longitude + ha) - eqTime + offset).toInt(),
            Math.round(720 - 4 * (longitude - ha) - eqTime + offset).toInt()
        )
    }
}

/** Streams one classical Chinese poetry/Ci line via O(1)-RAM reservoir sampling (0 permanent heap retention). */
object PoetryCatalog {
    fun interface Callback { fun onVerse(line: String) }

    const val ASSET_NAME = "poetry_zh.txt"
    private const val TAG = "PoetryCatalog"
    private val FALLBACK_LINES = arrayOf(
        "海内存知己，天涯若比邻。", "明月松间照，清泉石上流。",
        "山气日夕佳，飞鸟相与还。", "野芳发而幽香，佳木秀而繁阴。",
        "但愿人长久，千里共婵娟。", "小舟从此逝，江海寄余生。",
        "采菊东篱下，悠然见南山。", "春风又绿江南岸，明月何时照我还。"
    )
    private val random = Random()
    private val lock = Any()
    private var lastVerse: String? = null

    fun nextLine(context: Context, callback: Callback) {
        val app = context.applicationContext
        AppExecutors.io().execute {
            val prev = synchronized(lock) { lastVerse }
            val verse = sampleFromAsset(app, prev)
            synchronized(lock) { lastVerse = verse }
            AppExecutors.main().post { callback.onVerse(verse) }
        }
    }

    private fun sampleFromAsset(context: Context, exclude: String?): String = try {
        context.assets.open(ASSET_NAME).use { sampleOne(it, exclude, random) } ?: fallbackVerse(exclude)
    } catch (e: IOException) {
        Log.w(TAG, "Unable to read $ASSET_NAME, using built-in verses", e); fallbackVerse(exclude)
    }

    private fun fallbackVerse(exclude: String?): String {
        val prevIdx = if (exclude == null) -1 else FALLBACK_LINES.indexOf(exclude)
        val idx = pickNextIndex(FALLBACK_LINES.size, prevIdx, random)
        return FALLBACK_LINES[if (idx >= 0) idx else 0]
    }

    /** Single-pass uniform reservoir sample over UTF-8 lines; retains only 1 String in heap. */
    @Throws(IOException::class)
    fun sampleOne(input: InputStream, exclude: String?, rng: Random): String? {
        var chosen: String? = null
        var firstSeen: String? = null
        var eligible = 0
        input.bufferedReader(StandardCharsets.UTF_8).use { r ->
            while (true) {
                val raw = r.readLine() ?: break
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (firstSeen == null) firstSeen = line
                if (line == exclude) continue
                eligible++
                if (rng.nextInt(eligible) == 0) chosen = line
            }
        }
        return chosen ?: firstSeen
    }

    @Throws(IOException::class)
    fun parse(input: InputStream): Array<String> = ArrayList<String>().apply {
        input.bufferedReader(StandardCharsets.UTF_8).use { r ->
            r.forEachLine { line -> line.trim().takeIf { it.isNotEmpty() }?.let(::add) }
        }
    }.toTypedArray()

    fun pickNextIndex(count: Int, previousIndex: Int, random: Random): Int = when {
        count <= 0 -> -1
        count == 1 -> 0
        previousIndex !in 0 until count -> random.nextInt(count)
        else -> random.nextInt(count - 1).let { if (it >= previousIndex) it + 1 else it }
    }
}
