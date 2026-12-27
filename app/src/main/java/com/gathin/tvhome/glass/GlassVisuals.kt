package com.gathin.tvhome.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.R
import com.gathin.tvhome.RustCore
import com.gathin.tvhome.Sky
import com.gathin.tvhome.Sun
import com.gathin.tvhome.motion.Motion
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Luminous focus bezel hugging card edges with pre-baked soft downward contact shadow & airy ambient halo. */
open class GlassView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val inset = INSET_DP * density
    private val ringStep = inset / GLOW_RINGS
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.75f * density }
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val sheenGradient = LinearGradient(
        -0.35f, -0.35f, 0.35f, 0.35f,
        intArrayOf(0x00FFFFFF, 0xB8FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
    )
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.2f * density; shader = sheenGradient
    }
    private val sheenMatrix = Matrix()
    private val rect = RectF()
    private val fullBounds = RectF()
    private var radius = 22f * density
    private var glowRgb = 0xFFFFFF
    private var glowAlpha = 0x24
    private var targetRgb = 0xFFFFFF
    private var targetAlpha = 0x24
    private var startAccentArgb = 0x24FFFFFF
    private var endAccentArgb = 0x24FFFFFF
    private var sheenProgress = -1f
    private var shaderHeight = -1
    private var shaderColor = 0
    private var glowFilterRgb = -1
    private val rimColors = IntArray(3)
    private var glowBitmap: Bitmap? = null
    private var shadowBitmap: Bitmap? = null
    private var glowCacheW = 0
    private var glowCacheH = 0
    private var glowCacheRadius = -1f

    private val accentAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.duration(false, Motion.FOCUS_ACCENT_MS).toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener {
            val mixed = ColorEngine.lerpArgb(startAccentArgb, endAccentArgb, it.animatedFraction)
            glowAlpha = (mixed ushr 24) and 0xFF; glowRgb = mixed and 0xFFFFFF
            syncGlowFilter(quantize = true); rim.shader = null; shaderColor = 0
            rim.color = if (glowRgb == 0xFFFFFF) 0xFFFFFFFF.toInt() else ColorEngine.liftTowardsWhite(0xFF000000.toInt() or glowRgb, 0.52f)
            invalidate()
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                glowRgb = targetRgb; glowAlpha = targetAlpha
                syncGlowFilter(quantize = false); syncRimShader(height); invalidate()
            }
        })
    }

    private val sheenAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.duration(false, Motion.SHEEN_SWEEP_MS).toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener { sheenProgress = it.animatedFraction; invalidate() }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                if (sheenProgress >= 0f) { sheenProgress = -1f; invalidate() }
            }
        })
    }

    override fun hasOverlappingRendering(): Boolean = false

    fun setHardwareLayer(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        if (layerType != LAYER_TYPE_NONE) setLayerType(LAYER_TYPE_NONE, null)
    }

    fun releaseCache() {
        glowBitmap?.takeUnless { it.isRecycled }?.recycle()
        glowBitmap = null
        shadowBitmap?.takeUnless { it.isRecycled }?.recycle()
        shadowBitmap = null
        glowCacheW = 0; glowCacheH = 0; glowCacheRadius = -1f
    }

    fun setAccent(argb: Int, animate: Boolean = false) {
        val nextRgb = if (argb == 0) 0xFFFFFF else ColorEngine.liftTowardsWhite(0xFF000000.toInt() or (argb and 0xFFFFFF), 0.32f) and 0xFFFFFF
        val nextAlpha = if (argb == 0) 0x24 else 0x46
        if (nextRgb == targetRgb && nextAlpha == targetAlpha) return
        targetRgb = nextRgb; targetAlpha = nextAlpha
        if (accentAnimator.isRunning) accentAnimator.cancel()
        if (!animate || !isAttachedToWindow || visibility != VISIBLE) {
            glowRgb = nextRgb; glowAlpha = nextAlpha
            syncGlowFilter(quantize = false); syncRimShader(height)
            invalidate(); return
        }
        startAccentArgb = (glowAlpha shl 24) or glowRgb
        endAccentArgb = (nextAlpha shl 24) or nextRgb
        accentAnimator.duration = Motion.duration(false, Motion.FOCUS_ACCENT_MS).toLong()
        accentAnimator.start()
    }

    fun triggerSheen(animate: Boolean) {
        cancelSheen()
        if (!animate || !isAttachedToWindow || visibility != VISIBLE) return
        sheenProgress = 0f
        sheenAnimator.duration = Motion.duration(false, Motion.SHEEN_SWEEP_MS).toLong()
        sheenAnimator.start()
    }

    fun cancelSheen() {
        if (sheenAnimator.isRunning) sheenAnimator.cancel()
        if (sheenProgress >= 0f) { sheenProgress = -1f; invalidate() }
    }

    fun settleAccent() {
        cancelSheen(); if (accentAnimator.isRunning) accentAnimator.cancel()
        if (glowRgb != targetRgb || glowAlpha != targetAlpha) {
            glowRgb = targetRgb; glowAlpha = targetAlpha
            syncGlowFilter(quantize = false); syncRimShader(height)
            invalidate()
        }
    }

    override fun onDetachedFromWindow() { settleAccent(); releaseCache(); super.onDetachedFromWindow() }
    fun setRadius(px: Float) { if (abs(radius - px) >= 0.1f) { radius = px; rebuildGlowBitmap(width, height); invalidate() } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGlowBitmap(w, h)
        syncGlowFilter(quantize = false)
        syncRimShader(h)
    }

    private fun syncGlowFilter(quantize: Boolean) {
        val key = if (quantize && glowRgb != 0xFFFFFF) (glowRgb and 0xF8F8F8) else glowRgb
        if (glowFilterRgb == key) return
        glowFilterRgb = key
        glowPaint.colorFilter = if (key == 0xFFFFFF) null else LightingColorFilter(0xFF000000.toInt() or key, 0)
    }

    private fun syncRimShader(h: Int) {
        if (h <= 0 || accentAnimator.isRunning) return
        val midColor = if (glowRgb == 0xFFFFFF) 0xE6FFFFFF.toInt() else ColorEngine.liftTowardsWhite(0xFF000000.toInt() or glowRgb, 0.52f)
        if (shaderHeight == h && shaderColor == midColor) return
        shaderHeight = h; shaderColor = midColor
        rimColors[0] = if (glowRgb == 0xFFFFFF) 0xFFFFFFFF.toInt() else ColorEngine.liftTowardsWhite(midColor, 0.72f)
        rimColors[1] = midColor
        rimColors[2] = (midColor and 0x00FFFFFF) or 0x76000000.toInt()
        rim.shader = LinearGradient(
            0f, inset, 0f, maxOf(inset + 1f, h - inset),
            rimColors, RIM_STOPS, Shader.TileMode.CLAMP
        )
    }

    private fun rebuildGlowBitmap(w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val existing = glowBitmap
        if (existing != null && !existing.isRecycled && shadowBitmap != null && !shadowBitmap!!.isRecycled
            && glowCacheW == w && glowCacheH == h && abs(glowCacheRadius - radius) < 0.1f
        ) return existing
        releaseCache()
        val bw = maxOf(2, (w * 0.5f).toInt())
        val bh = maxOf(2, (h * 0.5f).toInt())
        val scale = bw.toFloat() / w.toFloat()

        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.scale(scale, scale)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ringStep + 0.8f }
        val left = inset; val top = inset; val right = w - inset; val bottom = h - inset
        for (i in 0 until GLOW_RINGS) {
            val o = ringStep * (i + 0.5f)
            val t = 1f - i.toFloat() / GLOW_RINGS
            p.color = (Math.round(115f * t * t) shl 24) or 0xFFFFFF
            c.drawRoundRect(left - o, top - o, right + o, bottom + o, radius + o, radius + o, p)
        }

        val shadow = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val sc = Canvas(shadow); sc.scale(scale, scale)
        val sp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ringStep + 1.0f }
        val dropY = 3.0f * density
        for (i in 0 until GLOW_RINGS) {
            val o = ringStep * (i + 0.35f)
            val t = 1f - i.toFloat() / GLOW_RINGS
            sp.color = Math.round(52f * t * t) shl 24
            sc.drawRoundRect(left - o, top + dropY - o * 0.4f, right + o, bottom + dropY + o * 0.8f, radius + o, radius + o, sp)
        }
        // Punch out card interior so shifted downward shadow never bleeds over the top edge of card artwork.
        val punch = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        sc.drawRoundRect(left, top, right, bottom, radius, radius, punch)

        glowBitmap = bmp; shadowBitmap = shadow
        glowCacheW = w; glowCacheH = h; glowCacheRadius = radius
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        val w = width; val h = height
        if (w <= 0 || h <= 0) return
        rect.set(inset, inset, w - inset, h - inset)
        val bmp = glowBitmap?.takeUnless { it.isRecycled } ?: rebuildGlowBitmap(w, h)
        fullBounds.set(0f, 0f, w.toFloat(), h.toFloat())
        shadowBitmap?.takeUnless { it.isRecycled }?.let { canvas.drawBitmap(it, null, fullBounds, shadowPaint) }
        if (bmp != null) {
            glowPaint.alpha = glowAlpha
            canvas.drawBitmap(bmp, null, fullBounds, glowPaint)
        }
        if (rim.shader == null && !accentAnimator.isRunning) syncRimShader(h)
        canvas.drawRoundRect(rect, radius, radius, rim)

        if (sheenProgress in 0f..<1f && rect.width() > 0f && rect.height() > 0f) {
            val sweep = -0.35f + 1.7f * sheenProgress
            val span = maxOf(rect.width(), rect.height()) * 0.45f
            sheenMatrix.setScale(span, span)
            sheenMatrix.postTranslate(rect.left + rect.width() * sweep, rect.top + rect.height() * sweep)
            sheenGradient.setLocalMatrix(sheenMatrix)
            sheen.alpha = Math.round(210f * sin(sheenProgress * PI).toFloat())
            canvas.drawRoundRect(rect, radius, radius, sheen)
        }
    }

    companion object {
        private const val INSET_DP = 9f
        private const val GLOW_RINGS = 5
        private val RIM_STOPS = floatArrayOf(0f, 0.45f, 1f)
    }
}

/** Time-of-day full-screen sky gradient rendered once per minute onto a compact 240x135 bitmap. */
open class SkyView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {
    private var intensity = 0
    private var lastMinute = -1
    private var texture: Bitmap? = null
    private var drawable: BitmapDrawable? = null

    override fun hasOverlappingRendering(): Boolean = false

    fun setIntensity(percent: Int) {
        intensity = percent.coerceIn(0, 100)
        alpha = intensity / 100f
        visibility = if (intensity == 0) GONE else VISIBLE
        if (intensity > 0) render(true) else releaseTexture()
    }

    fun update() { if (intensity > 0 && visibility == VISIBLE) render(false) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (intensity > 0) render(true) }
    override fun onDetachedFromWindow() { releaseTexture(); super.onDetachedFromWindow() }

    private fun releaseTexture() {
        background = null; drawable = null; lastMinute = -1
        texture?.takeUnless { it.isRecycled }?.recycle(); texture = null
    }

    private fun render(force: Boolean) {
        val now = Calendar.getInstance()
        val minute = Sky.minuteOfDay(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
        if (!force && minute == lastMinute) return
        lastMinute = minute
        val lat = context.getString(R.string.latitude); val lon = context.getString(R.string.longitude)
        val sun = if (lat.isNotEmpty() && lon.isNotEmpty()) {
            runCatching { Sun.riseAndSet(LocalDate.now(), lat.toDouble(), lon.toDouble(), ZoneId.systemDefault()) }.getOrNull()
        } else null
        val sky = if (sun == null) Sky.at(minute) else Sky.at(minute, sun[0], sun[1])
        val bmp = texture ?: Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888).also { texture = it }
        val canvas = Canvas(bmp).apply { drawColor(0, PorterDuff.Mode.CLEAR) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = LinearGradient(0f, 0f, 0f, TEX_H.toFloat(), intArrayOf(sky.top, sky.mid, sky.bottom), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, TEX_W.toFloat(), TEX_H.toFloat(), paint)
        if (sky.sun > 0) {
            val warm = ColorEngine.lerpArgb(sky.bottom, 0xFFFFD9A0.toInt(), 0.65f)
            paint.shader = RadialGradient(
                sky.sunX * TEX_W, TEX_H * 0.80f, TEX_W * 0.55f,
                intArrayOf((sky.sun shl 24) or (warm and 0x00FFFFFF), warm and 0x00FFFFFF),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, TEX_W.toFloat(), TEX_H.toFloat(), paint)
        }
        if (drawable == null) {
            drawable = BitmapDrawable(resources, bmp).apply { setDither(true); isFilterBitmap = true; gravity = Gravity.FILL }
            background = drawable
        }
        invalidate()
    }

    companion object { private const val TEX_W = 240; private const val TEX_H = 135 }
}

/** Soft top-edge fade for scrolled rows; allocates hardware layer lazily only when scroll > 0. */
class TopFade private constructor(private val length: Float) : RecyclerView.ItemDecoration() {
    private val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    private var shaderHeight = -1f

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val fade = height(parent.computeVerticalScrollOffset(), length)
        if (fade <= 0f) return
        if (parent.layerType != View.LAYER_TYPE_HARDWARE) { parent.setLayerType(View.LAYER_TYPE_HARDWARE, null); return }
        if (fade != shaderHeight) {
            paint.shader = LinearGradient(0f, 0f, 0f, fade, 0xFF000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
            shaderHeight = fade
        }
        c.drawRect(0f, 0f, parent.width.toFloat(), fade, paint)
    }

    companion object {
        fun attach(grid: RecyclerView, length: Float) {
            grid.addItemDecoration(TopFade(length))
            grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    val desired = if (rv.computeVerticalScrollOffset() > 0) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE
                    if (rv.layerType != desired) rv.setLayerType(desired, null)
                }
            })
        }

        fun height(scrolled: Int, length: Float): Float = scrolled.toFloat().coerceIn(0f, length)
    }
}

/** Softened 96x54 cinematic artwork backdrop generator backed by zero-copy RustCore. */
object HeroArt {
    const val W = 96
    const val H = 54
    private const val SATURATION = 1.7f

    fun from(live: Drawable?): Bitmap? {
        if (live == null) return null
        val d = live.constantState?.newDrawable()?.mutate() ?: live
        val saved = Rect(d.bounds)
        val half = Bitmap.createBitmap(W * 2, H * 2, Bitmap.Config.ARGB_8888)
        Canvas(half).apply { drawColor(Color.BLACK); d.setBounds(0, 0, half.width, half.height); d.draw(this) }
        d.bounds = saved
        val small = Bitmap.createScaledBitmap(half, W, H, true); half.recycle()

        val out = if (small.isMutable) small else small.copy(Bitmap.Config.ARGB_8888, true).also { small.recycle() }
        RustCore.heroArtInPlace(out, SATURATION)
        return out
    }
}

/** Zero-allocation jewel-cut inner Fresnel hairline bevel for app tiles (supports concentric 1:1 minimal pucks). */
internal class TileRimDrawable(private val density: Float, private var cornerRadiusDp: Int) : Drawable() {
    private val strokeW = 0.9f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
    }
    private val rect = RectF()
    private var radiusPx = 22f * density
    private var rimAlpha = 255
    private var focusAmount = 0f
    private var accentArgb = 0
    private var minimalPuckBodyPx = 0

    fun setMinimalPuckBodyPx(bodyPx: Int) {
        val clamped = maxOf(0, bodyPx)
        if (minimalPuckBodyPx == clamped) return
        minimalPuckBodyPx = clamped
        updateGeometry(bounds)
        invalidateSelf()
    }

    fun setCornerRadiusDp(dp: Int) {
        if (cornerRadiusDp == dp) return
        cornerRadiusDp = dp
        val b = bounds
        if (!b.isEmpty) {
            updateGeometry(b)
            invalidateSelf()
        }
    }

    fun setFocusAmount(amount: Float) {
        val clamped = amount.coerceIn(0f, 1f)
        if (abs(focusAmount - clamped) < 0.01f) return
        focusAmount = clamped
        invalidateSelf()
    }

    fun setAccentTint(argb: Int) {
        val rgb = argb and 0x00FFFFFF
        if (accentArgb == rgb) return
        accentArgb = rgb
        rebuildShader()
        invalidateSelf()
    }

    private fun rebuildShader() {
        if (rect.height() <= 0f) return
        val baseColors = OpticalGlass.fresnelColors(0x5A, 0x1A, 0x08, 0x20)
        val colors = if (accentArgb == 0) baseColors else intArrayOf(
            OpticalGlass.blendAmbient(baseColors[0], accentArgb, 0.35f),
            OpticalGlass.blendAmbient(baseColors[1], accentArgb, 0.40f),
            baseColors[2],
            OpticalGlass.blendAmbient(baseColors[3], accentArgb, 0.30f)
        )
        paint.shader = LinearGradient(
            0f, rect.top, 0f, maxOf(rect.top + 1f, rect.bottom),
            colors, OpticalGlass.FRESNEL_STOPS, Shader.TileMode.CLAMP
        )
    }

    private fun updateGeometry(bounds: Rect) {
        if (bounds.isEmpty) return
        val half = strokeW * 0.5f
        if (minimalPuckBodyPx > 0) {
            val s = minOf(minimalPuckBodyPx.toFloat(), minOf(bounds.width(), bounds.height()).toFloat())
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            rect.set(cx - s * 0.5f + half, cy - s * 0.5f + half, cx + s * 0.5f - half, cy + s * 0.5f - half)
            radiusPx = maxOf(0f, com.gathin.tvhome.icons.TileArtworkEngine.minimalPuckRadiusPx(s.toInt()) - half)
        } else {
            rect.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
            radiusPx = maxOf(0f, AppAdapter.cornerRadius(bounds.width(), density, cornerRadiusDp) - half)
        }
        rebuildShader()
    }

    override fun onBoundsChange(bounds: Rect) = updateGeometry(bounds)

    override fun draw(canvas: Canvas) {
        if (rimAlpha <= 0 || rect.width() <= 0f || rect.height() <= 0f) return
        val factor = if (minimalPuckBodyPx > 0) focusAmount * 0.65f else (0.62f + 0.38f * focusAmount)
        val a = Math.round(rimAlpha * factor)
        if (a <= 0) return
        paint.alpha = a
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
    }

    override fun setAlpha(alpha: Int) {
        if (rimAlpha != alpha) { rimAlpha = alpha; invalidateSelf() }
    }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
