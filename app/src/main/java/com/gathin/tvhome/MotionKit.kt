@file:JvmName("MotionKit")

package com.gathin.tvhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.AbsListView
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference

/** Unified TV motion language: single source of truth for spring physics, curves, and layer choreography. */
internal object Motion {
    const val FOCUS_STIFFNESS = 520f
    const val FOCUS_DAMPING = 0.86f
    const val HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV = 380f
    const val HIGHLIGHT_OVERSHOOT_DAMPING_ADV = 0.85f
    const val HIGHLIGHT_OVERSHOOT_STIFFNESS = 340f
    const val HIGHLIGHT_OVERSHOOT_DAMPING = 0.82f
    const val HIGHLIGHT_CRISP_STIFFNESS_ADV = 520f
    const val HIGHLIGHT_CRISP_STIFFNESS = 440f
    const val DOCK_STRETCH_STIFFNESS = 240f
    const val DOCK_STRETCH_DAMPING = 0.95f
    const val DOCK_LIGHT_STIFFNESS = 320f
    const val DOCK_LIGHT_DAMPING = 0.88f
    const val DOCK_PAGE_STIFFNESS = 360f
    const val DOCK_PAGE_DAMPING = 0.86f
    const val TILE_TILT_STIFFNESS = 260f
    const val TILE_TILT_DAMPING = 0.72f
    const val EDGE_BUMP_STIFFNESS = 680f
    const val EDGE_BUMP_DAMPING = 0.58f
    const val EDGE_BUMP_DP = 3.6f
    const val EDGE_BUMP_VELOCITY_DP = 140f
    const val DRAWER_SPRING_STIFFNESS = 520f
    const val DRAWER_SPRING_DAMPING = 0.90f
    const val PAGE_SPRING_STIFFNESS = 480f
    const val PAGE_SPRING_DAMPING = 0.88f
    const val SWITCH_SPRING_STIFFNESS = 640f
    const val SWITCH_SPRING_DAMPING = 0.72f
    const val STEPPER_SPRING_STIFFNESS = 580f
    const val STEPPER_SPRING_DAMPING = 0.82f
    const val DEPTH_PUSHBACK_STIFFNESS = 520f
    const val DEPTH_PUSHBACK_DAMPING = 0.94f
    const val DEPTH_PUSHBACK_SCALE = 0.968f
    const val DEPTH_PUSHBACK_SHIFT_DP = 12f
    const val ROW_MS = 320
    const val FOCUS_FADE_IN_MS = 180
    const val FOCUS_FADE_OUT_MS = 160
    const val FOCUS_ACCENT_MS = 220
    const val DOCK_POOL_COLOR_MS = 240
    const val SHEEN_SWEEP_MS = 340
    const val VERSE_REVEAL_MS = 260
    const val TILE_FOCUS_IN_MS = 200
    const val TILE_FOCUS_OUT_MS = 160
    const val TILE_REDUCED_OUT_MS = 60
    const val PRESS_DOWN_MS = 70
    const val PRESS_RELEASE_MS = 140
    const val POPUP_DROP_IN_MS = 220
    const val DIALOG_REVEAL_MS = 180
    const val DRAWER_ENTER_MS = 250
    const val DRAWER_EXIT_MS = 180
    const val REDUCED_MS = 90
    const val REDUCED_STIFFNESS = 15000f
    const val REDUCED_MIN_CHANGE = 2f

    val ROW_CURVE: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val DECEL_SOFT: Interpolator = DecelerateInterpolator()
    val DECEL_CRISP: Interpolator = DecelerateInterpolator(1.6f)
    val DECEL_STRONG: Interpolator = DecelerateInterpolator(1.8f)
    val PRESS_CURVE: Interpolator = DecelerateInterpolator(1.5f)

    data class Policy(
        val animations: Boolean,
        val reducedMotion: Boolean,
        val overshoot: Boolean,
        val advancedEffects: Boolean
    )

    fun reduce(s: SpringAnimation) {
        s.spring = SpringForce().setStiffness(REDUCED_STIFFNESS).setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY)
        s.minimumVisibleChange = REDUCED_MIN_CHANGE
    }

    fun configureFocusHighlight(s: SpringAnimation, overshoot: Boolean, adv: Boolean, reduced: Boolean) {
        if (reduced) { reduce(s); return }
        s.spring = SpringForce().setStiffness(highlightStiffness(overshoot, adv)).setDampingRatio(highlightDamping(overshoot, adv))
    }

    fun highlightStiffness(overshoot: Boolean, adv: Boolean) =
        if (overshoot) (if (adv) HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV else HIGHLIGHT_OVERSHOOT_STIFFNESS)
        else (if (adv) HIGHLIGHT_CRISP_STIFFNESS_ADV else HIGHLIGHT_CRISP_STIFFNESS)

    fun highlightDamping(overshoot: Boolean, adv: Boolean) =
        if (!overshoot) 1f else if (adv) HIGHLIGHT_OVERSHOOT_DAMPING_ADV else HIGHLIGHT_OVERSHOOT_DAMPING

    fun configureDockStretch(s: SpringAnimation) = spring(s, 0f, 240f, 0.95f, 0.003f)
    fun configureDockLight(s: SpringAnimation) = spring(s, null, 320f, 0.88f, 0.5f)
    fun configureDockPage(s: SpringAnimation) = spring(s, null, 360f, 0.86f, 0.005f)
    fun configureTileTilt(s: SpringAnimation) = spring(s, 0f, 260f, 0.72f, 0.01f)
    fun configureTileFocus(s: SpringAnimation, bounce: Boolean) =
        spring(s, 0f, FOCUS_STIFFNESS, if (bounce) FOCUS_DAMPING else 1f, 0.002f)
    fun configureEdgeBump(s: SpringAnimation) =
        spring(s, 0f, EDGE_BUMP_STIFFNESS, EDGE_BUMP_DAMPING, 0.25f)
    fun configureSwitch(s: SpringAnimation) =
        spring(s, 0f, SWITCH_SPRING_STIFFNESS, SWITCH_SPRING_DAMPING, 0.004f)
    fun configureStepper(s: SpringAnimation) =
        spring(s, 0f, STEPPER_SPRING_STIFFNESS, STEPPER_SPRING_DAMPING, 0.002f)
    fun configureDepthPushback(s: SpringAnimation) =
        spring(s, 0f, DEPTH_PUSHBACK_STIFFNESS, DEPTH_PUSHBACK_DAMPING, 0.002f)

    fun edgeBumpOffsetPx(dir: Int, density: Float): Float = when {
        dir > 0 -> EDGE_BUMP_DP * density
        dir < 0 -> -EDGE_BUMP_DP * density
        else -> 0f
    }

    fun depthScale(progress: Float): Float {
        val p = progress.coerceIn(0f, 1.15f)
        return 1f - (1f - DEPTH_PUSHBACK_SCALE) * p
    }

    fun depthShiftPx(progress: Float, density: Float, rtl: Boolean): Float {
        val p = progress.coerceIn(0f, 1.15f)
        val sign = if (rtl) 1f else -1f
        return sign * DEPTH_PUSHBACK_SHIFT_DP * density * p
    }

    /** Reusable zero-allocation tactile rubber-band rebound when D-pad hits a dead-end boundary. */
    fun edgeBump(view: View?, dirX: Int, dirY: Int, reduced: Boolean) {
        if (view == null || reduced || (dirX == 0 && dirY == 0) || !ValueAnimator.areAnimatorsEnabled()) return
        val d = view.resources.displayMetrics.density
        if (dirX != 0) triggerBumpAxis(view, R.id.motion_bump_x, DynamicAnimation.TRANSLATION_X, dirX, d)
        if (dirY != 0) triggerBumpAxis(view, R.id.motion_bump_y, DynamicAnimation.TRANSLATION_Y, dirY, d)
    }

    private fun triggerBumpAxis(
        view: View, tagId: Int, property: DynamicAnimation.ViewProperty, dir: Int, density: Float
    ) {
        val s = (view.getTag(tagId) as? SpringAnimation) ?: SpringAnimation(view, property, 0f).also {
            configureEdgeBump(it)
            view.setTag(tagId, it)
        }
        val offset = edgeBumpOffsetPx(dir, density)
        val vel = (if (dir > 0) 1f else -1f) * EDGE_BUMP_VELOCITY_DP * density
        s.cancel()
        s.setStartValue(offset)
        s.setStartVelocity(vel)
        s.animateToFinalPosition(0f)
    }

    private fun spring(s: SpringAnimation, pos: Float?, stiff: Float, damp: Float, minChange: Float) {
        s.spring = (if (pos != null) SpringForce(pos) else SpringForce()).setStiffness(stiff).setDampingRatio(damp)
        s.minimumVisibleChange = minChange
    }

    fun duration(reduced: Boolean, normalMs: Int) = if (reduced) REDUCED_MS else normalMs

    fun revealPopup(panel: View, offsetPx: Float, pivotY: Float, reduced: Boolean) {
        panel.animate().cancel()
        panel.alpha = 0f; panel.pivotY = pivotY; panel.scaleY = 0.92f; panel.translationY = offsetPx
        panel.animate().alpha(1f).scaleY(1f).translationY(0f)
            .setDuration(duration(reduced, POPUP_DROP_IN_MS).toLong()).setInterpolator(DECEL_CRISP).start()
    }

    fun fadeInPanel(panel: View, reduced: Boolean) {
        panel.animate().cancel(); panel.alpha = 0f
        panel.animate().alpha(1f).setDuration(duration(reduced, DIALOG_REVEAL_MS).toLong())
            .setInterpolator(DECEL_CRISP).start()
    }

    fun revealDrawer(scrim: View?, drawer: View?, animate: Boolean, reduced: Boolean, rtl: Boolean) {
        scrim?.animate()?.withEndAction(null)?.cancel()
        drawer?.animate()?.withEndAction(null)?.cancel()
        cancelDrawerSprings(drawer)
        if (!animate) {
            scrim?.alpha = 1f
            drawer?.apply { alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f }
            return
        }
        val dur = duration(reduced, DRAWER_ENTER_MS).toLong()
        scrim?.apply { alpha = 0f; animate().alpha(1f).setDuration(dur).setInterpolator(DECEL_SOFT).start() }
        drawer?.apply {
            if (reduced || !ValueAnimator.areAnimatorsEnabled()) {
                alpha = 0f; translationX = 0f; scaleX = 1f; scaleY = 1f
                animate().alpha(1f).setDuration(dur).setInterpolator(DECEL_SOFT).start()
                return@apply
            }
            // Slide from right edge at alpha=1f so HWUI never allocates a per-frame saveLayerAlpha FBO on Mali-G31.
            val d = resources.displayMetrics.density
            val offset = (if (rtl) -120f else 120f) * d
            alpha = 1f; translationX = offset; scaleX = 1f; scaleY = 1f
            drawerSpring(this, R.id.motion_drawer_x, DynamicAnimation.TRANSLATION_X, 0.75f)
                .apply { setStartValue(offset); animateToFinalPosition(0f) }
        }
    }

    fun dismissDrawer(
        scrim: View?, drawer: View?, animate: Boolean, reduced: Boolean, rtl: Boolean, onEnd: Runnable?
    ) {
        scrim?.animate()?.withEndAction(null)?.cancel()
        drawer?.animate()?.withEndAction(null)?.cancel()
        cancelDrawerSprings(drawer)
        if (!animate || drawer == null) { onEnd?.run(); return }
        val dur = duration(reduced, DRAWER_EXIT_MS).toLong()
        scrim?.animate()?.alpha(0f)?.setDuration(dur)?.setInterpolator(DECEL_CRISP)?.start()
        if (reduced) {
            drawer.animate().alpha(0f).setDuration(dur).setInterpolator(DECEL_CRISP).withEndAction(onEnd).start()
            return
        }
        val offset = (if (rtl) -120f else 120f) * drawer.resources.displayMetrics.density
        drawer.animate().translationX(offset)
            .setDuration(dur).setInterpolator(DECEL_CRISP).withEndAction(onEnd).start()
    }

    private fun drawerSpring(
        view: View, tagId: Int, prop: DynamicAnimation.ViewProperty, minChange: Float
    ): SpringAnimation = (view.getTag(tagId) as? SpringAnimation) ?: SpringAnimation(view, prop).also {
        spring(it, null, DRAWER_SPRING_STIFFNESS, DRAWER_SPRING_DAMPING, minChange)
        view.setTag(tagId, it)
    }

    private fun cancelDrawerSprings(drawer: View?) {
        (drawer?.getTag(R.id.motion_drawer_x) as? SpringAnimation)?.cancel()
    }

    fun revealVerse(view: TextView?, line: String?, animate: Boolean, reduced: Boolean) {
        if (view == null || line == null || line.contentEquals(view.text)) return
        view.animate().cancel()
        view.text = line
        if (!animate) { view.alpha = 1f; view.translationY = 0f; return }
        view.alpha = 0f
        view.translationY = if (reduced) 0f else 6f * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f)
            .setDuration(duration(reduced, VERSE_REVEAL_MS).toLong()).setInterpolator(DECEL_SOFT).start()
    }
}

/** One focus policy per surface with lazily allocated, reusable springs on visited controls. */
internal class FocusMotion private constructor(private val root: View, policy: Motion.Policy) :
    View.OnAttachStateChangeListener, ViewTreeObserver.OnGlobalFocusChangeListener,
    ViewTreeObserver.OnWindowFocusChangeListener {
    private val choices = root.context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
    private val animations = policy.animations
    private val reduced = policy.reducedMotion
    private val running = HashSet<Target>()
    private var observer: ViewTreeObserver? = null

    private fun enabled() = !reduced && choices.getBoolean("animations", animations) && ValueAnimator.areAnimatorsEnabled()

    override fun onGlobalFocusChanged(oldFocus: View?, newFocus: View?) { move(oldFocus, false); move(newFocus, true) }

    private fun move(view: View?, focused: Boolean) {
        if (view == null || view === root || view.id == R.id.card || !contains(view)) return
        var target = view.getTag(R.id.focus_motion_target) as? Target
        val animate = enabled() && root.hasWindowFocus()
        if (target == null) {
            if (!focused || !animate) return
            target = Target(view).also { view.setTag(R.id.focus_motion_target, it) }
        }
        target.move(if (focused && enabled()) 1f else 0f, animate)
    }

    private fun contains(view: View): Boolean {
        var p = view.parent
        while (p != null) { if (p === root) return true; p = p.parent }
        return false
    }

    override fun onViewAttachedToWindow(view: View) {
        observer = root.viewTreeObserver.also {
            it.addOnGlobalFocusChangeListener(this)
            it.addOnWindowFocusChangeListener(this)
        }
    }

    override fun onViewDetachedFromWindow(view: View) {
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalFocusChangeListener(this)
            it.removeOnWindowFocusChangeListener(this)
        }
        observer = null
        settle()
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        if (focused) move(root.findFocus(), true) else settle()
    }

    private fun settle() { while (running.isNotEmpty()) running.first().let { it.move(it.goal, false) } }

    private inner class Target(private val view: View) : View.OnAttachStateChangeListener {
        private val delta = minOf(0.04f, 12f * view.resources.displayMetrics.density / maxOf(1, view.width))
        var amount = 0f
        var goal = 0f
        private val spring = SpringAnimation(this, TARGET_SCALE_PROP).apply {
            spring = SpringForce(0f).setStiffness(Motion.FOCUS_STIFFNESS).setDampingRatio(Motion.FOCUS_DAMPING)
            minimumVisibleChange = 0.002f
            addEndListener { _, _, _, _ -> running.remove(this@Target) }
        }

        init {
            var p = view.parent
            while (p is ViewGroup) {
                if (p is ScrollView || p is HorizontalScrollView || p is AbsListView || p is RecyclerView) break
                p.clipChildren = false; p.clipToPadding = false
                if (p === root) break
                p = p.parent
            }
            view.addOnAttachStateChangeListener(this)
        }

        fun move(value: Float, animate: Boolean) {
            if (!animate) {
                goal = value; spring.cancel(); running.remove(this); applyScale(value)
            } else if (goal != value || (!spring.isRunning && kotlin.math.abs(value - amount) > 0.002f)) {
                goal = value; running.add(this); spring.animateToFinalPosition(value)
            }
        }

        fun applyScale(value: Float) {
            amount = value
            val scale = 1f + delta * value
            view.scaleX = scale; view.scaleY = scale
        }

        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = move(0f, false)
    }

    companion object {
        private val TARGET_SCALE_PROP = object : FloatPropertyCompat<Target>("controlFocus") {
            override fun getValue(t: Target) = t.amount
            override fun setValue(t: Target, v: Float) = t.applyScale(v)
        }

        fun install(root: View) {
            if (root.getTag(R.id.focus_motion_surface) != null) return
            val motion = FocusMotion(root, Config.motionPolicy(root.context))
            root.setTag(R.id.focus_motion_surface, motion)
            root.addOnAttachStateChangeListener(motion)
            if (root.isAttachedToWindow) motion.onViewAttachedToWindow(root)
        }
    }
}

/** Shared optical-glass primitives: 16 KB procedural micro-grain, Fresnel rim tokens, and adaptive tint blending. */
internal object OpticalGlass {
    const val GRAIN_SIZE = 64
    val FRESNEL_STOPS = floatArrayOf(0f, 0.24f, 0.78f, 1f)

    @Volatile private var cachedGrainShader: BitmapShader? = null

    fun fresnelColors(topAlpha: Int, upperMidAlpha: Int, lowerMidAlpha: Int, bottomAlpha: Int): IntArray = intArrayOf(
        (topAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (upperMidAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (lowerMidAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (bottomAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF
    )

    /** Preserves base alpha while infusing a subtle fraction of wallpaper/app ambient color temperature. */
    fun blendAmbient(baseArgb: Int, accentArgb: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        if (t <= 0f || (accentArgb and 0xFFFFFF) == 0) return baseArgb
        val a = baseArgb and 0xFF000000.toInt()
        val br = (baseArgb ushr 16) and 0xFF
        val bg = (baseArgb ushr 8) and 0xFF
        val bb = baseArgb and 0xFF
        val ar = (accentArgb ushr 16) and 0xFF
        val ag = (accentArgb ushr 8) and 0xFF
        val ab = accentArgb and 0xFF
        val r = Math.round(br + (ar - br) * t).coerceIn(0, 255)
        val g = Math.round(bg + (ag - bg) * t).coerceIn(0, 255)
        val b = Math.round(bb + (ab - bb) * t).coerceIn(0, 255)
        return a or (r shl 16) or (g shl 8) or b
    }

    /** Generates deterministic 64x64 dual-polarity micro-grain pixels (16 KB VRAM) to eliminate 8-bit banding. */
    fun buildGrainPixels(size: Int = GRAIN_SIZE): IntArray {
        val out = IntArray(size * size)
        var s = 0x6A09E667
        for (i in out.indices) {
            s = s xor (s shl 13)
            s = s xor (s ushr 17)
            s = s xor (s shl 5)
            val v = s and 0xFF
            out[i] = when {
                v < 92 -> ((3 + (v % 6)) shl 24) or 0xFFFFFF // subtle white frost crystal
                v < 180 -> ((2 + (v % 5)) shl 24)            // subtle dark micro-shadow (keeps blacks deep)
                else -> 0
            }
        }
        return out
    }

    /** Immutable 16 KB repeating grain shader (never recycled under RenderThread). */
    fun grainShader(): BitmapShader {
        cachedGrainShader?.let { return it }
        synchronized(this) {
            cachedGrainShader?.let { return it }
            val bmp = Bitmap.createBitmap(GRAIN_SIZE, GRAIN_SIZE, Bitmap.Config.ARGB_8888)
            if (!RustCore.fillMicroGrainInPlace(bmp)) {
                bmp.setPixels(buildGrainPixels(GRAIN_SIZE), 0, GRAIN_SIZE, 0, 0, GRAIN_SIZE, GRAIN_SIZE)
            }
            return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).also { cachedGrainShader = it }
        }
    }
}

/**
 * Shared optical Liquid Glass surface: pre-bakes frosted wallpaper refraction, adaptive obsidian tint,
 * top sheen, and micro-grain into a compact half-res bitmap (75% less Mali-G31 fill-rate), then draws
 * a single scaled quad plus a full-resolution directional Fresnel hairline rim.
 */
internal class GlassSurface private constructor(owner: View, fullScreen: Boolean) : Drawable() {
    // Weak ownership back-reference prevents strong-value -> key retention cycles across Activity lifecycles.
    private val ownerRef = WeakReference(owner)
    private val res = owner.resources
    private val radius = if (fullScreen) 0f else res.getDimension(R.dimen.glass_panel_radius)
    private val strokeW = res.getDimension(R.dimen.glass_edge_width)
    private val texturePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val topSheen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val grain = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = OpticalGlass.grainShader() }
    private val cachePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
    }
    private val area = RectF()
    private val rimArea = RectF()
    private val localArea = RectF()
    private val matrix = Matrix()
    private val location = IntArray(2)
    private val baseTopColor = owner.context.getColor(R.color.glass_panel_top)
    private val baseBottomColor = owner.context.getColor(R.color.glass_panel_bottom)
    private var appliedAccent = Int.MIN_VALUE
    private var texture: Bitmap? = null
    private var shader: BitmapShader? = null
    private var cacheBitmap: Bitmap? = null
    private var cacheCanvas: Canvas? = null
    private var cacheW = 0
    private var cacheH = 0
    private var cacheDirty = true
    private var x = Int.MIN_VALUE
    private var y = 0

    init {
        owner.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { register(this@GlassSurface) }
            override fun onViewDetachedFromWindow(v: View) {
                releaseCache()
                unregister(this@GlassSurface)
            }
        })
    }

    internal fun releaseCache() {
        cacheCanvas?.setBitmap(null); cacheCanvas = null
        cacheBitmap?.takeUnless { it.isRecycled }?.recycle()
        cacheBitmap = null; cacheW = 0; cacheH = 0; cacheDirty = true
        texture = null; shader = null; texturePaint.shader = null
    }

    private fun markDirty() { cacheDirty = true; invalidateSelf() }

    override fun onBoundsChange(bounds: Rect) {
        area.set(bounds)
        val half = strokeW * 0.5f
        rimArea.set(area.left + half, area.top + half, area.right - half, area.bottom - half)
        val h = maxOf(1f, area.height())
        rebuildTintShader(h)
        topSheen.shader = LinearGradient(
            0f, 0f, 0f, maxOf(1f, h * 0.22f),
            0x1EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        if (radius > 0f) {
            edge.shader = LinearGradient(
                0f, rimArea.top, 0f, maxOf(rimArea.top + 1f, rimArea.bottom),
                OpticalGlass.fresnelColors(0x78, 0x24, 0x10, 0x28),
                OpticalGlass.FRESNEL_STOPS,
                Shader.TileMode.CLAMP
            )
        }
        x = Int.MIN_VALUE
        cacheDirty = true
    }

    private fun rebuildTintShader(h: Float) {
        val accent = ambientAccent
        appliedAccent = accent
        val topCol = OpticalGlass.blendAmbient(baseTopColor, accent, 0.08f)
        val botCol = OpticalGlass.blendAmbient(baseBottomColor, accent, 0.04f)
        tint.shader = LinearGradient(0f, 0f, 0f, maxOf(1f, h), topCol, botCol, Shader.TileMode.CLAMP)
    }

    private fun ensureFillCache(): Bitmap? {
        val w = area.width().toInt(); val h = area.height().toInt()
        if (w <= 2 || h <= 2) return null
        val current = currentBackdrop()
        if (texture !== current) {
            texture = current
            shader = current?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            texturePaint.shader = shader
            x = Int.MIN_VALUE; cacheDirty = true
        }
        if (appliedAccent != ambientAccent) { rebuildTintShader(h.toFloat()); cacheDirty = true }
        val bmp = texture
        val s = shader
        val owner = ownerRef.get()
        if (owner != null && s != null && bmp != null && !bmp.isRecycled
            && (x == Int.MIN_VALUE || (owner.translationX == 0f && owner.translationY == 0f))
        ) {
            owner.getLocationOnScreen(location)
            if (x != location[0] || y != location[1]) {
                x = location[0]; y = location[1]
                val dm = res.displayMetrics
                matrix.setScale(dm.widthPixels / bmp.width.toFloat(), dm.heightPixels / bmp.height.toFloat())
                matrix.postTranslate(-x.toFloat(), -y.toFloat())
                s.setLocalMatrix(matrix)
                cacheDirty = true
            }
        }
        val existing = cacheBitmap
        if (!cacheDirty && existing != null && !existing.isRecycled && cacheW == w && cacheH == h) return existing
        val bw = maxOf(2, w / 2); val bh = maxOf(2, h / 2)
        val out = if (existing != null && !existing.isRecycled && existing.width == bw && existing.height == bh) {
            existing.eraseColor(0); existing
        } else {
            cacheBitmap?.takeUnless { it.isRecycled }?.recycle()
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { cacheBitmap = it }
        }
        val c = (cacheCanvas ?: Canvas().also { cacheCanvas = it }).apply { setBitmap(out) }
        c.save()
        c.scale(bw.toFloat() / w.toFloat(), bh.toFloat() / h.toFloat())
        localArea.set(0f, 0f, w.toFloat(), h.toFloat())
        if (s != null && bmp != null && !bmp.isRecycled) c.drawRoundRect(localArea, radius, radius, texturePaint)
        c.drawRoundRect(localArea, radius, radius, tint)
        c.drawRoundRect(localArea, radius, radius, topSheen)
        c.drawRoundRect(localArea, radius, radius, grain)
        c.restore()
        cacheW = w; cacheH = h; cacheDirty = false
        return out
    }

    override fun draw(canvas: Canvas) {
        if (area.isEmpty) return
        ensureFillCache()?.let { canvas.drawBitmap(it, null, area, cachePaint) }
        if (radius > 0f) {
            val rimR = maxOf(0f, radius - strokeW * 0.5f)
            canvas.drawRoundRect(rimArea, rimR, rimR, edge)
        }
    }

    override fun setAlpha(alpha: Int) {
        cachePaint.alpha = alpha; edge.alpha = alpha; invalidateSelf()
    }
    override fun setColorFilter(filter: ColorFilter?) {
        cachePaint.colorFilter = filter; edge.colorFilter = filter; invalidateSelf()
    }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private var backdrop: Bitmap? = null
        @Volatile private var ambientAccent = 0
        // Weak surface registry: zero strong reference to any View or Activity.
        private val surfaces = ArrayList<WeakReference<GlassSurface>>(4)
        private var backdropObserver = WeakReference<Runnable>(null)

        fun currentBackdrop(): Bitmap? = backdrop?.takeUnless { it.isRecycled }
        fun setBackdropObserver(observer: Runnable?) { backdropObserver = WeakReference(observer) }

        private fun register(surface: GlassSurface) {
            var present = false
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s.ownerRef.get() == null) it.remove()
                else if (s === surface) present = true
            }
            if (!present) surfaces.add(WeakReference(surface))
        }

        private fun unregister(surface: GlassSurface) {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s === surface || s.ownerRef.get() == null) it.remove()
            }
        }

        private fun notifySurfaces() {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                val view = s?.ownerRef?.get()
                if (s == null || view == null) it.remove()
                else { s.markDirty(); view.invalidate() }
            }
        }

        internal fun activeSurfaceCount(): Int {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s.ownerRef.get() == null) it.remove()
            }
            return surfaces.size
        }

        fun updateBackdrop(bitmap: Bitmap?) {
            val safe = bitmap?.takeUnless { it.isRecycled }
            if (backdrop === safe) return
            backdrop = safe
            notifySurfaces()
            backdropObserver.get()?.run()
        }

        fun updateAccent(accentArgb: Int) {
            val rgb = accentArgb and 0xFFFFFF
            if (ambientAccent == rgb) return
            ambientAccent = rgb
            notifySurfaces()
        }

        fun apply(view: View, fullScreen: Boolean) {
            val surface = GlassSurface(view, fullScreen)
            view.background = surface
            register(surface)
        }

        fun detach(view: View) {
            val surface = view.background as? GlassSurface ?: return
            view.background = null
            surface.releaseCache()
            unregister(surface)
        }
    }
}
