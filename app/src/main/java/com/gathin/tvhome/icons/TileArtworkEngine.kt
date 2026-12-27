package com.gathin.tvhome.icons

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.OpticalGlass
import kotlin.math.roundToInt

/**
 * Flagship 10-foot TV Tile & Optical Emblem Engine (Apple tvOS / visionOS / macOS Sequoia standard):
 * - Zero redundant button text inside tiles: pure cinema & hardware-jewelry composition.
 * - Real alpha-preserving 3-pass Gaussian-like diffused contact shadows baked once at decode time,
 *   eliminating harsh silhouette cutouts and opaque shadow artifacts.
 * - Intelligent white-sticker removal: strips plain white Android AdaptiveIcon square pads so brand marks
 *   like YouTube, Google Play, Chrome, and AfuseKtV render as pure floating sculptural emblems.
 * - Four cohesive, physically distinct styles:
 *   1. [STYLE_BANNER_16_9]: Full-bleed native 16:9 TV banner (seamless Studio Cinema Poster fallback when missing).
 *   2. [STYLE_LIQUID_GLASS]: visionOS smoked-crystal glass + chromatic caustic bloom + machined frosted lens medallion.
 *   3. [STYLE_BRAND_PLATE]: Apple TV+ multi-stop velvet cinema studio poster + key-light halo + bold hero emblem.
 *   4. [STYLE_MINIMAL_ICON]: macOS Sequoia unified 1:1 sculpted squircle dock medallion with concentric 1:1 focus ring.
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

    const val SQUIRCLE_RADIUS_RATIO = 0.245f
    /** Visible squircle body ratio inside a minimal-puck bitmap (leaving 6% per side for soft diffused shadow). */
    const val MINIMAL_PUCK_BODY_RATIO = 0.88f

    private const val GLASS_EMBLEM_HEIGHT_SHARE = 0.56f
    private const val STUDIO_EMBLEM_HEIGHT_SHARE = 0.62f
    private const val MINIMAL_PUCK_HEIGHT_SHARE = 0.84f
    private const val STUDIO_SLATE_FALLBACK = 0xFF566A86.toInt()

    /** Resolves effective tile style from global default, legacy theme uniform flag, and per-app override. */
    fun resolveStyle(globalStyle: Int, perAppStyle: Int, uniformTiles: Boolean): Int {
        if (isExplicitStyle(perAppStyle)) return perAppStyle
        if (isExplicitStyle(globalStyle)) return globalStyle
        return if (uniformTiles) STYLE_BRAND_PLATE else STYLE_LIQUID_GLASS
    }

    private fun isExplicitStyle(style: Int): Boolean =
        style == STYLE_LIQUID_GLASS || style == STYLE_BRAND_PLATE || style == STYLE_BANNER_16_9 || style == STYLE_MINIMAL_ICON

    /** True when the effective style renders a curated emblem composition instead of a 16:9 banner. */
    fun usesIconComposition(effectiveStyle: Int): Boolean =
        effectiveStyle != STYLE_BANNER_16_9

    /** Computes emblem bitmap box size inside a tile of height [tileHeightPx] for [effectiveStyle]. */
    fun iconBoxSizePx(
        tileHeightPx: Int,
        iconScalePercent: Int,
        effectiveStyle: Int = STYLE_MINIMAL_ICON
    ): Int {
        val clamped = iconScalePercent.coerceIn(70, 130) / 100f
        val share = when (effectiveStyle) {
            STYLE_LIQUID_GLASS -> GLASS_EMBLEM_HEIGHT_SHARE
            STYLE_BRAND_PLATE, STYLE_BANNER_16_9 -> STUDIO_EMBLEM_HEIGHT_SHARE
            else -> MINIMAL_PUCK_HEIGHT_SHARE
        }
        val maxCap = if (effectiveStyle == STYLE_MINIMAL_ICON) 0.96f else 0.80f
        val base = (tileHeightPx * share * clamped).roundToInt()
        return base.coerceIn(28, maxOf(28, (tileHeightPx * maxCap).roundToInt()))
    }

    /** Exact visible 1:1 squircle body dimension (excluding baked shadow margin) for concentric focus locking. */
    fun minimalPuckBodyPx(tileHeightPx: Int, iconScalePercent: Int): Int {
        val box = iconBoxSizePx(tileHeightPx, iconScalePercent, STYLE_MINIMAL_ICON)
        return maxOf(24, (box * MINIMAL_PUCK_BODY_RATIO).roundToInt())
    }

    /** Concentric corner radius for a 1:1 Minimal Squircle Puck of body size [puckBodyPx]. */
    fun minimalPuckRadiusPx(puckBodyPx: Int): Float =
        puckBodyPx * SQUIRCLE_RADIUS_RATIO

    /** Extracts a curated chromatic brand accent from the icon/banner, replacing dull grey with titanium slate. */
    fun extractBrandAccent(icon: Drawable?, banner: Drawable?): Int {
        val primary = ColorEngine.extractVividColor(icon ?: banner)
        if (primary != 0 && primary != ColorEngine.DEFAULT_BANNER_FALLBACK) return primary
        val fallback = ColorEngine.extractDominantColor(icon ?: banner)
        if (fallback != 0 && fallback != ColorEngine.DEFAULT_ICON_FALLBACK) {
            val hsv = FloatArray(3)
            Color.colorToHSV(fallback, hsv)
            if (hsv[1] >= 0.14f && hsv[2] >= 0.16f) return fallback
        }
        return STUDIO_SLATE_FALLBACK
    }

    /** Loads the highest-clarity app launcher icon available (prefers XXXHIGH/XXHIGH vector or density asset). */
    fun loadHighResIcon(pm: PackageManager, ri: ResolveInfo, fallbackDensityDpi: Int): Drawable? {
        val ai = ri.activityInfo ?: return null
        val iconRes = if (ai.icon != 0) ai.icon else ai.applicationInfo.icon
        if (iconRes != 0) {
            val loaded = runCatching {
                val dpi = maxOf(DisplayMetrics.DENSITY_XXXHIGH, fallbackDensityDpi)
                pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(iconRes, dpi, null)
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return runCatching { ri.loadIcon(pm) }.getOrNull()
    }

    /**
     * Shapes an Android app icon into a 4K-crisp optical emblem with real soft-blurred contact shadow:
     * - When [minimalPuck] is `true` ([STYLE_MINIMAL_ICON]): guarantees a unified continuous 1:1 Apple squircle
     *   medallion (`88%` body + `6%` soft shadow margin). Plain-white AdaptiveIcon stickers and bare transparent
     *   glyphs are mounted onto a bespoke smoked-obsidian & brand-tinted glass squircle puck so every Dock icon
     *   has cohesive silhouette mass and concentric focus geometry.
     * - When [minimalPuck] is `false` ([STYLE_LIQUID_GLASS] / [STYLE_BRAND_PLATE]): plain-white AdaptiveIcon pads
     *   are stripped so pure sculptural glyphs float directly above the frosted lens medallion or cinema poster
     *   with a soft Gaussian-like ambient shadow; full-bleed brand plates are jewel-cut into clean squircles.
     */
    fun shapeCuratedIcon(
        res: Resources,
        raw: Drawable?,
        targetPx: Int,
        minimalPuck: Boolean = false,
        accentHint: Int = 0
    ): Drawable? {
        if (raw == null) return null
        val size = targetPx.coerceIn(96, 256)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && raw is AdaptiveIconDrawable) {
            val copy = (raw.constantState?.newDrawable()?.mutate() as? AdaptiveIconDrawable) ?: raw
            val fg = copy.foreground
            val bg = copy.background
            if (fg != null && bg != null && isUniformLightBackdrop(bg)) {
                val fgProbe = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val fc = Canvas(fgProbe)
                val inset = (size * 0.16f).roundToInt()
                fg.setBounds(-inset, -inset, size + inset, size + inset)
                fg.draw(fc)
                val bounds = findOpaqueBounds(fgProbe)
                if (bounds != null && hasRichNonWhiteArt(fgProbe, bounds)) {
                    if (minimalPuck) {
                        val brand = if (accentHint != 0) accentHint else extractBitmapVividAccent(fgProbe, bounds)
                        drawGlassSquirclePuckBackdrop(canvas, size, brand)
                        drawNormalizedFloatingEmblem(canvas, fgProbe, bounds, size, maxSpanRatio = 0.56f)
                        drawSquircleFresnelRim(canvas, size)
                    } else {
                        drawNormalizedFloatingEmblem(canvas, fgProbe, bounds, size, maxSpanRatio = 0.80f)
                    }
                    fgProbe.recycle()
                    return BitmapDrawable(res, out)
                }
                fgProbe.recycle()
            }
            // Intentional colored/illustrated AdaptiveIcon plate -> continuous squircle + soft shadow + Fresnel rim.
            val tmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val tc = Canvas(tmp)
            val inset = (size * 0.14f).roundToInt()
            copy.setBounds(-inset, -inset, size + inset, size + inset)
            copy.draw(tc)
            drawMaskedSquircleWithShadow(canvas, tmp, size)
            tmp.recycle()
            return BitmapDrawable(res, out)
        }

        // Legacy / vector drawable inspection (handles baked-in white square stickers like YouTube TV!)
        val probe = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val pc = Canvas(probe)
        val copy = raw.constantState?.newDrawable()?.mutate() ?: raw
        val pad = (size * 0.02f).roundToInt()
        copy.setBounds(pad, pad, size - pad, size - pad)
        copy.draw(pc)

        val strippedWhite = stripBakedWhiteBackdrop(probe)
        if (!strippedWhite && hasOpaqueCorners(probe, pad)) {
            drawMaskedSquircleWithShadow(canvas, probe, size)
        } else {
            val bounds = findOpaqueBounds(probe)
            if (bounds != null) {
                if (minimalPuck) {
                    val brand = if (accentHint != 0) accentHint else extractBitmapVividAccent(probe, bounds)
                    drawGlassSquirclePuckBackdrop(canvas, size, brand)
                    drawNormalizedFloatingEmblem(canvas, probe, bounds, size, maxSpanRatio = 0.56f)
                    drawSquircleFresnelRim(canvas, size)
                } else {
                    drawNormalizedFloatingEmblem(canvas, probe, bounds, size, maxSpanRatio = 0.80f)
                }
            } else {
                canvas.drawBitmap(probe, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            }
        }
        probe.recycle()
        return BitmapDrawable(res, out)
    }

    /**
     * Detects legacy launcher icons that bake a solid white square/rounded-square sticker behind a colored logo
     * (e.g. YouTube TV's red Play emblem on a white rounded square) and cleanly keys out ONLY the exterior
     * connected white backdrop via BFS flood-fill, leaving interior white details (like the Play triangle) intact.
     */
    private fun stripBakedWhiteBackdrop(bmp: Bitmap): Boolean {
        val w = bmp.width; val h = bmp.height
        val total = w * h
        if (w < 24 || h < 24) return false
        val px = IntArray(total)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        fun isNearWhite(argb: Int): Boolean {
            if ((argb ushr 24) < 180) return false
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            val luma = (54 * r + 183 * g + 19 * b) shr 8
            return luma >= 232 && (maxC - minC) <= 20
        }

        var borderOpaque = 0; var borderWhite = 0
        val seeds = IntArray(total)
        var head = 0; var tail = 0
        val visited = BooleanArray(total)

        fun trySeed(idx: Int) {
            if (visited[idx]) return
            val p = px[idx]
            if ((p ushr 24) < 40) {
                visited[idx] = true; seeds[tail++] = idx
            } else {
                borderOpaque++
                if (isNearWhite(p)) {
                    borderWhite++
                    visited[idx] = true; seeds[tail++] = idx
                }
            }
        }

        val m = maxOf(1, w / 16)
        for (x in 0 until w) {
            trySeed(x); trySeed(m * w + x)
            trySeed((h - 1) * w + x); trySeed((h - 1 - m) * w + x)
        }
        for (y in 0 until h) {
            trySeed(y * w); trySeed(y * w + m)
            trySeed(y * w + (w - 1)); trySeed(y * w + (w - 1 - m))
        }
        if (borderOpaque < 16 || borderWhite * 100 < borderOpaque * 78) return false

        var clearedWhite = 0
        while (head < tail) {
            val idx = seeds[head++]
            val x = idx % w; val y = idx / w
            if ((px[idx] ushr 24) >= 40) clearedWhite++
            fun visit(n: Int) {
                if (n < 0 || visited[n]) return
                val np = px[n]
                if ((np ushr 24) < 40 || isNearWhite(np)) {
                    visited[n] = true; seeds[tail++] = n
                }
            }
            if (x > 0) visit(idx - 1)
            if (x + 1 < w) visit(idx + 1)
            if (y > 0) visit(idx - w)
            if (y + 1 < h) visit(idx + w)
        }

        var remainingRich = 0
        for (i in 0 until total) {
            if (visited[i]) continue
            val p = px[i]
            if ((p ushr 24) >= 120) {
                val r = (p ushr 16) and 0xFF; val g = (p ushr 8) and 0xFF; val b = p and 0xFF
                if (r < 228 || g < 228 || b < 228) remainingRich++
            }
        }
        if (clearedWhite < total / 10 || remainingRich < total / 24) return false

        for (i in 0 until total) {
            if (visited[i]) {
                px[i] = 0
            } else {
                val p = px[i]
                val a = p ushr 24
                if (a > 0) {
                    val x = i % w; val y = i / w
                    val touchesCut = (x > 0 && visited[i - 1]) || (x + 1 < w && visited[i + 1]) ||
                        (y > 0 && visited[i - w]) || (y + 1 < h && visited[i + w])
                    if (touchesCut) {
                        val r = (p ushr 16) and 0xFF; val g = (p ushr 8) and 0xFF; val b = p and 0xFF
                        val maxC = maxOf(r, maxOf(g, b)); val minC = minOf(r, minOf(g, b))
                        val luma = (54 * r + 183 * g + 19 * b) shr 8
                        if (luma >= 200 && (maxC - minC) <= 42) {
                            val na = ((a * (255 - luma)) / 55).coerceIn(0, a)
                            px[i] = (na shl 24) or (p and 0x00FFFFFF)
                        }
                    }
                }
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return true
    }

    /** Detects plain white or pale neutral AdaptiveIcon background layers (e.g. YouTube, Google Play, Chrome). */
    private fun isUniformLightBackdrop(bg: Drawable): Boolean {
        val s = 24
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        return try {
            val c = Canvas(bmp)
            bg.setBounds(0, 0, s, s)
            bg.draw(c)
            val pixels = IntArray(s * s)
            bmp.getPixels(pixels, 0, s, 0, 0, s, s)
            var opaque = 0
            var lightNeutral = 0
            for (p in pixels) {
                if ((p ushr 24) < 200) continue
                opaque++
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val luma = (54 * r + 183 * g + 19 * b) shr 8
                if (luma >= 220 && (maxOf(r, g, b) - minOf(r, g, b)) <= 26) lightNeutral++
            }
            opaque > s * s / 2 && lightNeutral >= (opaque * 86) / 100
        } catch (_: Throwable) {
            false
        } finally {
            bmp.recycle()
        }
    }

    /** Ensures foreground layer carries visible non-white artwork before stripping a white plate. */
    private fun hasRichNonWhiteArt(bmp: Bitmap, bounds: Rect): Boolean {
        val bw = bounds.width(); val bh = bounds.height()
        if (bw < bmp.width / 6 || bh < bmp.height / 6) return false
        val stepX = maxOf(1, bw / 18); val stepY = maxOf(1, bh / 18)
        var visible = 0; var nonWhite = 0
        var y = bounds.top
        while (y < bounds.bottom) {
            var x = bounds.left
            while (x < bounds.right) {
                val p = bmp.getPixel(x, y)
                if ((p ushr 24) >= 96) {
                    visible++
                    val r = (p ushr 16) and 0xFF; val g = (p ushr 8) and 0xFF; val b = p and 0xFF
                    if (r < 238 || g < 238 || b < 238) nonWhite++
                }
                x += stepX
            }
            y += stepY
        }
        return visible >= 10 && nonWhite >= visible / 3
    }

    private fun extractBitmapVividAccent(bmp: Bitmap, bounds: Rect): Int {
        val stepX = maxOf(1, bounds.width() / 16)
        val stepY = maxOf(1, bounds.height() / 16)
        val hsv = FloatArray(3)
        var bestScore = -1f
        var bestColor = STUDIO_SLATE_FALLBACK
        var y = bounds.top
        while (y < bounds.bottom) {
            var x = bounds.left
            while (x < bounds.right) {
                val p = bmp.getPixel(x, y)
                val a = p ushr 24
                if (a >= 140) {
                    Color.colorToHSV(p, hsv)
                    val score = hsv[1] * 0.72f + hsv[2] * 0.28f
                    if (hsv[1] >= 0.18f && hsv[2] >= 0.18f && score > bestScore) {
                        bestScore = score
                        bestColor = 0xFF000000.toInt() or (p and 0x00FFFFFF)
                    }
                }
                x += stepX
            }
            y += stepY
        }
        return bestColor
    }

    /**
     * Draws an optically centered emblem over a real diffused Gaussian-like contact shadow
     * (baked at half-res via [RustCore.blurBitmapInPlace] + pure-JVM separable fallback).
     */
    private fun drawNormalizedFloatingEmblem(
        canvas: Canvas,
        src: Bitmap,
        bounds: Rect,
        size: Int,
        maxSpanRatio: Float
    ) {
        val maxSpan = size * maxSpanRatio
        val scale = minOf(maxSpan / bounds.width().toFloat(), maxSpan / bounds.height().toFloat())
        val dstW = bounds.width() * scale
        val dstH = bounds.height() * scale
        val left = (size - dstW) * 0.5f
        val top = (size - dstH) * 0.485f
        val dst = RectF(left, top, left + dstW, top + dstH)

        drawBlurredAlphaShadow(canvas, src, bounds, dst, size, maxAlpha = 0x62, offsetY = size * 0.034f)
        canvas.drawBitmap(src, bounds, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
    }

    /** Synthesizes a smooth, alpha-preserving diffused ambient + contact shadow from [src] with zero hard edges. */
    private fun drawBlurredAlphaShadow(
        canvas: Canvas,
        src: Bitmap,
        srcRect: Rect?,
        dstRect: RectF,
        canvasSize: Int,
        maxAlpha: Int,
        offsetY: Float
    ) {
        val half = maxOf(32, canvasSize / 2)
        val scale = half.toFloat() / canvasSize.toFloat()
        val shadowBmp = Bitmap.createBitmap(half, half, Bitmap.Config.ARGB_8888)
        try {
            val sc = Canvas(shadowBmp)
            val mapped = RectF(
                dstRect.left * scale,
                (dstRect.top + offsetY) * scale,
                dstRect.right * scale,
                (dstRect.bottom + offsetY) * scale
            )
            sc.drawBitmap(src, srcRect, mapped, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            blurAndCommitShadow(shadowBmp, maxAlpha, radius = 3)
            canvas.drawBitmap(
                shadowBmp,
                null,
                RectF(0f, 0f, canvasSize.toFloat(), canvasSize.toFloat()),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            )
        } finally {
            shadowBmp.recycle()
        }
    }

    /** Synthesizes an aligned diffused drop shadow for a squircle directly at half-res (zero full-size mask allocation). */
    private fun drawSquircleDropShadow(canvas: Canvas, dst: RectF, r: Float, canvasSize: Int, maxAlpha: Int) {
        val half = maxOf(32, canvasSize / 2)
        val scale = half.toFloat() / canvasSize.toFloat()
        val offsetY = canvasSize * 0.026f
        val shadowBmp = Bitmap.createBitmap(half, half, Bitmap.Config.ARGB_8888)
        try {
            val mapped = RectF(
                dst.left * scale,
                (dst.top + offsetY) * scale,
                dst.right * scale,
                (dst.bottom + offsetY) * scale
            )
            Canvas(shadowBmp).drawRoundRect(mapped, r * scale, r * scale, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() })
            blurAndCommitShadow(shadowBmp, maxAlpha, radius = 3)
            canvas.drawBitmap(
                shadowBmp,
                null,
                RectF(0f, 0f, canvasSize.toFloat(), canvasSize.toFloat()),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            )
        } finally {
            shadowBmp.recycle()
        }
    }

    /** Fast 3-pass alpha-preserving separable box blur (Gaussian approximation) in pure integer arithmetic. */
    private fun blurAndCommitShadow(bmp: Bitmap, maxAlpha: Int, radius: Int) {
        val w = bmp.width; val h = bmp.height
        if (w <= 2 || h <= 2 || radius <= 0) return
        val px = IntArray(w * h)
        val tmp = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val a = (px[i] ushr 24) and 0xFF
            px[i] = if (a == 0) 0 else (a * maxAlpha) / 255
        }
        val diam = radius * 2 + 1
        repeat(3) {
            for (y in 0 until h) {
                val row = y * w
                var sum = 0
                for (k in -radius..radius) sum += px[row + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = sum / diam
                    sum += px[row + (x + radius + 1).coerceAtMost(w - 1)] - px[row + (x - radius).coerceAtLeast(0)]
                }
            }
            for (x in 0 until w) {
                var sum = 0
                for (k in -radius..radius) sum += tmp[k.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    px[y * w + x] = sum / diam
                    sum += tmp[(y + radius + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - radius).coerceAtLeast(0) * w + x]
                }
            }
        }
        for (i in px.indices) px[i] = px[i] shl 24
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    private fun squircleBodyRect(size: Int): RectF {
        val margin = size * ((1f - MINIMAL_PUCK_BODY_RATIO) * 0.5f)
        return RectF(margin, margin, size - margin, size - margin)
    }

    /** Renders a sculpted smoked-obsidian & brand-backlit 1:1 squircle glass medallion puck. */
    private fun drawGlassSquirclePuckBackdrop(canvas: Canvas, size: Int, accentArgb: Int) {
        val dst = squircleBodyRect(size)
        val r = dst.width() * SQUIRCLE_RADIUS_RATIO
        val rgb = resolveBrandRgb(accentArgb)

        drawSquircleDropShadow(canvas, dst, r, size, maxAlpha = 0x60)

        val topBase = OpticalGlass.blendAmbient(0xF0202736.toInt(), rgb, 0.22f)
        val botBase = OpticalGlass.blendAmbient(0xF6101520.toInt(), rgb, 0.14f)
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            shader = LinearGradient(dst.left, dst.top, dst.right * 0.6f, dst.bottom, topBase, botBase, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(dst, r, r, basePaint)

        // Inner brand aura radiating softly from lower-center like backlit anodized glass.
        val glowRgb = ColorEngine.liftTowardsWhite(0xFF000000.toInt() or rgb, 0.24f) and 0x00FFFFFF
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            shader = RadialGradient(
                size * 0.50f, dst.top + dst.height() * 0.62f, dst.width() * 0.68f,
                intArrayOf(0x52000000 or glowRgb, 0x1A000000 or glowRgb, 0x00000000 or glowRgb),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(dst, r, r, glowPaint)

        // Upper-left curved crystal highlight.
        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            shader = LinearGradient(
                dst.left, dst.top, dst.left + dst.width() * 0.35f, dst.top + dst.height() * 0.52f,
                intArrayOf(0x2EFFFFFF, 0x0AFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(dst, r, r, sheenPaint)
    }

    private fun drawMaskedSquircleWithShadow(canvas: Canvas, src: Bitmap, size: Int) {
        val dst = squircleBodyRect(size)
        val r = dst.width() * SQUIRCLE_RADIUS_RATIO

        drawSquircleDropShadow(canvas, dst, r, size, maxAlpha = 0x5C)

        val path = Path().apply { addRoundRect(dst, r, r, Path.Direction.CW) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val save = canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(src, null, dst, paint)
        canvas.restoreToCount(save)

        drawSquircleFresnelRim(canvas, size)
    }

    private fun drawSquircleFresnelRim(canvas: Canvas, size: Int) {
        val dst = squircleBodyRect(size)
        val r = dst.width() * SQUIRCLE_RADIUS_RATIO
        val rim = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1.1f, size * 0.011f)
            shader = LinearGradient(
                0f, dst.top, 0f, dst.bottom,
                OpticalGlass.fresnelColors(0x64, 0x20, 0x08, 0x24),
                OpticalGlass.FRESNEL_STOPS,
                Shader.TileMode.CLAMP
            )
        }
        val half = rim.strokeWidth * 0.5f
        canvas.drawRoundRect(
            RectF(dst.left + half, dst.top + half, dst.right - half, dst.bottom - half),
            maxOf(0f, r - half), maxOf(0f, r - half), rim
        )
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

    /**
     * Synthesizes a zero-FBO 16:9 optical card surface drawable tailored to [effectiveStyle] and [accentArgb]:
     * - [STYLE_LIQUID_GLASS]: visionOS smoked-crystal chamber + horizontal chromatic caustic bloom + machined frosted lens medallion.
     * - [STYLE_BRAND_PLATE]: Apple TV+ multi-stop velvet cinema studio poster + key-light halo + stage floor reflection.
     * - [STYLE_MINIMAL_ICON]: `null` (pure frameless macOS Sequoia floating squircle puck).
     */
    fun buildCardSurface(effectiveStyle: Int, accentArgb: Int, density: Float): Drawable? = when (effectiveStyle) {
        STYLE_LIQUID_GLASS -> LiquidGlassCardDrawable(accentArgb, density)
        STYLE_BRAND_PLATE -> BrandStudioCardDrawable(accentArgb)
        STYLE_MINIMAL_ICON -> null
        else -> null
    }

    /**
     * visionOS Spatial Frosted Crystal 16:9 chamber:
     * Translucent smoked-obsidian glass + wide chromatic caustic glow + centered machined frosted-glass medallion pedestal.
     */
    internal class LiquidGlassCardDrawable(accentArgb: Int, private val density: Float) : Drawable() {
        private val rgb = resolveBrandRgb(accentArgb)
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val causticPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val pedestalFillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val pedestalRimPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, 1.05f * density)
        }
        private val grainPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = OpticalGlass.grainShader()
            alpha = 84
        }
        private val pedestalRect = RectF()
        private var pedestalRadius = 0f

        override fun onBoundsChange(bounds: Rect) {
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return

            // Translucent smoked-sapphire obsidian crystal letting wallpaper light gently breathe through.
            val topBase = OpticalGlass.blendAmbient(0x9A161D2B.toInt(), rgb, 0.08f)
            val botBase = OpticalGlass.blendAmbient(0xBC0A0E17.toInt(), rgb, 0.05f)
            basePaint.shader = LinearGradient(0f, 0f, w * 0.30f, h, topBase, botBase, Shader.TileMode.CLAMP)

            // Whisper-soft chromatic caustic tucked cleanly beneath the glass medallion (keeps Liquid Glass crystal-clear).
            val lifted = ColorEngine.liftTowardsWhite(0xFF000000.toInt() or rgb, 0.28f) and 0x00FFFFFF
            causticPaint.shader = RadialGradient(
                w * 0.50f, h * 0.56f, w * 0.52f,
                intArrayOf(0x3A000000 or lifted, 0x14000000 or lifted, 0x00000000 or lifted),
                floatArrayOf(0f, 0.54f, 1f),
                Shader.TileMode.CLAMP
            )

            // Crisp diagonal optical glass reflection across upper surface.
            sheenPaint.shader = LinearGradient(
                0f, 0f, w * 0.28f, h * 0.56f,
                intArrayOf(0x36FFFFFF, 0x10FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP
            )

            // Centered machined frosted-glass medallion pedestal framing the floating emblem like optical jewelry.
            val pedSize = h * 0.72f
            val left = bounds.exactCenterX() - pedSize * 0.5f
            val top = bounds.exactCenterY() - pedSize * 0.5f
            pedestalRect.set(left, top, left + pedSize, top + pedSize)
            pedestalRadius = pedSize * 0.285f

            val pedTop = OpticalGlass.blendAmbient(0x26FFFFFF, lifted, 0.25f)
            val pedBot = OpticalGlass.blendAmbient(0x0AFFFFFF, lifted, 0.18f)
            pedestalFillPaint.shader = LinearGradient(
                left, top, left, top + pedSize, pedTop, pedBot, Shader.TileMode.CLAMP
            )
            pedestalRimPaint.shader = LinearGradient(
                left, top, left, top + pedSize,
                intArrayOf(0x52FFFFFF, 0x16FFFFFF, 0x08FFFFFF, 0x26FFFFFF),
                OpticalGlass.FRESNEL_STOPS,
                Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            canvas.drawRect(b, basePaint)
            canvas.drawRect(b, causticPaint)
            canvas.drawRect(b, sheenPaint)
            canvas.drawRoundRect(pedestalRect, pedestalRadius, pedestalRadius, pedestalFillPaint)
            canvas.drawRoundRect(pedestalRect, pedestalRadius, pedestalRadius, pedestalRimPaint)
            canvas.drawRect(b, grainPaint)
        }

        override fun setAlpha(alpha: Int) {
            basePaint.alpha = alpha; causticPaint.alpha = alpha
            pedestalFillPaint.alpha = alpha; pedestalRimPaint.alpha = alpha
            invalidateSelf()
        }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            basePaint.colorFilter = colorFilter; invalidateSelf()
        }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /**
     * Apple TV+ Studio Cinema Poster 16:9 canvas:
     * Rich multi-stop jewel-toned brand color grading + upper-left studio key-light + stage floor glow.
     */
    internal class BrandStudioCardDrawable(accentArgb: Int) : Drawable() {
        private val rgb = resolveBrandRgb(accentArgb)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val keyLightPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val stageGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        private val grainPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = OpticalGlass.grainShader()
            alpha = 68
        }

        override fun onBoundsChange(bounds: Rect) {
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val hsv = FloatArray(3)
            Color.colorToHSV(0xFF000000.toInt() or rgb, hsv)
            // Curate muddy yellow-olive hues into warm cinema amber; neutral greys into deep midnight sapphire.
            val neutral = hsv[1] < 0.14f
            if (!neutral && hsv[0] in 48f..74f && hsv[1] > 0.28f) hsv[0] = 35f
            val hue = if (neutral) 218f else hsv[0]
            val sat = if (neutral) 0.24f else hsv[1].coerceIn(0.42f, 0.84f)

            val topCol = Color.HSVToColor(floatArrayOf((hue + 352f) % 360f, (sat * 0.88f).coerceAtLeast(0.22f), hsv[2].coerceIn(0.54f, 0.72f)))
            val midCol = Color.HSVToColor(floatArrayOf(hue, sat, hsv[2].coerceIn(0.36f, 0.50f)))
            val botCol = Color.HSVToColor(floatArrayOf((hue + 14f) % 360f, (sat * 1.08f).coerceAtMost(0.92f), hsv[2].coerceIn(0.18f, 0.28f)))

            bgPaint.shader = LinearGradient(
                0f, 0f, w * 0.82f, h,
                intArrayOf(topCol, midCol, botCol),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )

            // Studio key-light blooming from upper-center-left behind the hero emblem.
            val keyRgb = ColorEngine.liftTowardsWhite(topCol, 0.46f) and 0x00FFFFFF
            keyLightPaint.shader = RadialGradient(
                w * 0.36f, h * 0.22f, w * 0.72f,
                intArrayOf(0x54000000 or keyRgb, 0x1A000000 or keyRgb, 0x00000000 or keyRgb),
                floatArrayOf(0f, 0.56f, 1f),
                Shader.TileMode.CLAMP
            )

            // Soft horizon bounce light along bottom edge for 3D poster depth.
            val bounceRgb = ColorEngine.liftTowardsWhite(midCol, 0.32f) and 0x00FFFFFF
            stageGlowPaint.shader = RadialGradient(
                w * 0.50f, h * 1.05f, w * 0.58f,
                intArrayOf(0x36000000 or bounceRgb, 0x00000000 or bounceRgb),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )

            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h * 0.42f,
                intArrayOf(0x22FFFFFF, 0x00FFFFFF),
                null, Shader.TileMode.CLAMP
            )
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            canvas.drawRect(b, bgPaint)
            canvas.drawRect(b, keyLightPaint)
            canvas.drawRect(b, stageGlowPaint)
            canvas.drawRect(b, sheenPaint)
            canvas.drawRect(b, grainPaint)
        }

        override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; keyLightPaint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { bgPaint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
    }

    private fun resolveBrandRgb(accentArgb: Int): Int {
        val raw = accentArgb and 0x00FFFFFF
        return if (raw == 0) STUDIO_SLATE_FALLBACK and 0x00FFFFFF else raw
    }

    /** Convenience helper for live tile preview inside the Customize App dialog. */
    fun bindLivePreview(
        context: Context,
        cardContainer: View,
        bannerView: ImageView,
        iconView: ImageView,
        effectiveStyle: Int,
        accentArgb: Int,
        iconScalePercent: Int,
        banner: Drawable?,
        curatedIcon: Drawable?,
        minimalIcon: Drawable?,
        cornerRadiusDp: Int
    ) {
        val density = context.resources.displayMetrics.density
        val hPx = (cardContainer.layoutParams?.height?.takeIf { it > 0 })
            ?: cardContainer.height.takeIf { it > 0 }
            ?: (76 * density).roundToInt()
        val isMinimal = effectiveStyle == STYLE_MINIMAL_ICON

        cardContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = minOf(cornerRadiusDp * density, view.height * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        cardContainer.clipToOutline = !isMinimal

        val showBanner = effectiveStyle == STYLE_BANNER_16_9 && banner != null
        if (showBanner) {
            cardContainer.setTag(R.id.tile_focus_puck_px, 0)
            cardContainer.background = null
            bannerView.setImageDrawable(banner)
            bannerView.visibility = View.VISIBLE
            iconView.visibility = View.GONE
            return
        }

        bannerView.setImageDrawable(null)
        bannerView.visibility = View.GONE

        if (isMinimal) {
            val puckBody = minimalPuckBodyPx(hPx, iconScalePercent)
            cardContainer.setTag(R.id.tile_focus_puck_px, puckBody)
            cardContainer.background = null
            val boxPx = iconBoxSizePx(hPx, iconScalePercent, STYLE_MINIMAL_ICON)
            updateCenteredIconSize(iconView, boxPx)
            iconView.setImageDrawable(minimalIcon ?: curatedIcon)
            iconView.visibility = View.VISIBLE
            return
        }

        // Studio Cinema Poster (also clean bannerless 16:9 fallback) or visionOS Liquid Glass
        cardContainer.setTag(R.id.tile_focus_puck_px, 0)
        val surfaceStyle = if (effectiveStyle == STYLE_BANNER_16_9) STYLE_BRAND_PLATE else effectiveStyle
        cardContainer.background = buildCardSurface(surfaceStyle, accentArgb, density)
        val boxPx = iconBoxSizePx(hPx, iconScalePercent, surfaceStyle)
        updateCenteredIconSize(iconView, boxPx)
        iconView.setImageDrawable(curatedIcon)
        iconView.visibility = View.VISIBLE
    }

    private fun updateCenteredIconSize(iconView: ImageView, sizePx: Int) {
        (iconView.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != sizePx || lp.height != sizePx || lp.gravity != Gravity.CENTER) {
                lp.width = sizePx; lp.height = sizePx; lp.gravity = Gravity.CENTER
                iconView.layoutParams = lp
            }
        }
    }
}
