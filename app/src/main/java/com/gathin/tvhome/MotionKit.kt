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
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import java.util.WeakHashMap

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
        if (!animate) {
            scrim?.alpha = 1f
            drawer?.apply { alpha = 1f; translationX = 0f; scaleX = 1f; scaleY = 1f }
            return
        }
        val dur = duration(reduced, DRAWER_ENTER_MS).toLong()
        scrim?.apply { alpha = 0f; animate().alpha(1f).setDuration(dur).setInterpolator(DECEL_SOFT).start() }
        drawer?.apply {
            val offset = if (reduced) 0f else (if (rtl) -52f else 52f) * resources.displayMetrics.density
            alpha = 0f; translationX = offset; scaleX = if (reduced) 1f else 0.985f; scaleY = scaleX
            animate().alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
                .setDuration(dur).setInterpolator(ROW_CURVE).withLayer().start()
        }
    }

    fun dismissDrawer(
        scrim: View?, drawer: View?, animate: Boolean, reduced: Boolean, rtl: Boolean, onEnd: Runnable?
    ) {
        scrim?.animate()?.withEndAction(null)?.cancel()
        drawer?.animate()?.withEndAction(null)?.cancel()
        if (!animate || drawer == null) { onEnd?.run(); return }
        val dur = duration(reduced, DRAWER_EXIT_MS).toLong()
        scrim?.animate()?.alpha(0f)?.setDuration(dur)?.setInterpolator(DECEL_CRISP)?.start()
        val offset = if (reduced) 0f else (if (rtl) -48f else 48f) * drawer.resources.displayMetrics.density
        val s = if (reduced) 1f else 0.985f
        drawer.animate().alpha(0f).translationX(offset).scaleX(s).scaleY(s)
            .setDuration(dur).setInterpolator(DECEL_CRISP).withLayer().withEndAction(onEnd).start()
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
        private var amount = 0f
        var goal = 0f
        private val spring = SpringAnimation(this, object : FloatPropertyCompat<Target>("controlFocus") {
            override fun getValue(t: Target) = t.amount
            override fun setValue(t: Target, v: Float) = t.applyScale(v)
        }).apply {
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

        private fun applyScale(value: Float) {
            amount = value
            val scale = 1f + delta * value
            view.scaleX = scale; view.scaleY = scale
        }

        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = move(0f, false)
    }

    companion object {
        fun install(root: View) {
            if (root.getTag(R.id.focus_motion_surface) != null) return
            val motion = FocusMotion(root, Config.motionPolicy(root.context))
            root.setTag(R.id.focus_motion_surface, motion)
            root.addOnAttachStateChangeListener(motion)
            if (root.isAttachedToWindow) motion.onViewAttachedToWindow(root)
        }
    }
}

/** Shared cached frost for whole panels; controls above use lightweight resource drawables. */
internal class GlassSurface private constructor(private val owner: View, fullScreen: Boolean) : Drawable() {
    private val res = owner.resources
    private val radius = if (fullScreen) 0f else res.getDimension(R.dimen.glass_panel_radius)
    private val texturePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = res.getDimension(R.dimen.glass_edge_width)
        color = if (fullScreen) 0 else owner.context.getColor(R.color.glass_edge)
    }
    private val area = RectF()
    private val matrix = Matrix()
    private val location = IntArray(2)
    private val topColor = owner.context.getColor(R.color.glass_panel_top)
    private val bottomColor = owner.context.getColor(R.color.glass_panel_bottom)
    private var texture: Bitmap? = null
    private var shader: BitmapShader? = null
    private var x = Int.MIN_VALUE
    private var y = 0

    override fun onBoundsChange(bounds: Rect) {
        area.set(bounds)
        tint.shader = LinearGradient(0f, bounds.top.toFloat(), 0f, maxOf(bounds.top + 1, bounds.bottom).toFloat(),
            topColor, bottomColor, Shader.TileMode.CLAMP)
        x = Int.MIN_VALUE
    }

    override fun draw(canvas: Canvas) {
        val current = currentBackdrop()
        if (texture !== current) {
            texture = current
            shader = current?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            texturePaint.shader = shader
            x = Int.MIN_VALUE
        }
        val bmp = texture
        val s = shader
        if (s != null && bmp != null && !bmp.isRecycled) {
            owner.getLocationOnScreen(location)
            if (x != location[0] || y != location[1]) {
                x = location[0]; y = location[1]
                val dm = res.displayMetrics
                matrix.setScale(dm.widthPixels / bmp.width.toFloat(), dm.heightPixels / bmp.height.toFloat())
                matrix.postTranslate(-x.toFloat(), -y.toFloat())
                s.setLocalMatrix(matrix)
            }
            canvas.drawRoundRect(area, radius, radius, texturePaint)
        }
        canvas.drawRoundRect(area, radius, radius, tint)
        if (radius > 0f) canvas.drawRoundRect(area, radius, radius, edge)
    }

    override fun setAlpha(alpha: Int) { texturePaint.alpha = alpha; tint.alpha = alpha; edge.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { texturePaint.colorFilter = filter; tint.colorFilter = filter; edge.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private var backdrop: Bitmap? = null
        private val surfaces = WeakHashMap<View, Boolean>()
        private var backdropObserver = WeakReference<Runnable>(null)

        fun currentBackdrop(): Bitmap? = backdrop?.takeUnless { it.isRecycled }
        fun setBackdropObserver(observer: Runnable?) { backdropObserver = WeakReference(observer) }

        fun updateBackdrop(bitmap: Bitmap?) {
            val safe = bitmap?.takeUnless { it.isRecycled }
            if (backdrop === safe) return
            backdrop = safe
            for (surface in surfaces.keys) surface?.invalidate()
            backdropObserver.get()?.run()
        }

        fun apply(view: View, fullScreen: Boolean) {
            view.background = GlassSurface(view, fullScreen)
            surfaces[view] = true
        }
    }
}
