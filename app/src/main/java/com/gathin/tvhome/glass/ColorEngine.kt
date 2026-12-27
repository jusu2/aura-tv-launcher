package com.gathin.tvhome.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.Log
import com.gathin.tvhome.RustCore
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Per-region background tone extracted from active wallpaper for Apple-grade adaptive typography contrast:
 * - Clean uniform bright regions (sunlit wheat, cloudless sky, open snowfield: high luma AND low dark-pixel ratio)
 *   flip to Deep Harmonic Ink with a soft frost halo.
 * - Busy high-contrast bright scenes (e.g. white snow with dark birch tree trunks) stay Crisp Porcelain White
 *   over a smooth atmospheric scrim so dark contours never swallow the clock digits.
 */
internal data class WallpaperTone(
    val accent: Int,
    val topLuminance: Float,
    val heroLuminance: Float,
    val topDarkFraction: Float = 0f,
    val heroDarkFraction: Float = 0f,
    val bottomLuminance: Float = heroLuminance,
    val bottomDarkFraction: Float = heroDarkFraction
) {
    val isBrightTop: Boolean get() = topLuminance >= BRIGHT_THRESHOLD && topDarkFraction <= MAX_DARK_FRACTION_FOR_INK
    val isBrightHero: Boolean get() = heroLuminance >= BRIGHT_THRESHOLD && heroDarkFraction <= MAX_DARK_FRACTION_FOR_INK
    val isBrightBottom: Boolean get() = bottomLuminance >= BRIGHT_THRESHOLD && bottomDarkFraction <= MAX_DARK_FRACTION_FOR_INK
    val isMixedBrightTop: Boolean get() = !isBrightTop && topLuminance >= MIXED_BRIGHT_THRESHOLD

    companion object {
        const val BRIGHT_THRESHOLD = 0.60f
        const val MIXED_BRIGHT_THRESHOLD = 0.44f
        const val MAX_DARK_FRACTION_FOR_INK = 0.16f
        val NEUTRAL_DARK = WallpaperTone(0, 0f, 0f, 1f, 1f, 0f, 1f)

        /** Computes effective on-screen luminance after applying a `0..100%` black SRC_OVER wallpaper dim filter. */
        fun effectiveLuminance(rawLuminance: Float, dimPercent: Int): Float {
            val keep = 1f - (dimPercent.coerceIn(0, 100) / 100f)
            return (rawLuminance.coerceIn(0f, 1f) * keep).coerceIn(0f, 1f)
        }
    }
}

/** Zero-churn color extraction & tone-mapping facade; heavy pixel analysis is owned exclusively by [RustCore]. */
internal object ColorEngine {
    private const val TAG = "ColorEngine"
    const val DEFAULT_WALLPAPER_ACCENT = 0xFF64D2FF.toInt()
    const val DEFAULT_ICON_FALLBACK = 0xFF6E6E73.toInt()
    const val DEFAULT_BANNER_FALLBACK = 0xFF444444.toInt()

    // 5 KiB static IEC 61966-2-1 sRGB <-> Linear RGB LUTs (12-bit linear precision guarantees exact 0-error 0..255 round-trip).
    private const val LINEAR_MAX = 4095
    private val SRGB_TO_LINEAR = IntArray(256) { i ->
        val s = i / 255.0
        val lin = if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        (lin * LINEAR_MAX).roundToInt().coerceIn(0, LINEAR_MAX)
    }
    private val LINEAR_TO_SRGB = ByteArray(LINEAR_MAX + 1) { i ->
        val lin = i / LINEAR_MAX.toDouble()
        val s = if (lin <= 0.0031308) lin * 12.92 else 1.055 * lin.pow(1.0 / 2.4) - 0.055
        (s * 255.0).roundToInt().coerceIn(0, 255).toByte()
    }

    private class Scratch {
        val hsv = FloatArray(3)
        val savedBounds = Rect()
        private var bmp48: Bitmap? = null
        private var canvas48: Canvas? = null
        fun scratchBitmap(): Bitmap = bmp48 ?: Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).also { bmp48 = it; canvas48 = Canvas(it) }
        fun scratchCanvas(): Canvas { scratchBitmap(); return canvas48!! }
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
            val target = sw ?: return DEFAULT_WALLPAPER_ACCENT
            if (target.width <= 0 || target.height <= 0) return DEFAULT_WALLPAPER_ACCENT
            return RustCore.extractWallpaperAccent(target) ?: DEFAULT_WALLPAPER_ACCENT
        } catch (t: Throwable) {
            Log.w(TAG, "extractWallpaperAccent error: ${t.message}", t)
            return DEFAULT_WALLPAPER_ACCENT
        } finally { if (recycle) sw?.recycle() }
    }

    /**
     * Analyzes wallpaper accent + effective on-screen Rec.709 luminance (accounting for [dimPercent]) across 3 bands:
     * - Top header band (`y: 0..30%, x: 0..58%`)
     * - Middle-left hero shelf band (`y: 34..68%, x: 0..56%`)
     * - Bottom grid & caption band (`y: 66..96%, x: 0..100%`)
     */
    fun analyzeWallpaperTone(source: Bitmap?, dimPercent: Int = 0): WallpaperTone {
        if (source == null || source.isRecycled || source.width <= 0 || source.height <= 0) {
            return WallpaperTone.NEUTRAL_DARK
        }
        var sw: Bitmap? = source; var recycle = false
        try {
            if (source.config == Bitmap.Config.HARDWARE) {
                sw = source.copy(Bitmap.Config.ARGB_8888, false) ?: return WallpaperTone.NEUTRAL_DARK
                recycle = true
            }
            val bmp = sw ?: return WallpaperTone.NEUTRAL_DARK
            val accent = RustCore.extractWallpaperAccent(bmp) ?: DEFAULT_WALLPAPER_ACCENT
            val w = bmp.width; val h = bmp.height
            val stepX = maxOf(1, w / 24)
            val stepY = maxOf(1, h / 18)
            val topEnd = maxOf(1, (h * 0.30f).roundToInt())
            val topClockRight = maxOf(1, (w * 0.58f).roundToInt().coerceAtMost(w))
            val heroStart = (h * 0.34f).roundToInt().coerceIn(0, h - 1)
            val heroEnd = maxOf(heroStart + 1, (h * 0.68f).roundToInt().coerceAtMost(h))
            val heroRight = maxOf(1, (w * 0.56f).roundToInt().coerceAtMost(w))
            val bottomStart = (h * 0.66f).roundToInt().coerceIn(0, h - 1)
            val bottomEnd = maxOf(bottomStart + 1, (h * 0.96f).roundToInt().coerceAtMost(h))
            val keepQ8 = ((100 - dimPercent.coerceIn(0, 100)) * 256) / 100

            val topStats = sampleRegionTone(bmp, 0, 0, topClockRight, topEnd, stepX, stepY, keepQ8)
            val heroStats = sampleRegionTone(bmp, 0, heroStart, heroRight, heroEnd, stepX, stepY, keepQ8)
            val botStats = sampleRegionTone(bmp, 0, bottomStart, w, bottomEnd, stepX, stepY, keepQ8)
            return WallpaperTone(
                accent = accent,
                topLuminance = topStats[0],
                heroLuminance = heroStats[0],
                topDarkFraction = topStats[1],
                heroDarkFraction = heroStats[1],
                bottomLuminance = botStats[0],
                bottomDarkFraction = botStats[1]
            )
        } catch (t: Throwable) {
            Log.w(TAG, "analyzeWallpaperTone error: ${t.message}", t)
            return WallpaperTone.NEUTRAL_DARK
        } finally {
            if (recycle) sw?.recycle()
        }
    }

    /** Returns `[effectiveMeanLuminance, effectiveDarkPixelFraction]` for the given region in one pass. */
    private fun sampleRegionTone(
        bmp: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        stepX: Int,
        stepY: Int,
        keepQ8: Int
    ): FloatArray {
        var sum = 0L; var count = 0; var darkCount = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val p = bmp.getPixel(x, y)
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val rawLuma = (54 * r + 183 * g + 19 * b) shr 8
                val effLuma = (rawLuma * keepQ8) shr 8
                sum += effLuma
                if (effLuma < 96) darkCount++
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) {
            floatArrayOf((sum.toFloat() / (count * 255f)).coerceIn(0f, 1f), darkCount.toFloat() / count)
        } else floatArrayOf(0f, 1f)
    }

    /** Derives a rich WCAG-AAA deep editorial ink harmonized with the wallpaper's hue for bright scenes. */
    fun deepHarmonicInk(accent: Int): Int {
        if (accent == 0) return 0xFF141820.toInt()
        val hsv = scratch.get()!!.hsv
        rgbToHsv(accent, hsv)
        hsv[1] = (hsv[1] * 0.42f).coerceIn(0.14f, 0.36f)
        hsv[2] = 0.13f
        return hsvToRgb(hsv[0], hsv[1], hsv[2])
    }

    /** Produces a luminous porcelain tint harmonized with the wallpaper's accent for dark scenes. */
    fun luminousHarmonicTint(accent: Int, strength: Float): Int {
        if (accent == 0) return 0xFFFFFFFF.toInt()
        val hsv = scratch.get()!!.hsv
        rgbToHsv(accent, hsv)
        hsv[1] = hsv[1].coerceIn(0.45f, 0.85f)
        hsv[2] = maxOf(0.92f, hsv[2])
        val vivid = hsvToRgb(hsv[0], hsv[1], hsv[2])
        return mixRgb(0xFFFFFFFF.toInt(), vivid, strength.coerceIn(0f, 1f))
    }

    private fun rgbToHsv(argb: Int, out: FloatArray) {
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = maxOf(r, maxOf(g, b))
        val minC = minOf(r, minOf(g, b))
        val delta = maxC - minC
        val h = when {
            delta <= 1e-6f -> 0f
            maxC == r -> 60f * (((g - b) / delta) % 6f)
            maxC == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }
        out[0] = if (h < 0f) h + 360f else h
        out[1] = if (maxC <= 1e-6f) 0f else delta / maxC
        out[2] = maxC
    }

    private fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val hue = ((h % 360f) + 360f) % 360f
        val c = v * s
        val x = c * (1f - kotlin.math.abs((hue / 60f) % 2f - 1f))
        val m = v - c
        val rf: Float; val gf: Float; val bf: Float
        when {
            hue < 60f -> { rf = c; gf = x; bf = 0f }
            hue < 120f -> { rf = x; gf = c; bf = 0f }
            hue < 180f -> { rf = 0f; gf = c; bf = x }
            hue < 240f -> { rf = 0f; gf = x; bf = c }
            hue < 300f -> { rf = x; gf = 0f; bf = c }
            else -> { rf = c; gf = 0f; bf = x }
        }
        val r = ((rf + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((gf + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((bf + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun withAlpha(argb: Int, alpha: Int): Int =
        ((alpha.coerceIn(0, 255)) shl 24) or (argb and 0x00FFFFFF)

    fun extractDominantColor(live: Drawable?): Int {
        if (live == null) return DEFAULT_ICON_FALLBACK
        val bmp = rasterizeIntoScratch(live, 24, scratch.get()!!)
        return RustCore.extractDominantColor(bmp, 24) ?: DEFAULT_ICON_FALLBACK
    }

    fun extractVividColor(live: Drawable?): Int {
        if (live == null) return DEFAULT_BANNER_FALLBACK
        val bmp = rasterizeIntoScratch(live, 12, scratch.get()!!)
        return RustCore.extractVividColor(bmp, 12) ?: DEFAULT_BANNER_FALLBACK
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
        val bmp = rasterizeIntoScratch(live, 48, scratch.get()!!)
        val packed = RustCore.extractIconPlatePacked(bmp, iconShare) ?: return null
        if (packed == 0L) return null
        return intArrayOf((packed ushr 32).toInt(), (packed and 0xFFFF_FFFFL).toInt())
    }

    fun tuneAccentForHeader(rawColor: Int): Int {
        if (rawColor == 0) return 0
        val hsv = scratch.get()!!.hsv
        rgbToHsv(rawColor, hsv)
        clampAccentHsv(hsv, 0.55f, 0.82f, 0.88f)
        return hsvToRgb(hsv[0], hsv[1], hsv[2])
    }

    fun clampAccentHsv(hsv: FloatArray, minSat: Float, maxSat: Float, minVal: Float) {
        hsv[1] = hsv[1].coerceIn(minSat, maxSat); hsv[2] = maxOf(minVal, hsv[2])
    }

    fun liftTowardsWhite(argb: Int, amount: Float): Int {
        val r = ((argb ushr 16) and 0xFF).let { it + ((255 - it) * amount).toInt() }
        val g = ((argb ushr 8) and 0xFF).let { it + ((255 - it) * amount).toInt() }
        val b = (argb and 0xFF).let { it + ((255 - it) * amount).toInt() }
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    /** Physically linear RGB blend (0-float, 0-alloc via static LUT) supporting clamped extrapolation. */
    fun mixRgb(a: Int, b: Int, t: Float): Int {
        if (t == 0f) return 0xFF000000.toInt() or (a and 0xFFFFFF)
        if (t == 1f) return 0xFF000000.toInt() or (b and 0xFFFFFF)
        val r = mixLinearChannel((a ushr 16) and 0xFF, (b ushr 16) and 0xFF, t)
        val g = mixLinearChannel((a ushr 8) and 0xFF, (b ushr 8) and 0xFF, t)
        val bl = mixLinearChannel(a and 0xFF, b and 0xFF, t)
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or bl
    }

    /**
     * Optical ARGB interpolation: alpha blends linearly in [0..255], while RGB blends in Linear RGB
     * via a 5 KiB LUT so transitions across complementary hues stay luminous instead of greying out.
     */
    fun lerpArgb(start: Int, end: Int, fraction: Float): Int {
        if (fraction <= 0f) return start
        if (fraction >= 1f) return end
        if (start == end) return start
        val w = (fraction * 65536f + 0.5f).toInt()
        val sa = (start ushr 24) and 0xFF
        val ea = (end ushr 24) and 0xFF
        val a = sa + (((ea - sa) * w + 32768) shr 16)
        val r = lerpLinearChannel((start ushr 16) and 0xFF, (end ushr 16) and 0xFF, w)
        val g = lerpLinearChannel((start ushr 8) and 0xFF, (end ushr 8) and 0xFF, w)
        val bl = lerpLinearChannel(start and 0xFF, end and 0xFF, w)
        return (a shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun lerpLinearChannel(s: Int, e: Int, wQ16: Int): Int {
        if (s == e) return s
        val sl = SRGB_TO_LINEAR[s]
        val el = SRGB_TO_LINEAR[e]
        val lin = sl + (((el - sl) * wQ16 + 32768) shr 16)
        return LINEAR_TO_SRGB[lin].toInt() and 0xFF
    }

    private fun mixLinearChannel(s: Int, e: Int, t: Float): Int {
        if (s == e) return s
        val sl = SRGB_TO_LINEAR[s]
        val el = SRGB_TO_LINEAR[e]
        val lin = (sl + (el - sl) * t).roundToInt().coerceIn(0, LINEAR_MAX)
        return LINEAR_TO_SRGB[lin].toInt() and 0xFF
    }

    fun clampChannel(v: Float) = v.roundToInt().coerceIn(0, 255)

    private fun rasterizeIntoScratch(live: Drawable, size: Int, s: Scratch): Bitmap {
        val d = live.constantState?.newDrawable()?.mutate() ?: live
        s.savedBounds.set(d.bounds)
        val bmp = s.scratchBitmap(); val canvas = s.scratchCanvas()
        bmp.eraseColor(0)
        d.setBounds(0, 0, size, size); d.draw(canvas); d.bounds = s.savedBounds
        return bmp
    }
}
