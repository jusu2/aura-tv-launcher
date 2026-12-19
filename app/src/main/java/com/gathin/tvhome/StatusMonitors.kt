package com.gathin.tvhome

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.text.style.ReplacementSpan
import java.io.BufferedReader
import java.io.FileReader
import java.util.Locale

/** Isolates complete numeric measurements in Hebrew stats strings on TV renderers. */
object StatsText {
    private val MEASUREMENT = Regex("[0-9]+(?:[.,][0-9]+)?(?:\\s*/\\s*[0-9]+(?:[.,][0-9]+)?)?(?:\\s+(?:MB|GB)|%)")

    fun forLocale(text: String, locale: Locale): String {
        if (locale.language != "he" && locale.language != "iw") return text
        val isolated = MEASUREMENT.replace(text) { "\u200E\u202A${it.value}\u202C\u200E" }
        return "\u200F" + isolated.replace("  ·  ", "\u200F  ·  \u200F")
    }
}

/** Background system-stats reader (/proc/stat, cpuidle, /proc/meminfo, free storage) with EMA CPU smoothing. */
class SystemStatsMonitor(context: Context, private val listener: Listener) {
    fun interface Listener { fun onStatsUpdated(line: String) }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    @Volatile private var bgHandler: Handler? = null
    private var cpuTotalPrev = -1L
    private var cpuIdlePrev = -1L
    private var procStatDead = false
    private var idlePrev = -1L
    private var wallPrev = -1L
    private var lastSmoothedCpu = -1

    fun start() {
        if (thread != null) return
        cpuTotalPrev = -1; idlePrev = -1; procStatDead = false
        val t = HandlerThread("stats", Process.THREAD_PRIORITY_BACKGROUND).also { it.start(); thread = it }
        val bg = Handler(t.looper).also { bgHandler = it }
        bg.post(object : Runnable {
            override fun run() {
                if (bgHandler !== bg) return
                val line = readLine()
                mainHandler.post { if (bgHandler === bg) listener.onStatsUpdated(line) }
                if (bgHandler === bg) bg.postDelayed(this, INTERVAL_MS)
            }
        })
    }

    fun stop() {
        val t = thread ?: return
        bgHandler?.removeCallbacksAndMessages(null)
        t.quit(); thread = null; bgHandler = null
    }

    private fun readLine(): String {
        var cpu = readCpuPercent()
        if (cpu < 0) {
            try { Thread.sleep(150) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return "" }
            cpu = readCpuPercent()
        }
        if (cpu >= 0) lastSmoothedCpu = smoothCpu(lastSmoothedCpu, cpu)
        val res = appContext.resources
        val parts = ArrayList<String>(3)
        if (lastSmoothedCpu >= 0) parts.add(res.getString(R.string.stats_cpu, lastSmoothedCpu))
        memUsedOfTotalMb()?.let { parts.add(res.getString(R.string.stats_memory, it[0])) }
        val freeBytes = Environment.getDataDirectory().freeSpace
        if (freeBytes > 0) {
            val gb = freeBytes / (1024.0 * 1024.0 * 1024.0)
            parts.add(res.getString(R.string.stats_storage, res.getString(if (gb >= 10) R.string.storage_gb_whole else R.string.storage_gb_decimal, gb)))
        }
        return StatsText.forLocale(parts.joinToString("  ·  "), res.configuration.locales[0])
    }

    private fun readCpuPercent(): Int {
        if (!procStatDead) {
            val v = cpuFromProcStat()
            if (v != CPU_UNREADABLE) return v
            procStatDead = true; idlePrev = -1
        }
        return cpuFromIdle()
    }

    private fun cpuFromProcStat(): Int {
        val sample = parseProcStatCpuLine(readFirstLine("/proc/stat")) ?: return CPU_UNREADABLE
        val (total, idleAll) = sample[0] to sample[1]
        if (cpuTotalPrev < 0) { cpuTotalPrev = total; cpuIdlePrev = idleAll; return -1 }
        val dt = total - cpuTotalPrev; val di = idleAll - cpuIdlePrev
        cpuTotalPrev = total; cpuIdlePrev = idleAll
        return if (dt <= 0) -1 else Math.round((dt - di) * 100.0 / dt).toInt().coerceIn(0, 100)
    }

    private fun cpuFromIdle(): Int {
        var idle = 0L; var cores = 0
        for (i in 0 until 8) {
            var any = false
            for (s in 0 until 8) {
                val t = readFirstLine("/sys/devices/system/cpu/cpu$i/cpuidle/state$s/time")?.trim()?.toLongOrNull() ?: break
                idle += t; any = true
            }
            if (!any) break
            cores++
        }
        if (cores == 0) return -1
        val wall = SystemClock.elapsedRealtime() * 1000L
        if (idlePrev < 0) { idlePrev = idle; wallPrev = wall; return -1 }
        val di = idle - idlePrev; val dw = (wall - wallPrev) * cores
        idlePrev = idle; wallPrev = wall
        return if (dw <= 0) -1 else Math.round((dw - di) * 100.0 / dw).toInt().coerceIn(0, 100)
    }

    companion object {
        const val INTERVAL_MS = 10_000L
        private const val CPU_UNREADABLE = -2

        fun smoothCpu(previous: Int, sample: Int): Int =
            if (previous < 0) sample else Math.round(previous * 0.6f + sample * 0.4f)

        fun parseProcStatCpuLine(line: String?): LongArray? {
            if (line == null || !line.startsWith("cpu")) return null
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 5) return null
            return try {
                val nums = LongArray(minOf(8, t.size) - 1) { t[it + 1].toLong() }
                val idleAll = nums[3] + (if (nums.size > 4) nums[4] else 0L)
                longArrayOf(nums.sum(), idleAll)
            } catch (_: NumberFormatException) { null }
        }

        private fun memUsedOfTotalMb(): LongArray? {
            var avail = -1L; var total = -1L
            runCatching {
                BufferedReader(FileReader("/proc/meminfo")).use { r ->
                    r.forEachLine { l ->
                        when {
                            l.startsWith("MemAvailable:") -> l.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()?.let { avail = it / 1024 }
                            l.startsWith("MemTotal:") -> l.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()?.let { total = it / 1024 }
                        }
                    }
                }
            }
            return if (avail >= 0 && total > 0) longArrayOf(avail, total) else null
        }

        private fun readFirstLine(path: String): String? =
            runCatching { BufferedReader(FileReader(path)).use { it.readLine() } }.getOrNull()
    }
}

/** Green/red VPN status capsule span and standalone VPN pill styling. */
class VpnBadge(lock: Drawable?, private val density: Float) : ReplacementSpan() {
    private val fill = if (lock != null) GREEN else RED
    private val ink = if (lock != null) INK else INK_OFF
    private val lock = lock?.mutate()?.apply { setTint(ink) }
    private val rect = RectF()

    private fun textSize(p: Paint) = p.textSize * 0.78f
    private fun lockSize(p: Paint) = if (lock != null) p.textSize * 0.8f else 0f
    private fun lockGap() = if (lock != null) 4 * density else 2 * density

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val old = paint.textSize
        paint.textSize = textSize(paint)
        val w = paint.measureText(text, start, end)
        paint.textSize = old
        return (8 * density + 7 * density + lockSize(paint) + lockGap() + w + 9 * density).toInt()
    }

    override fun draw(c: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val base = paint.textSize; val lockPx = lockSize(paint)
        val h = base * 1.3f; val cy = (top + bottom) / 2f; val left = x + 8 * density
        rect.set(left, cy - h / 2f, x + getSize(paint, text, start, end, null), cy + h / 2f)
        val oldColor = paint.color
        paint.color = fill; c.drawRoundRect(rect, h / 2f, h / 2f, paint)
        val lx = (left + 7 * density).toInt()
        lock?.apply { setBounds(lx, (cy - lockPx / 2f).toInt(), (lx + lockPx).toInt(), (cy + lockPx / 2f).toInt()); draw(c) }
        paint.color = ink; paint.textSize = textSize(paint)
        val fm = paint.fontMetrics
        c.drawText(text ?: "", start, end, lx + lockPx + lockGap(), cy - (fm.ascent + fm.descent) / 2f, paint)
        paint.textSize = base; paint.color = oldColor
    }

    companion object {
        private const val GREEN = 0xFF30D158.toInt()
        const val INK = 0xFF06290F.toInt()
        private const val RED = 0xFFFF453A.toInt()
        const val INK_OFF = 0xFFFFFFFF.toInt()
        const val PILL_HIDDEN = 0
        const val PILL_UP = 1
        const val PILL_OFF = 2

        fun pillState(vpnUp: Boolean, vpnAppInstalled: Boolean): Int =
            if (vpnUp) PILL_UP else if (vpnAppInstalled) PILL_OFF else PILL_HIDDEN

        fun pillBackground(up: Boolean, density: Float): StateListDrawable {
            fun shape() = GradientDrawable().apply { setColor(if (up) GREEN else RED); cornerRadius = 21 * density }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), shape().apply { setStroke(Math.round(3 * density), 0xFFFFFFFF.toInt()) })
                addState(IntArray(0), shape())
            }
        }
    }
}

/** Worker-thread connectivity snapshot holding zero View or Activity references. */
class NetworkStatus private constructor(
    val vpn: Boolean,
    val online: Boolean,
    val validated: Boolean,
    val ethernet: Boolean,
    val ssid: String?,
    val signal: Int
) {
    companion object {
        fun read(context: Context): NetworkStatus {
            Trace.beginSection("Aura.network.query")
            var vpn = false; var online = false; var validated = false; var ethernet = false
            var ssid: String? = null; var signal = 0
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                var wifi = false
                @Suppress("DEPRECATION")
                cm?.allNetworks?.forEach { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@forEach
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) { vpn = true; return@forEach }
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@forEach
                    online = true
                    validated = validated || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ethernet = ethernet || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    wifi = wifi || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }
                when {
                    !online -> vpn = false
                    ethernet -> signal = 4
                    wifi -> {
                        @Suppress("DEPRECATION")
                        val info = context.getSystemService(WifiManager::class.java)?.connectionInfo
                        @Suppress("DEPRECATION")
                        signal = if (info == null) 3 else WifiManager.calculateSignalLevel(info.rssi, 5).coerceIn(1, 4)
                        val name = info?.ssid?.replace("\"", "")?.trim()
                        if (!name.isNullOrEmpty() && "unknown" !in name && name != "0x") ssid = name
                    }
                }
            } catch (_: RuntimeException) {
            } finally { Trace.endSection() }
            return NetworkStatus(vpn, online, validated, ethernet, ssid, signal)
        }
    }
}
