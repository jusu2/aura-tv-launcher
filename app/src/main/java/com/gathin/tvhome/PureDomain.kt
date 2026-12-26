@file:JvmName("PureDomain")

package com.gathin.tvhome

import android.content.Context
import android.content.res.Resources
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Calendar
import java.util.Locale
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** Time-of-day sky palette for the optional sunset backdrop. */
internal object Sky {
    data class Stop(val minute: Int, val top: Int, val mid: Int,
                    val bottom: Int, val sun: Int, val sunX: Float)
    data class Palette(val top: Int, val mid: Int, val bottom: Int,
                       val sun: Int, val sunX: Float)

    private const val NT = 0xFF04060E.toInt()
    private const val NM = 0xFF070C1A.toInt()
    private const val NB = 0xFF0B1326.toInt()
    const val REF_SUNRISE = 450
    const val REF_SUNSET = 1140

    private val STOPS = arrayOf(
        Stop(0, NT, NM, NB, 0, 0.30f),
        Stop(320, NT, NM, NB, 0, 0.30f),
        Stop(390, 0xFF160F2E.toInt(), 0xFF3B2352.toInt(), 0xFF8A4A6B.toInt(), 100, 0.24f),
        Stop(450, 0xFF12203F.toInt(), 0xFF5C3A63.toInt(), 0xFFD3674F.toInt(), 160, 0.30f),
        Stop(570, 0xFF0E1A33.toInt(), 0xFF1F3557.toInt(), 0xFF43648B.toInt(), 90, 0.38f),
        Stop(780, 0xFF0B1524.toInt(), 0xFF17304F.toInt(), 0xFF31587F.toInt(), 60, 0.50f),
        Stop(1020, 0xFF0D1526.toInt(), 0xFF20395C.toInt(), 0xFF4C5470.toInt(), 90, 0.62f),
        Stop(1140, 0xFF1B1030.toInt(), 0xFF6C2E52.toInt(), 0xFFE2704A.toInt(), 190, 0.76f),
        Stop(1185, 0xFF140C27.toInt(), 0xFF4A2049.toInt(), 0xFFA54A5C.toInt(), 130, 0.82f),
        Stop(1260, 0xFF0A0A1C.toInt(), 0xFF191230.toInt(), 0xFF3A1F49.toInt(), 60, 0.86f),
        Stop(1350, NT, NM, NB, 0, 0.30f),
        Stop(1440, NT, NM, NB, 0, 0.30f)
    )

    fun at(minuteOfDay: Int, sunrise: Int, sunset: Int): Palette {
        if (sunrise <= 0 || sunset >= 1440 || sunrise >= sunset) return at(minuteOfDay)
        val m = minuteOfDay.coerceIn(0, 1440)
        val ref = when {
            m < sunrise -> m * REF_SUNRISE / sunrise.toFloat()
            m < sunset -> REF_SUNRISE + (m - sunrise) * (REF_SUNSET - REF_SUNRISE) / (sunset - sunrise).toFloat()
            else -> REF_SUNSET + (m - sunset) * (1440 - REF_SUNSET) / (1440 - sunset).toFloat()
        }
        return at(ref.roundToInt())
    }

    fun at(minuteOfDay: Int): Palette {
        val m = minuteOfDay.coerceIn(0, 1440)
        var a = STOPS.first(); var b = STOPS.last()
        for (i in 0 until STOPS.lastIndex) if (m in STOPS[i].minute..STOPS[i + 1].minute) { a = STOPS[i]; b = STOPS[i + 1]; break }
        val t = if (b.minute == a.minute) 0f else (m - a.minute) / (b.minute - a.minute).toFloat()
        val f = t.coerceIn(0f, 1f)
        return Palette(lerpColor(a.top, b.top, f), lerpColor(a.mid, b.mid, f), lerpColor(a.bottom, b.bottom, f),
            (a.sun + (b.sun - a.sun) * f).roundToInt(), a.sunX + (b.sunX - a.sunX) * f)
    }

    fun minuteOfDay(hour: Int, minute: Int) = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59)
    fun lerpColor(from: Int, to: Int, t: Float) = ColorEngine.lerpArgb(from, to, t)
}

/** Lunisolar (Vietnamese / Chinese) calendar calculation without ICU. */
internal object Lunar {
    fun offsetFor(configured: Int, locale: Locale) =
        if (configured >= 0) configured else if (locale.language == "vi") 7 else 8

    fun today(res: Resources, utcOffset: Int): String {
        val c = Calendar.getInstance()
        val l = fromSolar(c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.MONTH) + 1, c.get(Calendar.YEAR), utcOffset.toDouble())
        val month = if (l[3] == 1) res.getString(R.string.lunar_month_leap, l[1]) else l[1].toString()
        val stems = res.getStringArray(R.array.lunar_stems); val branches = res.getStringArray(R.array.lunar_branches)
        val year = res.getString(R.string.lunar_year, stems[Math.floorMod(l[2] + 6, 10)], branches[Math.floorMod(l[2] + 8, 12)])
        return res.getString(R.string.lunar_date_format, l[0], month, year)
    }

    fun fromSolar(dd: Int, mm: Int, yy: Int, tz: Double): IntArray {
        RustCore.lunarFromSolar(dd, mm, yy, tz)?.let { return it }
        val day = jdFromDate(dd, mm, yy)
        var k = floor((day - 2415021.076998695) / 29.530588853).toInt() + 1
        var monthStart = newMoonDay(k, tz)
        while (monthStart > day) monthStart = newMoonDay(--k, tz)
        var a11 = lunarMonth11(yy, tz); var b11 = a11
        var lunarYear = if (a11 >= monthStart) { a11 = lunarMonth11(yy - 1, tz); yy } else { b11 = lunarMonth11(yy + 1, tz); yy + 1 }
        val lunarDay = (day - monthStart + 1).toInt()
        val diff = floor((monthStart - a11) / 29.0).toInt()
        var leap = 0; var lunarMonth = diff + 11
        if (b11 - a11 > 365) {
            val leapDiff = leapMonthOffset(a11, tz)
            if (diff >= leapDiff) { lunarMonth = diff + 10; if (diff == leapDiff) leap = 1 }
        }
        if (lunarMonth > 12) lunarMonth -= 12
        if (lunarMonth >= 11 && diff < 4) lunarYear -= 1
        return intArrayOf(lunarDay, lunarMonth, lunarYear, leap)
    }

    fun jdFromDate(dd: Int, mm: Int, yy: Int): Long {
        val a = (14 - mm) / 12; val y = (yy + 4800 - a).toLong(); val m = mm + 12 * a - 3
        val jd = dd + (153 * m + 2) / 5 + 365 * y + y / 4 - y / 100 + y / 400 - 32045
        return if (jd < 2299161) dd + (153 * m + 2) / 5 + 365 * y + y / 4 - 32083 else jd
    }

    fun newMoonDay(k: Int, tz: Double): Long {
        val t = k / 1236.85; val t2 = t * t; val t3 = t2 * t; val dr = PI / 180.0
        val jd1 = 2415020.75933 + 29.53058868 * k + 0.0001178 * t2 - 0.000000155 * t3 +
            0.00033 * sin((166.56 + 132.87 * t - 0.009173 * t2) * dr)
        val m = 359.2242 + 29.10535608 * k - 0.0000333 * t2 - 0.00000347 * t3
        val mpr = 306.0253 + 385.81691806 * k + 0.0107306 * t2 + 0.00001236 * t3
        val f = 21.2964 + 390.67050646 * k - 0.0016528 * t2 - 0.00000239 * t3
        var c1 = (0.1734 - 0.000393 * t) * sin(m * dr) + 0.0021 * sin(2 * dr * m)
        c1 = c1 - 0.4068 * sin(mpr * dr) + 0.0161 * sin(dr * 2 * mpr) - 0.0004 * sin(dr * 3 * mpr)
        c1 = c1 + 0.0104 * sin(dr * 2 * f) - 0.0051 * sin(dr * (m + mpr)) - 0.0074 * sin(dr * (m - mpr)) + 0.0004 * sin(dr * (2 * f + m))
        c1 = c1 - 0.0004 * sin(dr * (2 * f - m)) - 0.0006 * sin(dr * (2 * f + mpr)) + 0.0010 * sin(dr * (2 * f - mpr)) + 0.0005 * sin(dr * (2 * mpr + m))
        val dt = if (t < -11) 0.001 + 0.000839 * t + 0.0002261 * t2 - 0.00000845 * t3 - 0.000000081 * t * t3
        else -0.000278 + 0.000265 * t + 0.000262 * t2
        return floor(jd1 + c1 - dt + 0.5 + tz / 24).toLong()
    }

    fun sunLongitude(jdn: Long, tz: Double): Int {
        val t = (jdn - 2451545.5 - tz / 24) / 36525; val t2 = t * t; val dr = PI / 180.0
        val m = 357.52910 + 35999.05030 * t - 0.0001559 * t2 - 0.00000048 * t * t2
        val l0 = 280.46645 + 36000.76983 * t + 0.0003032 * t2
        val dl = (1.914600 - 0.004817 * t - 0.000014 * t2) * sin(dr * m) +
            (0.019993 - 0.000101 * t) * sin(dr * 2 * m) + 0.000290 * sin(dr * 3 * m)
        var l = (l0 + dl) * dr; l -= PI * 2 * floor(l / (PI * 2))
        return floor(l / PI * 6).toInt()
    }

    fun lunarMonth11(yy: Int, tz: Double): Long {
        val k = floor((jdFromDate(31, 12, yy) - 2415021) / 29.530588853).toInt()
        val nm = newMoonDay(k, tz)
        return if (sunLongitude(nm, tz) >= 9) newMoonDay(k - 1, tz) else nm
    }

    fun leapMonthOffset(a11: Long, tz: Double): Int {
        val k = floor((a11 - 2415021.076998695) / 29.530588853 + 0.5).toInt()
        var i = 1; var arc = sunLongitude(newMoonDay(k + i, tz), tz); var last: Int
        do { last = arc; i++; arc = sunLongitude(newMoonDay(k + i, tz), tz) } while (arc != last && i < 14)
        return i - 1
    }
}

/** Persistent user tile ordering stored atomically in order.txt. */
internal class Order constructor(
    val dock: String, keys: List<String>, val docked: Int = -1
) {
    val keys = keys.toList()

    companion object {
        private const val TAG = "TvHome.Order"
        const val FILE_NAME = "order.txt"
        private const val MAGIC = "tvhome-order 1"
        private const val DOCK = "dock "
        private const val DOCKED = "docked "

        fun dockKey(dockApps: List<String>) = dockApps.joinToString(",")
        fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)

        fun encode(order: Order) = buildString {
            append(MAGIC).append('\n').append(DOCK).append(order.dock).append('\n')
            if (order.docked >= 0) append(DOCKED).append(order.docked).append('\n')
            for (k in order.keys) append(k).append('\n')
        }

        fun decode(text: String?): Order? {
            if (text == null) return null
            val lines = text.split("\n")
            if (lines.size < 2 || lines[0] != MAGIC || !lines[1].startsWith(DOCK)) return null
            var docked = -1; var first = 2
            if (lines.size > 2 && lines[2].startsWith(DOCKED)) {
                docked = lines[2].substring(DOCKED.length).toIntOrNull()?.takeIf { it >= 0 } ?: return null
                first = 3
            }
            val keys = ArrayList<String>()
            val seen = HashSet<String>()
            for (i in first until lines.size) {
                val k = lines[i]
                if (k.isEmpty()) { if (i == lines.lastIndex) break else return null }
                if (!seen.add(k)) return null
                keys.add(k)
            }
            return if (docked > keys.size) null else Order(lines[1].substring(DOCK.length), keys, docked)
        }

        fun ranks(order: Order?, dockApps: List<String>): Map<String, Int> =
            if (order == null || order.dock != dockKey(dockApps)) emptyMap()
            else order.keys.withIndex().associate { (i, k) -> k to i }

        fun docked(order: Order?, dockApps: List<String>) =
            if (order == null || order.dock != dockKey(dockApps)) -1 else order.docked

        fun compare(ranks: Map<String, Int>, keyA: String?, keyB: String?): Int {
            val a = ranks[keyA]; val b = ranks[keyB]
            return when { a == null && b == null -> 0; a == null -> 1; b == null -> -1; else -> a.compareTo(b) }
        }

        fun load(file: File): Order? {
            if (!file.exists()) return null
            return try {
                decode(String(AtomicFile(file).readFully(), StandardCharsets.UTF_8))
                    .also { if (it == null) Log.w(TAG, "${file.name} is not valid; ignored") }
            } catch (e: IOException) { Log.w(TAG, "cannot read ${file.name}: $e"); null }
        }

        fun save(file: File, order: Order): Boolean {
            val af = AtomicFile(file); var out: FileOutputStream? = null
            return try {
                out = af.startWrite(); out.write(encode(order).toByteArray(StandardCharsets.UTF_8))
                af.finishWrite(out); true
            } catch (e: IOException) { Log.w(TAG, "cannot write ${file.name}: $e"); out?.let(af::failWrite); false }
        }
    }
}
