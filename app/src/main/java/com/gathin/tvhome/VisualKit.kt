package com.gathin.tvhome

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.LightingColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.RecyclerView
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Luminous focus highlight frame with half-res pre-baked outer glow and zero FBO thrashing. */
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
    private var radius = 14f * density
    private var glowRgb = 0xFFFFFF
    private var glowAlpha = 0x22
    private var targetRgb = 0xFFFFFF
    private var targetAlpha = 0x22
    private var startAccentArgb = 0x22FFFFFF
    private var endAccentArgb = 0x22FFFFFF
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

    // Reused animator eliminates per-keypress ValueAnimator + 2 listener allocations on D-pad focus moves.
    private val accentAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.FOCUS_ACCENT_MS.toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener {
            val mixed = ColorEngine.lerpArgb(startAccentArgb, endAccentArgb, it.animatedFraction)
            glowAlpha = (mixed ushr 24) and 0xFF; glowRgb = mixed and 0xFFFFFF
            syncGlowFilter(quantize = true); rim.shader = null; shaderColor = 0
            rim.color = if (glowRgb == 0xFFFFFF) 0xFFFFFFFF.toInt() else ColorEngine.liftTowardsWhite(0xFF000000.toInt() or glowRgb, 0.45f)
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
        duration = Motion.SHEEN_SWEEP_MS.toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener { sheenProgress = it.animatedFraction; invalidate() }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                if (sheenProgress >= 0f) { sheenProgress = -1f; invalidate() }
            }
        })
    }

    override fun hasOverlappingRendering(): Boolean = false

    fun setHardwareLayer(@Suppress("UNUSED_PARAMETER") enabled: Boolean) {
        // Pre-baked glow bitmap + single-quad draw avoids FBO alloc/destroy stalls on Mali-G31.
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
        accentAnimator.start()
    }

    fun triggerSheen(animate: Boolean) {
        cancelSheen()
        if (!animate || !isAttachedToWindow || visibility != VISIBLE) return
        sheenProgress = 0f; sheenAnimator.start()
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
        ) {
            return existing
        }
        releaseCache()
        val bw = maxOf(2, (w * 0.5f).toInt())
        val bh = maxOf(2, (h * 0.5f).toInt())
        val scale = bw.toFloat() / w.toFloat()

        // 1. Pre-baked soft ambient back-glow (wide low-saturation halo around physical card perimeter).
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(scale, scale)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = ringStep + 0.8f
        }
        val left = inset; val top = inset; val right = w - inset; val bottom = h - inset
        for (i in 0 until GLOW_RINGS) {
            val o = ringStep * (i + 0.5f)
            val t = 1f - i.toFloat() / GLOW_RINGS
            val falloff = t * t
            p.color = (Math.round(115f * falloff) shl 24) or 0xFFFFFF
            c.drawRoundRect(left - o, top - o, right + o, bottom + o, radius + o, radius + o, p)
        }

        // 2. Pre-baked soft downward contact shadow for floating 3D depth (0 real-time blur, 0 FBOs).
        val shadow = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val sc = Canvas(shadow)
        sc.scale(scale, scale)
        val sp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = ringStep + 1.0f
        }
        val dropY = 3.0f * density
        for (i in 0 until GLOW_RINGS) {
            val o = ringStep * (i + 0.35f)
            val t = 1f - i.toFloat() / GLOW_RINGS
            val alpha = Math.round(52f * t * t)
            sp.color = alpha shl 24
            sc.drawRoundRect(left - o, top + dropY - o * 0.4f, right + o, bottom + dropY + o * 0.8f, radius + o, radius + o, sp)
        }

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
        // Outer apron is 10dp (FocusHighlight paddingDp); rim hugs tightly 1dp outside card edge (INSET = 9dp).
        private const val INSET_DP = 9f
        private const val GLOW_RINGS = 5
        private val RIM_STOPS = floatArrayOf(0f, 0.45f, 1f)
    }
}

/** Time-of-day full-screen sky gradient rendered once per minute onto a compact 480x270 bitmap. */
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

/** Focus destination in viewport and content coordinates; independent of animation progress. */
class FocusAnchor {
    var x = 0f
    var y = 0f
    var shiftX = 0f
    var shiftY = 0f

    fun moveTo(nextX: Float, nextY: Float): Boolean {
        if (abs(x - nextX) <= 0.5f && abs(y - nextY) <= 0.5f) return false
        x = nextX; y = nextY; return true
    }

    fun scrollBy(dx: Int, dy: Int) { x -= dx; y -= dy; shiftX -= dx; shiftY -= dy }
    fun reset(x: Float, y: Float) { this.x = x; this.y = y; shiftX = 0f; shiftY = 0f }
    fun contentX(): Float = x - shiftX
    fun contentY(): Float = y - shiftY
}

/** Reusable spring + damped directional micro-tilt per visible tile; zero per-frame allocation. */
class TileMotion internal constructor(
    private val card: View,
    private val banner: View?,
    private val icon: View?,
    focusScale: Float,
    density: Float,
    bounce: Boolean,
    dock: Boolean,
    private val rim: TileRimDrawable? = null
) {
    constructor(card: View, focusScale: Float, density: Float, bounce: Boolean, dock: Boolean) :
        this(card, null, null, focusScale, density, bounce, dock, null)

    private val scaleDelta = focusScale - 1f
    private val elevation = DOCK_LIFT_DP * density
    private val parallaxPx = PARALLAX_DP * density
    private val densityPx = density
    private var lift = if (dock) elevation else 0f
    internal var amount = 0f
    private var target = 0f
    internal var tiltX = 0f
    internal var tiltY = 0f
    internal var bumpX = 0f
    internal var bumpY = 0f

    private val spring = SpringAnimation(this, AMOUNT_PROP).also { Motion.configureTileFocus(it, bounce) }
    private var tiltSpringX: SpringAnimation? = null
    private var tiltSpringY: SpringAnimation? = null
    private var bumpSpringX: SpringAnimation? = null
    private var bumpSpringY: SpringAnimation? = null

    private fun requireTiltX() = tiltSpringX ?: SpringAnimation(this, TILT_X_PROP).also { Motion.configureTileTilt(it); tiltSpringX = it }
    private fun requireTiltY() = tiltSpringY ?: SpringAnimation(this, TILT_Y_PROP).also { Motion.configureTileTilt(it); tiltSpringY = it }
    private fun requireBumpX() = bumpSpringX ?: SpringAnimation(this, BUMP_X_PROP).also { Motion.configureEdgeBump(it); bumpSpringX = it }
    private fun requireBumpY() = bumpSpringY ?: SpringAnimation(this, BUMP_Y_PROP).also { Motion.configureEdgeBump(it); bumpSpringY = it }

    fun setDock(dock: Boolean) {
        val next = if (dock) elevation else 0f
        if (lift != next) { lift = next; apply(amount) }
    }

    fun moveTo(value: Float, animate: Boolean) {
        if (!animate) { target = value; spring.cancel(); apply(value); syncLayerType() }
        else if (value != target || (!spring.isRunning && abs(value - amount) > 0.002f)) {
            target = value; spring.animateToFinalPosition(value); syncLayerType()
        }
    }

    fun impulse(dirX: Int, dirY: Int, animate: Boolean) {
        if (!animate || (dirX == 0 && dirY == 0)) { clearTilt(); return }
        if (dirX != 0) {
            val s = if (dirX > 0) 1f else -1f
            tiltX = s * 0.65f
            requireTiltX().apply { setStartValue(tiltX); setStartVelocity(s * 3.5f); animateToFinalPosition(0f) }
        }
        if (dirY != 0) {
            val s = if (dirY > 0) 1f else -1f
            tiltY = s * 0.65f
            requireTiltY().apply { setStartValue(tiltY); setStartVelocity(s * 3.5f); animateToFinalPosition(0f) }
        }
        applyTilt(); syncLayerType()
    }

    /** Tactile rubber-band bump on dead-end boundary keys without disturbing elevation lift or focus scale. */
    fun bump(dirX: Int, dirY: Int, animate: Boolean) {
        if (!animate || (dirX == 0 && dirY == 0)) return
        if (dirX != 0) {
            val offset = Motion.edgeBumpOffsetPx(dirX, densityPx)
            val vel = (if (dirX > 0) 1f else -1f) * Motion.EDGE_BUMP_VELOCITY_DP * densityPx
            bumpX = offset
            requireBumpX().apply { cancel(); setStartValue(offset); setStartVelocity(vel); animateToFinalPosition(0f) }
            val s = if (dirX > 0) 1f else -1f
            tiltX = s * 0.42f
            requireTiltX().apply { setStartValue(tiltX); setStartVelocity(s * 2.2f); animateToFinalPosition(0f) }
        }
        if (dirY != 0) {
            val offset = Motion.edgeBumpOffsetPx(dirY, densityPx)
            val vel = (if (dirY > 0) 1f else -1f) * Motion.EDGE_BUMP_VELOCITY_DP * densityPx
            bumpY = offset
            requireBumpY().apply { cancel(); setStartValue(offset); setStartVelocity(vel); animateToFinalPosition(0f) }
            val s = if (dirY > 0) 1f else -1f
            tiltY = s * 0.42f
            requireTiltY().apply { setStartValue(tiltY); setStartVelocity(s * 2.2f); animateToFinalPosition(0f) }
        }
        applyTranslation(); applyTilt()
    }

    fun settle() { clearTilt(); clearBump(); moveTo(target, false) }
    fun reset() { clearTilt(); clearBump(); moveTo(0f, false) }

    private fun clearTilt() {
        tiltSpringX?.cancel(); tiltSpringY?.cancel()
        if (tiltX != 0f || tiltY != 0f) { tiltX = 0f; tiltY = 0f; applyTilt() }
        syncLayerType()
    }

    private fun clearBump() {
        bumpSpringX?.cancel(); bumpSpringY?.cancel()
        if (bumpX != 0f || bumpY != 0f) { bumpX = 0f; bumpY = 0f; applyTranslation() }
    }

    private fun syncLayerType() {
        // Direct RenderNode 2D transforms avoid 5x per-keypress FBO alloc/destroy stalls on Mali-G31.
        if (card.layerType != View.LAYER_TYPE_NONE) card.setLayerType(View.LAYER_TYPE_NONE, null)
    }

    internal fun applyTranslation() {
        card.translationX = bumpX
        card.translationY = -lift * amount + bumpY
    }

    internal fun apply(value: Float) {
        amount = value
        val scale = 1f + scaleDelta * value
        card.scaleX = scale; card.scaleY = scale
        applyTranslation()
        // Smooth continuous Z-axis elevation (eliminates abrupt step jump at 0.7 threshold).
        val targetZ = elevation * value.coerceIn(0f, 1.15f)
        if (abs(card.translationZ - targetZ) > 0.05f) card.translationZ = targetZ
        rim?.setFocusAmount(value)
    }

    internal fun applyTilt() {
        card.rotationY = tiltDegrees(tiltX); card.rotationX = -tiltDegrees(tiltY)
        banner?.let { it.translationX = parallaxOffset(-tiltX, parallaxPx); it.translationY = parallaxOffset(-tiltY, parallaxPx) }
        icon?.let { it.translationX = parallaxOffset(-tiltX, parallaxPx * 1.25f); it.translationY = parallaxOffset(-tiltY, parallaxPx * 1.25f) }
    }

    companion object {
        const val DOCK_LIFT_DP = 8f
        const val MAX_TILT_DEG = 2.8f
        const val PARALLAX_DP = 2.5f

        private val AMOUNT_PROP = object : FloatPropertyCompat<TileMotion>("tileEmphasis") {
            override fun getValue(o: TileMotion) = o.amount
            override fun setValue(o: TileMotion, v: Float) = o.apply(v)
        }
        private val TILT_X_PROP = object : FloatPropertyCompat<TileMotion>("tileTiltX") {
            override fun getValue(o: TileMotion) = o.tiltX
            override fun setValue(o: TileMotion, v: Float) { o.tiltX = v; o.applyTilt() }
        }
        private val TILT_Y_PROP = object : FloatPropertyCompat<TileMotion>("tileTiltY") {
            override fun getValue(o: TileMotion) = o.tiltY
            override fun setValue(o: TileMotion, v: Float) { o.tiltY = v; o.applyTilt() }
        }
        private val BUMP_X_PROP = object : FloatPropertyCompat<TileMotion>("tileBumpX") {
            override fun getValue(o: TileMotion) = o.bumpX
            override fun setValue(o: TileMotion, v: Float) { o.bumpX = v; o.applyTranslation() }
        }
        private val BUMP_Y_PROP = object : FloatPropertyCompat<TileMotion>("tileBumpY") {
            override fun getValue(o: TileMotion) = o.bumpY
            override fun setValue(o: TileMotion, v: Float) { o.bumpY = v; o.applyTranslation() }
        }

        fun influence(position: Int, focused: Int): Float = when {
            focused < 0 -> 0f
            else -> when (abs(position - focused)) { 0 -> 1f; 1 -> 0.32f; 2 -> 0.06f; else -> 0f }
        }

        fun tiltDegrees(impulse: Float): Float = (impulse * MAX_TILT_DEG).coerceIn(-MAX_TILT_DEG, MAX_TILT_DEG)
        fun parallaxOffset(impulse: Float, maxPx: Float): Float = (impulse * maxPx).coerceIn(-maxPx, maxPx)
    }
}

/** Unified focus-frame geometry, spring tracking, and scroll compensation for Home grid & Library shelf. */
class FocusHighlight(
    private val root: ViewGroup,
    private val grid: RecyclerView,
    private val glass: GlassView,
    private val animations: Boolean,
    private val reduced: Boolean,
    overshoot: Boolean,
    advancedEffects: Boolean,
    private var cornerRadius: Int,
    private val scaleRadiusWithTile: Boolean,
    paddingDp: Float
) : AutoCloseable {
    internal constructor(root: ViewGroup, grid: RecyclerView, glass: GlassView, config: Config) : this(
        root, grid, glass, config.animations, config.reducedMotion, config.focusOvershoot,
        config.advancedEffects, Config.cardCornerRadiusDp(config.cardCornerRadius), true, 10f
    )

    private val density = root.resources.displayMetrics.density
    private val pad = paddingDp * density
    private val rect = Rect()
    internal val anchor = FocusAnchor()
    private val springX = SpringAnimation(this, CONTENT_X_PROP)
        .also { Motion.configureFocusHighlight(it, overshoot, advancedEffects, reduced) }
    private val springY = SpringAnimation(this, CONTENT_Y_PROP)
        .also { Motion.configureFocusHighlight(it, overshoot, advancedEffects, reduced) }

    internal fun contentTranslationX(): Float = glass.translationX - anchor.shiftX
    internal fun setContentTranslationX(value: Float) { glass.translationX = value + anchor.shiftX }
    internal fun contentTranslationY(): Float = glass.translationY - anchor.shiftY
    internal fun setContentTranslationY(value: Float) { glass.translationY = value + anchor.shiftY }

    private var card: View? = null
    private var scale = 1f
    private var lift = 0f
    private var shown = false

    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refit() }
    private val scroll = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (!shown) return
            anchor.scrollBy(dx, dy)
            glass.translationX -= dx; glass.translationY -= dy
        }
    }

    init { grid.addOnScrollListener(scroll); grid.addOnLayoutChangeListener(layout) }

    fun focus(card: View, scale: Float, lift: Float): Int {
        this.card = card; this.scale = scale; this.lift = lift; fit(); return rect.top
    }

    fun setCornerRadius(cornerRadiusDp: Int) {
        if (cornerRadius != cornerRadiusDp) { cornerRadius = cornerRadiusDp; refit() }
    }

    private fun refit() { card?.let { if (it.isFocused && it.isAttachedToWindow) fit() } }

    private fun fit() {
        val c = card ?: return
        if (c.width <= 0 || c.parent == null) return
        rect.set(0, 0, c.width, c.height)
        root.offsetDescendantRectToMyCoords(c, rect)
        val w = (c.width * scale + 2 * pad).toInt(); val h = (c.height * scale + 2 * pad).toInt()
        if (glass.layoutParams.width != w || glass.layoutParams.height != h) {
            glass.layoutParams = glass.layoutParams.apply { width = w; height = h }
        }
        glass.setRadius(if (scaleRadiusWithTile) AppAdapter.cornerRadius(c.width, density, cornerRadius) * scale else cornerRadius * density)
        val x = rect.exactCenterX() - w / 2f; val y = rect.exactCenterY() - h / 2f - lift
        if (!shown) {
            springX.cancel(); springY.cancel(); anchor.reset(x, y)
            glass.translationX = x; glass.translationY = y
            glass.animate().withEndAction(null).cancel(); glass.setHardwareLayer(true)
            if (animations && !reduced) glass.animate().alpha(1f).setDuration(Motion.FOCUS_FADE_IN_MS.toLong()).start() else glass.alpha = 1f
            shown = true
        } else if (anchor.moveTo(x, y)) {
            if (animations) {
                springX.animateToFinalPosition(anchor.contentX()); springY.animateToFinalPosition(anchor.contentY())
                glass.triggerSheen(!reduced)
            } else settle()
        }
    }

    fun bump(dirX: Int, dirY: Int) {
        if (!shown || !animations || reduced || (dirX == 0 && dirY == 0)) return
        if (dirX != 0) {
            val offset = Motion.edgeBumpOffsetPx(dirX, density)
            val vel = (if (dirX > 0) 1f else -1f) * Motion.EDGE_BUMP_VELOCITY_DP * density
            springX.cancel(); springX.setStartValue(anchor.contentX() + offset); springX.setStartVelocity(vel)
            springX.animateToFinalPosition(anchor.contentX())
        }
        if (dirY != 0) {
            val offset = Motion.edgeBumpOffsetPx(dirY, density)
            val vel = (if (dirY > 0) 1f else -1f) * Motion.EDGE_BUMP_VELOCITY_DP * density
            springY.cancel(); springY.setStartValue(anchor.contentY() + offset); springY.setStartVelocity(vel)
            springY.animateToFinalPosition(anchor.contentY())
        }
    }

    fun hide(animate: Boolean) {
        card = null; glass.cancelSheen()
        if (!shown && animate) return
        shown = false; springX.cancel(); springY.cancel(); glass.animate().withEndAction(null).cancel()
        if (animate && animations && !reduced) {
            glass.animate().alpha(0f).setDuration(Motion.FOCUS_FADE_OUT_MS.toLong()).withEndAction { if (!shown) glass.setHardwareLayer(false) }.start()
        } else { glass.alpha = 0f; glass.setHardwareLayer(false) }
    }

    fun settle() {
        springX.cancel(); springY.cancel(); glass.animate().withEndAction(null).cancel(); glass.settleAccent()
        glass.alpha = if (shown) 1f else 0f; glass.setHardwareLayer(shown)
        if (shown) { glass.translationX = anchor.x; glass.translationY = anchor.y }
    }

    override fun close() { hide(false); grid.removeOnScrollListener(scroll); grid.removeOnLayoutChangeListener(layout) }

    companion object {
        private val CONTENT_X_PROP = object : FloatPropertyCompat<FocusHighlight>("focusContentX") {
            override fun getValue(h: FocusHighlight) = h.contentTranslationX()
            override fun setValue(h: FocusHighlight, v: Float) = h.setContentTranslationX(v)
        }
        private val CONTENT_Y_PROP = object : FloatPropertyCompat<FocusHighlight>("focusContentY") {
            override fun getValue(h: FocusHighlight) = h.contentTranslationY()
            override fun setValue(h: FocusHighlight, v: Float) = h.setContentTranslationY(v)
        }
    }
}

/** Shared launch transition (card-origin clip reveal when anchored) and press feedback helpers. */
object LaunchMotion {
    fun options(context: Context, enabled: Boolean, reduced: Boolean): Bundle? =
        options(null, context, enabled, reduced)

    fun options(anchor: View?, context: Context, enabled: Boolean, reduced: Boolean): Bundle? {
        if (!enabled) return null
        if (!reduced && anchor != null && anchor.width > 0 && anchor.height > 0 && anchor.isAttachedToWindow) {
            return ActivityOptions.makeClipRevealAnimation(anchor, 0, 0, anchor.width, anchor.height).toBundle()
        }
        return ActivityOptions.makeCustomAnimation(
            context,
            if (reduced) R.anim.app_open_reduced_enter else R.anim.app_open_enter,
            if (reduced) R.anim.app_open_reduced_exit else R.anim.app_open_exit
        ).toBundle()
    }

    fun confirmKey(code: Int): Boolean =
        code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    fun press(card: View, pressed: Boolean, focusedScale: Float, reduced: Boolean) {
        card.animate().cancel()
        val scale = focusedScale * if (pressed) 0.955f else 1f
        card.animate().scaleX(scale).scaleY(scale)
            .setDuration(Motion.duration(reduced, if (pressed) Motion.PRESS_DOWN_MS else Motion.PRESS_RELEASE_MS).toLong())
            .setInterpolator(Motion.PRESS_CURVE).start()
    }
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
        // Render directly at 2x target (192x108 -> 96x54): 75% less transient bitmap allocation than 4x with identical blur.
        val half = Bitmap.createBitmap(W * 2, H * 2, Bitmap.Config.ARGB_8888)
        Canvas(half).apply { drawColor(Color.BLACK); d.setBounds(0, 0, half.width, half.height); d.draw(this) }
        d.bounds = saved
        val small = Bitmap.createScaledBitmap(half, W, H, true); half.recycle()

        val out = if (small.isMutable) small else small.copy(Bitmap.Config.ARGB_8888, true).also { small.recycle() }
        RustCore.heroArtInPlace(out, SATURATION)
        return out
    }
}

/**
 * Zero-allocation optical tile foreground:
 * 1. Luminance Hierarchy veil: gently dims unfocused tiles (~15% cool scrim) so harsh white banners
 *    recede while the focused tile blooms to 100% full dynamic range.
 * 2. Jewel-cut inner Fresnel hairline bevel unified across dark and light banners.
 */
internal class TileRimDrawable(private val density: Float, private var cornerRadiusDp: Int) : Drawable() {
    private val strokeW = 0.85f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
    }
    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val fillRect = RectF()
    private var radiusPx = 14f * density
    private var fillRadiusPx = 14f * density
    private var rimAlpha = 255
    private var focusAmount = 0f

    fun setCornerRadiusDp(dp: Int) {
        if (cornerRadiusDp == dp) return
        cornerRadiusDp = dp
        val b = bounds
        if (!b.isEmpty) {
            fillRadiusPx = AppAdapter.cornerRadius(b.width(), density, cornerRadiusDp)
            radiusPx = maxOf(0f, fillRadiusPx - strokeW * 0.5f)
            invalidateSelf()
        }
    }

    fun setFocusAmount(amount: Float) {
        val clamped = amount.coerceIn(0f, 1f)
        if (abs(focusAmount - clamped) < 0.01f) return
        focusAmount = clamped
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        val half = strokeW * 0.5f
        fillRect.set(bounds)
        rect.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
        fillRadiusPx = AppAdapter.cornerRadius(bounds.width(), density, cornerRadiusDp)
        radiusPx = maxOf(0f, fillRadiusPx - half)
        paint.shader = LinearGradient(
            0f, rect.top, 0f, maxOf(rect.top + 1f, rect.bottom),
            OpticalGlass.fresnelColors(0x4E, 0x18, 0x08, 0x1C),
            OpticalGlass.FRESNEL_STOPS,
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        if (rimAlpha <= 0 || rect.width() <= 0f || rect.height() <= 0f) return
        // Unfocused luminance dimming: ~15% cool obsidian veil at rest, smoothly clearing to 0% on focus.
        val veilAlpha = Math.round(38f * (1f - focusAmount) * (rimAlpha / 255f))
        if (veilAlpha > 1) {
            veilPaint.color = (veilAlpha shl 24) or 0x060910
            canvas.drawRoundRect(fillRect, fillRadiusPx, fillRadiusPx, veilPaint)
        }
        paint.alpha = Math.round(rimAlpha * (0.72f + 0.28f * focusAmount))
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
    }

    override fun setAlpha(alpha: Int) {
        if (rimAlpha != alpha) { rimAlpha = alpha; invalidateSelf() }
    }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Shared glass surface and focus policy for native dialogs. */
class GlassDialogBuilder(context: Context) : AlertDialog.Builder(context) {
    override fun create(): AlertDialog = super.create().apply {
        setOnShowListener {
            window?.decorView?.let { GlassSurface.apply(it, false); FocusMotion.install(it) }
        }
    }
}

/** Resolves the shared UI typeface for code-created views, including locale-specific font fallback. */
object UiFont {
    fun get(context: Context): Typeface {
        val res = context.resources
        val value = TypedValue().also { res.getValue(R.string.font_ui, it, true) }
        val name = value.string.toString()
        return if (name.startsWith("res/")) res.getFont(value.resourceId) else Typeface.create(name, Typeface.NORMAL)
    }
}
