package com.gathin.tvhome

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.Log
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.roundToInt

/** Zero-churn color extraction & tone-mapping engine reusing per-thread primitive scratch buffers. */
internal object ColorEngine {
    private const val TAG = "ColorEngine"
    const val DEFAULT_WALLPAPER_ACCENT = 0xFF64D2FF.toInt()
    const val DEFAULT_ICON_FALLBACK = 0xFF6E6E73.toInt()
    const val DEFAULT_BANNER_FALLBACK = 0xFF444444.toInt()
    private const val HUE_BINS = 12

    internal class Scratch {
        val hsv = FloatArray(3)
        val binWeight = FloatArray(HUE_BINS)
        val binR = FloatArray(HUE_BINS)
        val binG = FloatArray(HUE_BINS)
        val binB = FloatArray(HUE_BINS)
        val tile24 = IntArray(24 * 24)
        val tile12 = IntArray(12 * 12)
        val row48 = IntArray(48)
        val rowR = IntArray(48)
        val rowG = IntArray(48)
        val rowB = IntArray(48)
        val sortBuf = IntArray(48)
        private var rowSlice = IntArray(0)
        private var bmp12: Bitmap? = null
        private var canvas12: Canvas? = null
        private var bmp24: Bitmap? = null
        private var canvas24: Canvas? = null
        private var bmp48: Bitmap? = null
        private var canvas48: Canvas? = null
        fun ensureRowSlice(w: Int) = if (rowSlice.size < w) IntArray(w).also { rowSlice = it } else rowSlice
        fun resetBins() { binWeight.fill(0f); binR.fill(0f); binG.fill(0f); binB.fill(0f) }
        fun surface(size: Int): Pair<Bitmap, Canvas> = when (size) {
            12 -> (bmp12 ?: Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).also { bmp12 = it; canvas12 = Canvas(it) }) to canvas12!!
            24 -> (bmp24 ?: Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).also { bmp24 = it; canvas24 = Canvas(it) }) to canvas24!!
            else -> (bmp48 ?: Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).also { bmp48 = it; canvas48 = Canvas(it) }) to canvas48!!
        }
    }

    private val scratch = ThreadLocal.withInitial(::Scratch)

    fun extractWallpaperAccent(source: Bitmap?): Int {
        if (source == null || source.isRecycled) return DEFAULT_WALLPAPER_ACCENT
        var sw: Bitmap? = source; var recycle = false
        try {
            if (source.config == Bitmap.Config.HARDWARE) {
                sw = source.copy(Bitmap.Config.ARGB_8888, false) ?: return DEFAULT_WALLPAPER_ACCENT
                recycle = true
            }
            val srcW = sw!!.width; val srcH = sw.height
            if (srcW <= 0 || srcH <= 0) return DEFAULT_WALLPAPER_ACCENT
            val sampleW = maxOf(1, (srcW * 0.65f).toInt()); val sampleH = maxOf(1, (srcH * 0.55f).toInt())
            val s = scratch.get()!!.apply { resetBins() }
            val row = s.ensureRowSlice(sampleW)
            for (gy in 0 until 16) {
                val py = minOf(srcH - 1, sampleH * gy / 15)
                sw.getPixels(row, 0, sampleW, 0, py, sampleW, 1)
                for (gx in 0 until 24) {
                    val p = row[minOf(sampleW - 1, sampleW * gx / 23)]
                    if (Color.alpha(p) < 128) continue
                    Color.colorToHSV(p, s.hsv)
                    if (s.hsv[1] < 0.18f || s.hsv[2] < 0.18f || (s.hsv[2] > 0.94f && s.hsv[1] < 0.22f)) continue
                    accumulate(s, p, s.hsv[1] * s.hsv[1] * s.hsv[2])
                }
            }
            return pickHueBin(s, 0.6f)?.let(::tuneAccentForWallpaper) ?: DEFAULT_WALLPAPER_ACCENT
        } catch (t: Throwable) {
            Log.w(TAG, "extractWallpaperAccent error: ${t.message}", t); return DEFAULT_WALLPAPER_ACCENT
        } finally { if (recycle) sw?.recycle() }
    }

    fun extractDominantColor(live: Drawable?): Int {
        if (live == null) return DEFAULT_ICON_FALLBACK
        val s = scratch.get()!!.apply { resetBins() }
        rasterize(live, 24, s.tile24)
        for (p in s.tile24) {
            if (Color.alpha(p) < 128) continue
            Color.colorToHSV(p, s.hsv)
            if (s.hsv[1] < 0.3f || s.hsv[2] < 0.25f) continue
            accumulate(s, p, s.hsv[1] * s.hsv[2])
        }
        return pickHueBin(s, 24 * 24 * 0.03f) ?: DEFAULT_ICON_FALLBACK
    }

    fun extractVividColor(live: Drawable?): Int {
        if (live == null) return DEFAULT_BANNER_FALLBACK
        val s = scratch.get()!!
        rasterize(live, 12, s.tile12)
        var best = DEFAULT_BANNER_FALLBACK; var bestScore = -1f; var r = 0L; var g = 0L; var b = 0L
        for (p in s.tile12) {
            val pr = (p ushr 16) and 0xFF; val pg = (p ushr 8) and 0xFF; val pb = p and 0xFF
            r += pr; g += pg; b += pb
            val max = maxOf(pr, maxOf(pg, pb)); val min = minOf(pr, minOf(pg, pb))
            val score = (if (max == 0) 0f else (max - min) / max.toFloat()) * minOf(1f, (max / 255f) * 1.4f)
            if (score > bestScore) { bestScore = score; best = p }
        }
        if (bestScore < 0.25f) {
            val n = s.tile12.size
            Color.colorToHSV(Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt()), s.hsv)
            s.hsv[2] = maxOf(s.hsv[2], 0.55f)
            return Color.HSVToColor(s.hsv)
        }
        Color.colorToHSV(best, s.hsv)
        s.hsv[1] = minOf(1f, s.hsv[1] * 1.1f); s.hsv[2] = maxOf(0.5f, s.hsv[2])
        return Color.HSVToColor(s.hsv)
    }

    fun buildTileBackdrop(live: Drawable?, fallback: Int, iconShare: Float): IntArray {
        extractIconPlate(live, iconShare)?.let { return it }
        val hsv = scratch.get()!!.hsv
        Color.colorToHSV(fallback, hsv)
        if (hsv[0] in 42f..70f && hsv[1] > 0.3f) hsv[0] = 36f
        hsv[2] = minOf(hsv[2], 0.62f)
        val top = Color.HSVToColor(hsv)
        hsv[2] *= 0.6f
        return intArrayOf(top, Color.HSVToColor(hsv))
    }

    fun extractIconPlate(live: Drawable?, iconShare: Float): IntArray? {
        if (live == null) return null
        val n = 48
        val d = live.constantState?.newDrawable()?.mutate() ?: live
        val saved = Rect(d.bounds)
        val (bmp, canvas) = scratch.get()!!.surface(n)
        bmp.eraseColor(0)
        d.setBounds(0, 0, n, n); d.draw(canvas); d.bounds = saved
        var topRow = 7; var bottomRow = n - 8
        var a = plateColor(bmp, topRow, n); var b = plateColor(bmp, bottomRow, n)
        if (a == 0 && b != 0) { topRow = 10; a = plateColor(bmp, topRow, n) }
        else if (b == 0 && a != 0) { bottomRow = n - 11; b = plateColor(bmp, bottomRow, n) }
        if (a == 0 || b == 0) return null
        val margin = (1f - iconShare) / 2f
        val yA = margin + iconShare * topRow / n; val yB = margin + iconShare * bottomRow / n
        var t0 = -yA / (yB - yA); var t1 = (1f - yA) / (yB - yA)
        if (topRow != 7 || bottomRow != n - 8) { t0 = maxOf(-0.35f, t0); t1 = minOf(1.35f, t1) }
        return intArrayOf(mixRgb(a, b, t0), mixRgb(a, b, t1))
    }

    private fun plateColor(bmp: Bitmap, y: Int, n: Int): Int {
        val inset = minOf(y, n - 1 - y); val len = n - 2 * inset; val s = scratch.get()!!
        bmp.getPixels(s.row48, 0, len, inset, y, len, 1)
        return plateColor(s.row48, len, s)
    }

    fun plateColor(row: IntArray, len: Int, s: Scratch): Int {
        var opaque = 0
        for (i in 0 until len) {
            val p = row[i]; if (Color.alpha(p) < 240) continue
            s.rowR[opaque] = Color.red(p); s.rowG[opaque] = Color.green(p); s.rowB[opaque] = Color.blue(p); opaque++
        }
        if (opaque < len * 0.9f) return 0
        val mr = median(s.rowR, opaque, s.sortBuf); val mg = median(s.rowG, opaque, s.sortBuf); val mb = median(s.rowB, opaque, s.sortBuf)
        var sr = 0L; var sg = 0L; var sb = 0L; var close = 0
        for (i in 0 until opaque) {
            if (abs(s.rowR[i] - mr) + abs(s.rowG[i] - mg) + abs(s.rowB[i] - mb) >= 48) continue
            sr += s.rowR[i]; sg += s.rowG[i]; sb += s.rowB[i]; close++
        }
        return if (close < len * 0.7f) 0 else Color.rgb((sr / close).toInt(), (sg / close).toInt(), (sb / close).toInt())
    }

    fun tuneAccentForWallpaper(rawColor: Int) = tuneHsv(rawColor, 0.58f, 0.82f, 0.88f)
    fun tuneAccentForHeader(rawColor: Int) = if (rawColor == 0) 0 else tuneHsv(rawColor, 0.55f, 0.82f, 0.88f)
    fun clampAccentHsv(hsv: FloatArray, minSat: Float, maxSat: Float, minVal: Float) {
        hsv[1] = hsv[1].coerceIn(minSat, maxSat); hsv[2] = maxOf(minVal, hsv[2])
    }

    fun liftTowardsWhite(argb: Int, amount: Float): Int {
        val r = ((argb ushr 16) and 0xFF).let { it + ((255 - it) * amount).toInt() }
        val g = ((argb ushr 8) and 0xFF).let { it + ((255 - it) * amount).toInt() }
        val b = (argb and 0xFF).let { it + ((255 - it) * amount).toInt() }
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    fun mixRgb(a: Int, b: Int, t: Float): Int =
        0xFF000000.toInt() or
            (clampChannel(((a ushr 16) and 0xFF) + (((b ushr 16) and 0xFF) - ((a ushr 16) and 0xFF)) * t) shl 16) or
            (clampChannel(((a ushr 8) and 0xFF) + (((b ushr 8) and 0xFF) - ((a ushr 8) and 0xFF)) * t) shl 8) or
            clampChannel((a and 0xFF) + ((b and 0xFF) - (a and 0xFF)) * t)

    fun lerpArgb(start: Int, end: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun ch(shift: Int) = ((start ushr shift) and 0xFF).let { s -> s + ((((end ushr shift) and 0xFF) - s) * f).roundToInt() }
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    fun clampChannel(v: Float) = v.roundToInt().coerceIn(0, 255)

    private fun accumulate(s: Scratch, p: Int, w: Float) {
        val bin = ((s.hsv[0] / 30f).toInt() % HUE_BINS).coerceIn(0, HUE_BINS - 1)
        s.binWeight[bin] += w; s.binR[bin] += Color.red(p) * w; s.binG[bin] += Color.green(p) * w; s.binB[bin] += Color.blue(p) * w
    }

    private fun pickHueBin(s: Scratch, minWeight: Float): Int? {
        var best = 0
        for (i in 1 until HUE_BINS) if (s.binWeight[i] > s.binWeight[best]) best = i
        val w = s.binWeight[best]
        return if (w < minWeight) null else Color.rgb(clampChannel(s.binR[best] / w), clampChannel(s.binG[best] / w), clampChannel(s.binB[best] / w))
    }

    private fun tuneHsv(color: Int, minSat: Float, maxSat: Float, minVal: Float): Int {
        val hsv = scratch.get()!!.hsv; Color.colorToHSV(color, hsv); clampAccentHsv(hsv, minSat, maxSat, minVal)
        return Color.HSVToColor(hsv)
    }

    private fun rasterize(live: Drawable, size: Int, out: IntArray) {
        val d = live.constantState?.newDrawable()?.mutate() ?: live
        val saved = Rect(d.bounds)
        val (bmp, canvas) = scratch.get()!!.surface(size)
        bmp.eraseColor(0)
        d.setBounds(0, 0, size, size); d.draw(canvas); d.bounds = saved
        bmp.getPixels(out, 0, size, 0, 0, size, size)
    }

    private fun median(values: IntArray, count: Int, buf: IntArray): Int {
        System.arraycopy(values, 0, buf, 0, count); Arrays.sort(buf, 0, count); return buf[count / 2]
    }
}
