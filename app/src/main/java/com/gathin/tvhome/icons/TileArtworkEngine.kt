package com.gathin.tvhome.icons

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.DisplayMetrics
import com.gathin.tvhome.AppCustomizationManager
import com.gathin.tvhome.ColorEngine
import com.gathin.tvhome.OpticalGlass
import kotlin.math.roundToInt

/**
 * Single source of truth for TV tile visual craft:
 * - Curated icon extraction with Apple-style squircle masking (tames opaque square Android icons
 *   and legacy white 16:9 billboards).
 * - Four visibly distinct, zero-FBO optical tile styles:
 *   1. Liquid Glass: translucent dark obsidian glass + radial brand/accent aurora + centered squircle icon.
 *   2. Brand Studio Plate: rich multi-stop curated studio gradient + centered squircle icon.
 *   3. Clean 16:9 Banner: pure full-bleed banner with zero muddy washout (graceful studio fallback).
 *   4. Minimal Floating: sheer frameless floating icon over the frosted Dock.
 */
internal object TileArtworkEngine {
    const val STYLE_FOLLOW_GLOBAL = AppCustomizationManager.STYLE_DEFAULT
    const val STYLE_LIQUID_GLASS = AppCustomizationManager.STYLE_LIQUID_GLASS
    const val STYLE_BRAND_PLATE = AppCustomizationManager.STYLE_BRAND_PLATE
    const val STYLE_BANNER_16_9 = AppCustomizationManager.STYLE_BANNER_16_9
    const val STYLE_MINIMAL_ICON = AppCustomizationManager.STYLE_MINIMAL_ICON

    const val ICON_SCALE_COMPACT = 85
    const val ICON_SCALE_STANDARD = 100
    const val ICON_SCALE_BOLD = 118

    private const val BASE_ICON_HEIGHT_SHARE = 0.56f
    private const val SQUIRCLE_RADIUS_RATIO = 0.245f

    /** Resolves effective tile style from global default, legacy theme uniform flag, and per-app override. */
    fun resolveStyle(globalStyle: Int, perAppStyle: Int, uniformTiles: Boolean): Int {
        if (isExplicitStyle(perAppStyle)) return perAppStyle
        if (isExplicitStyle(globalStyle)) return globalStyle
        return if (uniformTiles) STYLE_BRAND_PLATE else STYLE_LIQUID_GLASS
    }

    private fun isExplicitStyle(style: Int): Boolean =
        style == STYLE_LIQUID_GLASS || style == STYLE_BRAND_PLATE || style == STYLE_BANNER_16_9 || style == STYLE_MINIMAL_ICON

    /** True when the effective style displays a centered curated icon rather than an opaque 16:9 banner. */
    fun usesIconComposition(effectiveStyle: Int): Boolean =
        effectiveStyle != STYLE_BANNER_16_9

    /** Computes centered icon box size inside a tile of height [tileHeightPx], applying per-app [iconScalePercent]. */
    fun iconBoxSizePx(tileHeightPx: Int, iconScalePercent: Int): Int {
        val clamped = iconScalePercent.coerceIn(70, 130) / 100f
        val base = (tileHeightPx * BASE_ICON_HEIGHT_SHARE * clamped).roundToInt()
        return base.coerceIn(24, maxOf(24, (tileHeightPx * 0.80f).roundToInt()))
    }

    /** Loads the highest-clarity app launcher icon available (prefers XXHIGH application/activity resource). */
    fun loadHighResIcon(pm: PackageManager, ri: ResolveInfo, fallbackDensityDpi: Int): Drawable? {
        val ai = ri.activityInfo ?: return null
        val iconRes = if (ai.icon != 0) ai.icon else ai.applicationInfo.icon
        if (iconRes != 0) {
            val loaded = runCatching {
                val dpi = maxOf(DisplayMetrics.DENSITY_XXHIGH, fallbackDensityDpi)
                pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(iconRes, dpi, null)
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return runCatching { ri.loadIcon(pm) }.getOrNull()
    }

    /**
     * Shapes an Android app icon into a museum-grade squircle emblem:
     * - AdaptiveIconDrawable: crops the 108dp canvas cleanly into its 72dp optical safe zone and masks
     *   into a crisp anti-aliased squircle with a hairline specular bevel.
     * - Opaque square legacy icons: applies the exact same continuous squircle mask.
     * - Free-form transparent emblems (e.g. Settings gear): centers cleanly with subtle depth shadow.
     */
    fun shapeCuratedIcon(res: Resources, raw: Drawable?, targetPx: Int): Drawable? {
        if (raw == null) return null
        val size = targetPx.coerceIn(72, 168)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val radius = size * SQUIRCLE_RADIUS_RATIO

        val isAdaptive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw is AdaptiveIconDrawable
        if (isAdaptive) {
            val copy = raw.constantState?.newDrawable()?.mutate() ?: raw
            val inset = Math.round(size * 0.14f)
            val tmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val tc = Canvas(tmp)
            copy.setBounds(-inset, -inset, size + inset, size + inset)
            copy.draw(tc)
            drawMaskedSquircle(canvas, tmp, size, radius)
            tmp.recycle()
            return BitmapDrawable(res, out)
        }

        // Rasterize legacy / vector drawable to inspect corner transparency.
        val probe = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val pc = Canvas(probe)
        val copy = raw.constantState?.newDrawable()?.mutate() ?: raw
        val pad = Math.round(size * 0.02f)
        copy.setBounds(pad, pad, size - pad, size - pad)
        copy.draw(pc)

        if (hasOpaqueCorners(probe, pad)) {
            drawMaskedSquircle(canvas, probe, size, radius)
        } else {
            // Optical bounding-box normalization: trim excess transparent padding so free-form emblems
            // (e.g. Settings gear, Google Play prism, SmartTube S) share harmonious visual weight.
            val bounds = findOpaqueBounds(probe)
            val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            if (bounds != null) {
                val maxSpan = size * 0.84f
                val scale = minOf(maxSpan / bounds.width().toFloat(), maxSpan / bounds.height().toFloat())
                val dstW = bounds.width() * scale
                val dstH = bounds.height() * scale
                val left = (size - dstW) * 0.5f
                val top = (size - dstH) * 0.5f
                canvas.drawBitmap(probe, bounds, RectF(left, top, left + dstW, top + dstH), p)
            } else {
                canvas.drawBitmap(probe, 0f, 0f, p)
            }
        }
        probe.recycle()
        return BitmapDrawable(res, out)
    }

    private fun findOpaqueBounds(bmp: Bitmap): Rect? {
        val w = bmp.width; val h = bmp.height
        val row = IntArray(w)
        var minX = w; var minY = h; var maxX = -1; var maxY = -1
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                if ((row[x] ushr 24) >= 24) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) Rect(minX, minY, maxX + 1, maxY + 1) else null
    }

    private fun hasOpaqueCorners(bmp: Bitmap, inset: Int): Boolean {
        val w = bmp.width; val h = bmp.height
        val m = (inset + 3).coerceIn(1, minOf(w, h) / 4)
        val pts = intArrayOf(
            bmp.getPixel(m, m),
            bmp.getPixel(w - 1 - m, m),
            bmp.getPixel(m, h - 1 - m),
            bmp.getPixel(w - 1 - m, h - 1 - m)
        )
        return pts.count { (it ushr 24) >= 200 } >= 3
    }

    private fun drawMaskedSquircle(canvas: Canvas, src: Bitmap, size: Int, radius: Float) {
        val path = Path().apply {
            addRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), radius, radius, Path.Direction.CW)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val save = canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(src, 0f, 0f, paint)
        canvas.restoreToCount(save)

        // Subtle machined top-edge specular hairline around the squircle emblem.
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, size * 0.012f)
            shader = LinearGradient(
                0f, 0f, 0f, size.toFloat(),
                OpticalGlass.fresnelColors(0x52, 0x16, 0x06, 0x18),
                OpticalGlass.FRESNEL_STOPS,
                Shader.TileMode.CLAMP
            )
        }
        val half = rim.strokeWidth * 0.5f
        canvas.drawRoundRect(
            RectF(half, half, size - half, size - half),
            maxOf(0f, radius - half), maxOf(0f, radius - half), rim
        )
    }

    /**
     * Synthesizes a zero-FBO optical card surface drawable tailored to [effectiveStyle] and [accentArgb].
     * Returns null only for opaque 16:9 banners that fill the entire card themselves.
     */
    fun buildCardSurface(effectiveStyle: Int, accentArgb: Int, density: Float): Drawable? = when (effectiveStyle) {
        STYLE_LIQUID_GLASS -> LiquidGlassCardDrawable(accentArgb, density)
        STYLE_BRAND_PLATE -> BrandStudioCardDrawable(accentArgb)
        STYLE_MINIMAL_ICON -> MinimalGlassCardDrawable(accentArgb)
        else -> null
    }

    /** Translucent optical obsidian liquid glass with radial brand-tinted inner aurora and top sheen. */
    internal class LiquidGlassCardDrawable(accentArgb: Int, private val density: Float) : Drawable() {
        private val rgb = resolveBrandRgb(accentArgb)
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val grainPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = OpticalGlass.grainShader()
            alpha = 180
        }

        override fun onBoundsChange(bounds: Rect) {
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val topBase = OpticalGlass.blendAmbient(0xC2131926.toInt(), rgb, 0.14f)
            val botBase = OpticalGlass.blendAmbient(0xDC080C14.toInt(), rgb, 0.08f)
            basePaint.shader = LinearGradient(0f, 0f, 0f, h, topBase, botBase, Shader.TileMode.CLAMP)

            // Soft luminous brand aurora nestled behind the centered icon.
            val lifted = ColorEngine.liftTowardsWhite(0xFF000000.toInt() or rgb, 0.18f) and 0x00FFFFFF
            auraPaint.shader = RadialGradient(
                w * 0.5f, h * 0.42f, maxOf(w, h) * 0.68f,
                intArrayOf(0x66000000 or lifted, 0x26000000 or lifted, 0x00000000 or lifted),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            // Delicate top curved-glass refraction sheen.
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h * 0.46f,
                intArrayOf(0x28FFFFFF, 0x08FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            canvas.drawRect(b, basePaint)
            canvas.drawRect(b, auraPaint)
            canvas.drawRect(b, sheenPaint)
            canvas.drawRect(b, grainPaint)
        }

        override fun setAlpha(alpha: Int) { basePaint.alpha = alpha; auraPaint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { basePaint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** Curated Apple TV / iOS studio gradient plate driven by app brand color or user's custom accent. */
    internal class BrandStudioCardDrawable(accentArgb: Int) : Drawable() {
        private val rgb = resolveBrandRgb(accentArgb)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val spotPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

        override fun onBoundsChange(bounds: Rect) {
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val hsv = FloatArray(3)
            Color.colorToHSV(0xFF000000.toInt() or rgb, hsv)
            // Keep studio plates rich and velvety (never neon garish or muddy yellow-green).
            if (hsv[0] in 46f..72f && hsv[1] > 0.35f) hsv[0] = 38f
            val sat = hsv[1].coerceIn(0.18f, 0.78f)
            val topCol = Color.HSVToColor(floatArrayOf(hsv[0], sat * 0.85f, hsv[2].coerceIn(0.32f, 0.62f)))
            val midCol = Color.HSVToColor(floatArrayOf(hsv[0], sat, hsv[2].coerceIn(0.24f, 0.46f)))
            val botCol = Color.HSVToColor(floatArrayOf(hsv[0], (sat * 1.05f).coerceAtMost(0.88f), hsv[2].coerceIn(0.14f, 0.28f)))
            bgPaint.shader = LinearGradient(
                0f, 0f, w * 0.4f, h,
                intArrayOf(topCol, midCol, botCol),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            val spot = ColorEngine.liftTowardsWhite(topCol, 0.35f) and 0x00FFFFFF
            spotPaint.shader = RadialGradient(
                w * 0.35f, h * 0.25f, maxOf(w, h) * 0.75f,
                intArrayOf(0x52000000 or spot, 0x00000000 or spot),
                null, Shader.TileMode.CLAMP
            )
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h * 0.42f,
                intArrayOf(0x26FFFFFF, 0x00FFFFFF),
                null, Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            canvas.drawRect(b, bgPaint)
            canvas.drawRect(b, spotPaint)
            canvas.drawRect(b, sheenPaint)
        }

        override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { bgPaint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
    }

    /** Ultra-minimal frameless floating tile: whisper-sheer glass tint + faint brand halo. */
    internal class MinimalGlassCardDrawable(accentArgb: Int) : Drawable() {
        private val rgb = resolveBrandRgb(accentArgb)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

        override fun onBoundsChange(bounds: Rect) {
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val lifted = ColorEngine.liftTowardsWhite(0xFF000000.toInt() or rgb, 0.25f) and 0x00FFFFFF
            paint.shader = RadialGradient(
                w * 0.5f, h * 0.5f, maxOf(w, h) * 0.62f,
                intArrayOf(0x36000000 or lifted, 0x16000000 or lifted, 0x08000000),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (!b.isEmpty) canvas.drawRect(b, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun resolveBrandRgb(accentArgb: Int): Int {
        val raw = accentArgb and 0x00FFFFFF
        return if (raw == 0) 0x7BA4D8 else raw
    }

    /** Convenience helper for live tile preview inside the Customize App dialog. */
    fun bindLivePreview(
        context: Context,
        cardContainer: android.view.View,
        bannerView: android.widget.ImageView,
        iconView: android.widget.ImageView,
        effectiveStyle: Int,
        accentArgb: Int,
        iconScalePercent: Int,
        banner: Drawable?,
        curatedIcon: Drawable?,
        cornerRadiusDp: Int
    ) {
        val density = context.resources.displayMetrics.density
        cardContainer.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                val r = minOf(cornerRadiusDp * density, view.height * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        cardContainer.clipToOutline = true
        val showBanner = effectiveStyle == STYLE_BANNER_16_9 && banner != null
        if (showBanner) {
            cardContainer.background = null
            bannerView.setImageDrawable(banner)
            bannerView.visibility = android.view.View.VISIBLE
            iconView.visibility = android.view.View.GONE
        } else {
            val surfaceStyle = if (effectiveStyle == STYLE_BANNER_16_9) STYLE_BRAND_PLATE else effectiveStyle
            cardContainer.background = buildCardSurface(surfaceStyle, accentArgb, density)
            bannerView.setImageDrawable(null)
            bannerView.visibility = android.view.View.GONE
            val hPx = if (cardContainer.height > 0) cardContainer.height else Math.round(92 * density)
            val s = iconBoxSizePx(hPx, iconScalePercent)
            (iconView.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                if (lp.width != s || lp.height != s || lp.bottomMargin != 0) {
                    lp.width = s; lp.height = s; lp.bottomMargin = 0; lp.gravity = android.view.Gravity.CENTER
                    iconView.layoutParams = lp
                }
            }
            iconView.setImageDrawable(curatedIcon)
            iconView.visibility = android.view.View.VISIBLE
        }
    }
}
