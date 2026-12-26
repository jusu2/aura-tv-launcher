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
import android.os.SystemClock
import android.os.Trace
import android.text.style.ReplacementSpan
import com.gathin.tvhome.core.AppExecutors
import java.io.FileInputStream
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

/** Zero-churn system-stats reader on shared AppExecutors.io(): raw byte buffer, 0 BufferedReader, 0 idle UI wakeups. */
class SystemStatsMonitor(context: Context, private val listener: Listener) {
    fun interface Listener { fun onStatsUpdated(line: String) }

    private val appContext = context.applicationContext
    private val mainHandler = AppExecutors.main()
    private val worker = LatestTaskExecutor.on(AppExecutors.io())
    private val ioBuf = ByteArray(2048)
    private val statPair = LongArray(2)
    private val memPair = LongArray(2)
    private val nativeStats = LongArray(5)
    private val dataPath = Environment.getDataDirectory().absolutePath
    private val sb = StringBuilder(64)
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var cpuTotalPrev = -1L
    private var cpuIdlePrev = -1L
    private var procStatDead = false
    private var idlePrev = -1L
    private var wallPrev = -1L
    private var lastSmoothedCpu = -1
    private var lastEmittedCpu = Int.MIN_VALUE
    private var lastEmittedMemMb = -1L
    private var lastEmittedStorageTenth = -1L

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            val gen = generation
            worker.executeLatest {
                if (!running || gen != generation) return@executeLatest
                val line = readLineIfChanged()
                mainHandler.post {
                    if (running && gen == generation) {
                        if (line != null) listener.onStatsUpdated(line)
                        mainHandler.postDelayed(this, INTERVAL_MS)
                    }
                }
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        generation++
        cpuTotalPrev = -1; idlePrev = -1; procStatDead = false
        lastEmittedCpu = Int.MIN_VALUE; lastEmittedMemMb = -1L; lastEmittedStorageTenth = -1L
        mainHandler.removeCallbacks(pollTask)
        mainHandler.post(pollTask)
    }

    fun stop() {
        if (!running) return
        running = false
        generation++
        mainHandler.removeCallbacks(pollTask)
        worker.cancelPending()
    }

    /** Returns null when all numeric stats match the last emitted reading (0 String/UI churn while idle). */
    private fun readLineIfChanged(): String? {
        var cpu: Int
        var availMb: Long
        var freeBytes: Long
        if (RustCore.sampleSystemStats(dataPath, procStatDead, nativeStats)) {
            cpu = computeCpuFromNative(nativeStats)
            if (cpu < 0 && lastEmittedCpu == Int.MIN_VALUE) {
                try { Thread.sleep(120) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
                if (RustCore.sampleSystemStats(dataPath, procStatDead, nativeStats)) {
                    cpu = computeCpuFromNative(nativeStats)
                }
            }
            availMb = nativeStats[3]
            freeBytes = nativeStats[4]
        } else {
            cpu = readCpuPercent()
            if (cpu < 0 && lastEmittedCpu == Int.MIN_VALUE) {
                try { Thread.sleep(120) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
                cpu = readCpuPercent()
            }
            availMb = if (readMemAvailAndTotalMb(ioBuf, memPair)) memPair[0] else -1L
            freeBytes = Environment.getDataDirectory().freeSpace
        }
        if (cpu >= 0) lastSmoothedCpu = smoothCpu(lastSmoothedCpu, cpu)
        val storageTenth = if (freeBytes > 0) Math.round((freeBytes * 10.0) / (1024.0 * 1024.0 * 1024.0)) else -1L
        if (lastSmoothedCpu == lastEmittedCpu && availMb == lastEmittedMemMb && storageTenth == lastEmittedStorageTenth) {
            return null
        }
        lastEmittedCpu = lastSmoothedCpu; lastEmittedMemMb = availMb; lastEmittedStorageTenth = storageTenth
        val res = appContext.resources
        sb.setLength(0)
        if (lastSmoothedCpu >= 0) sb.append(res.getString(R.string.stats_cpu, lastSmoothedCpu))
        if (availMb >= 0) {
            if (sb.isNotEmpty()) sb.append("  ·  ")
            sb.append(res.getString(R.string.stats_memory, availMb))
        }
        if (freeBytes > 0) {
            if (sb.isNotEmpty()) sb.append("  ·  ")
            val gb = freeBytes / (1024.0 * 1024.0 * 1024.0)
            sb.append(res.getString(R.string.stats_storage, res.getString(if (gb >= 10) R.string.storage_gb_whole else R.string.storage_gb_decimal, gb)))
        }
        return StatsText.forLocale(sb.toString(), res.configuration.locales[0])
    }

    private fun computeCpuFromNative(stats: LongArray): Int = when (stats[0]) {
        RustCore.CPU_MODE_PROC_STAT -> {
            val total = stats[1]; val idleAll = stats[2]
            if (cpuTotalPrev < 0) { cpuTotalPrev = total; cpuIdlePrev = idleAll; -1 }
            else {
                val dt = total - cpuTotalPrev; val di = idleAll - cpuIdlePrev
                cpuTotalPrev = total; cpuIdlePrev = idleAll
                if (dt <= 0) -1 else Math.round((dt - di) * 100.0 / dt).toInt().coerceIn(0, 100)
            }
        }
        RustCore.CPU_MODE_CPUIDLE -> {
            procStatDead = true
            val cores = stats[1]; val idle = stats[2]
            val wall = SystemClock.elapsedRealtime() * 1000L
            if (cores <= 0) -1
            else if (idlePrev < 0) { idlePrev = idle; wallPrev = wall; -1 }
            else {
                val di = idle - idlePrev; val dw = (wall - wallPrev) * cores
                idlePrev = idle; wallPrev = wall
                if (dw <= 0) -1 else Math.round((dw - di) * 100.0 / dw).toInt().coerceIn(0, 100)
            }
        }
        else -> { procStatDead = true; -1 }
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
        val len = readBytes("/proc/stat", ioBuf)
        if (len <= 0 || !parseProcStatCpuBytes(ioBuf, len, statPair)) return CPU_UNREADABLE
        val total = statPair[0]; val idleAll = statPair[1]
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
                val n = readBytes("/sys/devices/system/cpu/cpu$i/cpuidle/state$s/time", ioBuf)
                val t = if (n > 0) parseAsciiLong(ioBuf, 0, n) else -1L
                if (t < 0) break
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
        private val MEM_TOTAL_PREFIX = "MemTotal:".toByteArray(Charsets.US_ASCII)
        private val MEM_AVAIL_PREFIX = "MemAvailable:".toByteArray(Charsets.US_ASCII)

        fun smoothCpu(previous: Int, sample: Int): Int =
            if (previous < 0) sample else Math.round(previous * 0.6f + sample * 0.4f)

        /** Zero-allocation ASCII parser for `/proc/stat` aggregate `cpu ...` line. */
        fun parseProcStatCpuLine(line: String?): LongArray? {
            if (line == null || !line.startsWith("cpu")) return null
            val n = line.length
            var i = 3
            while (i < n && line[i] > ' ') i++
            var total = 0L; var idle = 0L; var iowait = 0L; var field = 0
            while (i < n && field < 7) {
                while (i < n && line[i] <= ' ') i++
                if (i >= n) break
                var num = 0L; val start = i
                while (i < n && line[i] > ' ') {
                    val d = line[i] - '0'
                    if (d !in 0..9) return null
                    num = num * 10L + d; i++
                }
                if (i == start) break
                total += num
                if (field == 3) idle = num else if (field == 4) iowait = num
                field++
            }
            return if (field >= 4) longArrayOf(total, idle + iowait) else null
        }

        internal fun parseProcStatCpuBytes(buf: ByteArray, len: Int, out: LongArray): Boolean {
            if (len < 10 || buf[0] != 'c'.code.toByte() || buf[1] != 'p'.code.toByte() || buf[2] != 'u'.code.toByte()) return false
            var lineEnd = 0
            while (lineEnd < len && buf[lineEnd] != '\n'.code.toByte()) lineEnd++
            var i = 3
            while (i < lineEnd && buf[i] > ' '.code.toByte()) i++
            var total = 0L; var idle = 0L; var iowait = 0L; var field = 0
            while (i < lineEnd && field < 7) {
                while (i < lineEnd && buf[i] <= ' '.code.toByte()) i++
                if (i >= lineEnd) break
                var num = 0L; val start = i
                while (i < lineEnd && buf[i] > ' '.code.toByte()) {
                    val d = (buf[i].toInt() and 0xFF) - '0'.code
                    if (d !in 0..9) return false
                    num = num * 10L + d; i++
                }
                if (i == start) break
                total += num
                if (field == 3) idle = num else if (field == 4) iowait = num
                field++
            }
            if (field < 4) return false
            out[0] = total; out[1] = idle + iowait
            return true
        }

        private fun readMemAvailAndTotalMb(buf: ByteArray, out: LongArray): Boolean {
            val len = readBytes("/proc/meminfo", buf)
            if (len <= 0) return false
            var avail = -1L; var total = -1L; var pos = 0
            while (pos < len && (avail < 0 || total < 0)) {
                var end = pos
                while (end < len && buf[end] != '\n'.code.toByte()) end++
                if (total < 0 && matchesPrefix(buf, pos, end, MEM_TOTAL_PREFIX)) {
                    val kb = parseAsciiLong(buf, pos + MEM_TOTAL_PREFIX.size, end)
                    if (kb > 0) total = kb / 1024
                } else if (avail < 0 && matchesPrefix(buf, pos, end, MEM_AVAIL_PREFIX)) {
                    val kb = parseAsciiLong(buf, pos + MEM_AVAIL_PREFIX.size, end)
                    if (kb >= 0) avail = kb / 1024
                }
                pos = end + 1
            }
            if (avail < 0 || total <= 0) return false
            out[0] = avail; out[1] = total
            return true
        }

        private fun matchesPrefix(buf: ByteArray, start: Int, end: Int, prefix: ByteArray): Boolean {
            if (end - start < prefix.size) return false
            for (k in prefix.indices) if (buf[start + k] != prefix[k]) return false
            return true
        }

        private fun parseAsciiLong(buf: ByteArray, start: Int, end: Int): Long {
            var i = start
            while (i < end && buf[i] <= ' '.code.toByte()) i++
            if (i >= end) return -1L
            var num = 0L; val digitsStart = i
            while (i < end) {
                val d = (buf[i].toInt() and 0xFF) - '0'.code
                if (d !in 0..9) break
                num = num * 10L + d; i++
            }
            return if (i > digitsStart) num else -1L
        }

        private fun readBytes(path: String, buf: ByteArray): Int = runCatching {
            FileInputStream(path).use { input ->
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                total
            }
        }.getOrDefault(-1)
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
