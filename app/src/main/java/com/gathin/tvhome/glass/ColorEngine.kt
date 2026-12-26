package com.gathin.tvhome.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.Log
import com.gathin.tvhome.RustCore
import kotlin.math.roundToInt

/** Zero-churn color extraction & tone-mapping facade; heavy pixel analysis is owned exclusively by [RustCore]. */
internal object ColorEngine {
    private const val TAG = "ColorEngine"
    const val DEFAULT_WALLPAPER_ACCENT = 0xFF64D2FF.toInt()
    const val DEFAULT_ICON_FALLBACK = 0xFF6E6E73.toInt()
    const val DEFAULT_BANNER_FALLBACK = 0xFF444444.toInt()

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
        Color.colorToHSV(rawColor, hsv)
        clampAccentHsv(hsv, 0.55f, 0.82f, 0.88f)
        return Color.HSVToColor(hsv)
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

    private fun rasterizeIntoScratch(live: Drawable, size: Int, s: Scratch): Bitmap {
        val d = live.constantState?.newDrawable()?.mutate() ?: live
        s.savedBounds.set(d.bounds)
        val bmp = s.scratchBitmap(); val canvas = s.scratchCanvas()
        bmp.eraseColor(0)
        d.setBounds(0, 0, size, size); d.draw(canvas); d.bounds = s.savedBounds
        return bmp
    }
}
