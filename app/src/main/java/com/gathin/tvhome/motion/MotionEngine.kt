package com.gathin.tvhome.motion

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.view.KeyEvent
import android.view.SoundEffectConstants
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
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.ColorEngine
import kotlin.math.roundToInt

/**
 * Hardware refresh-rate physics profile detected once from the TV's active display mode.
 * - LOW_30HZ (e.g. 4K/30Hz HDMI): damps micro-overshoot jitter and prevents sub-5-frame cuts.
 * - STANDARD_60HZ: harmonic baseline.
 * - HIGH_120HZ: slightly crisper settling to leverage high-refresh panels.
 */
internal enum class DisplayRefreshProfile(val durationMultiplier: Float, val minDamping: Float) {
    LOW_30HZ(1.12f, 0.94f),
    STANDARD_60HZ(1.00f, 0.0f),
    HIGH_120HZ(0.92f, 0.0f);

    fun adaptDamping(baseDamping: Float, allowOvershoot: Boolean): Float = when {
        !allowOvershoot -> 1f
        minDamping > 0f -> maxOf(baseDamping, minDamping)
        else -> baseDamping
    }

    fun adaptDurationMs(baseMs: Int): Int =
        if (baseMs <= 0) 0 else (baseMs * durationMultiplier).roundToInt().coerceAtLeast(16)

    companion object {
        fun classify(refreshRateHz: Float): DisplayRefreshProfile = when {
            refreshRateHz <= 0f || refreshRateHz.isNaN() -> STANDARD_60HZ
            refreshRateHz <= 38f -> LOW_30HZ
            refreshRateHz >= 85f -> HIGH_120HZ
            else -> STANDARD_60HZ
        }
    }
}

/**
 * Global Unified Motion Engine: single source of truth for all spring constants, duration tokens,
 * hardware refresh-rate adaptation, and layer choreography across the entire launcher.
 */
internal object Motion {
    // Harmonic lock: focused tile scale/lift & focus bezel share identical natural frequency & damping ratio.
    const val FOCUS_STIFFNESS = 420f
    const val FOCUS_DAMPING = 0.88f
    const val HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV = 420f
    const val HIGHLIGHT_OVERSHOOT_DAMPING_ADV = 0.88f
    const val HIGHLIGHT_OVERSHOOT_STIFFNESS = 380f
    const val HIGHLIGHT_OVERSHOOT_DAMPING = 0.86f
    const val HIGHLIGHT_CRISP_STIFFNESS_ADV = 480f
    const val HIGHLIGHT_CRISP_STIFFNESS = 440f
    const val DOCK_STRETCH_STIFFNESS = 260f
    const val DOCK_STRETCH_DAMPING = 0.95f
    const val DOCK_LIGHT_STIFFNESS = 360f
    const val DOCK_LIGHT_DAMPING = 0.88f
    const val DOCK_PAGE_STIFFNESS = 380f
    const val DOCK_PAGE_DAMPING = 0.88f
    const val TILE_TILT_STIFFNESS = 280f
    const val TILE_TILT_DAMPING = 0.78f
    const val EDGE_BUMP_STIFFNESS = 680f
    const val EDGE_BUMP_DAMPING = 0.58f
    const val EDGE_BUMP_DP = 3.6f
    const val EDGE_BUMP_VELOCITY_DP = 140f
    const val DRAWER_SPRING_STIFFNESS = 440f
    const val DRAWER_SPRING_DAMPING = 0.92f
    const val PAGE_SPRING_STIFFNESS = 420f
    const val PAGE_SPRING_DAMPING = 0.90f
    const val SWITCH_SPRING_STIFFNESS = 640f
    const val SWITCH_SPRING_DAMPING = 0.72f
    const val STEPPER_SPRING_STIFFNESS = 580f
    const val STEPPER_SPRING_DAMPING = 0.82f
    const val DEPTH_PUSHBACK_STIFFNESS = 520f
    const val DEPTH_PUSHBACK_DAMPING = 0.94f
    const val DEPTH_PUSHBACK_SCALE = 0.968f
    const val DEPTH_PUSHBACK_SHIFT_DP = 12f

    // Unified duration tokens (no scattered magic millisecond constants elsewhere).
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
    const val DRAWER_PAGE_OUT_MS = 150
    const val DRAWER_PAGE_IN_MS = 190
    const val HERO_REVEAL_MS = 260
    const val HERO_GLIDE_MS = 220
    const val HERO_SETTLE_MS = 180
    const val HERO_HIDE_MS = 160
    const val AMBIENT_REVEAL_MS = 480
    const val AMBIENT_BLEND_MS = 420
    const val AMBIENT_FADE_MS = 280
    const val HERO_ART_FADE_MS = 360
    const val WALLPAPER_CROSSFADE_MS = 240
    const val WALLPAPER_FADE_IN_MS = 320
    const val WALLPAPER_FADE_OUT_MS = 420
    const val HEADER_TINT_MS = 450
    const val CLOCK_DIGIT_MS = 380
    const val CLOCK_DREAM_FADE_OUT_MS = 900
    const val CLOCK_DREAM_FADE_IN_MS = 1200
    const val REDUCED_MS = 90
    const val REDUCED_STIFFNESS = 15000f
    const val REDUCED_MIN_CHANGE = 2f

    val ROW_CURVE: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val DECEL_SOFT: Interpolator = DecelerateInterpolator()
    val DECEL_CRISP: Interpolator = DecelerateInterpolator(1.6f)
    val DECEL_STRONG: Interpolator = DecelerateInterpolator(1.8f)
    val PRESS_CURVE: Interpolator = DecelerateInterpolator(1.5f)

    @Volatile var refreshProfile: DisplayRefreshProfile = DisplayRefreshProfile.STANDARD_60HZ
        private set

    fun configureDisplayRefreshRate(hz: Float) {
        refreshProfile = DisplayRefreshProfile.classify(hz)
    }

    @Suppress("DEPRECATION")
    fun syncDisplayRefreshRate(context: Context) {
        val hz = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.display?.refreshRate
            else context.getSystemService(android.view.WindowManager::class.java)?.defaultDisplay?.refreshRate
        }.getOrNull() ?: 60f
        configureDisplayRefreshRate(hz)
    }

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
        val damp = refreshProfile.adaptDamping(highlightDamping(overshoot, adv), overshoot)
        s.spring = SpringForce().setStiffness(highlightStiffness(overshoot, adv)).setDampingRatio(damp)
    }

    fun highlightStiffness(overshoot: Boolean, adv: Boolean) =
        if (overshoot) (if (adv) HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV else HIGHLIGHT_OVERSHOOT_STIFFNESS)
        else (if (adv) HIGHLIGHT_CRISP_STIFFNESS_ADV else HIGHLIGHT_CRISP_STIFFNESS)

    fun highlightDamping(overshoot: Boolean, adv: Boolean) =
        if (!overshoot) 1f else if (adv) HIGHLIGHT_OVERSHOOT_DAMPING_ADV else HIGHLIGHT_OVERSHOOT_DAMPING

    fun configureDockStretch(s: SpringAnimation) = spring(s, 0f, DOCK_STRETCH_STIFFNESS, DOCK_STRETCH_DAMPING, 0.003f)
    fun configureDockLight(s: SpringAnimation) = spring(s, null, DOCK_LIGHT_STIFFNESS, refreshProfile.adaptDamping(DOCK_LIGHT_DAMPING, true), 0.5f)
    fun configureDockPage(s: SpringAnimation) = spring(s, null, DOCK_PAGE_STIFFNESS, refreshProfile.adaptDamping(DOCK_PAGE_DAMPING, true), 0.005f)
    fun configureTileTilt(s: SpringAnimation) = spring(s, 0f, TILE_TILT_STIFFNESS, refreshProfile.adaptDamping(TILE_TILT_DAMPING, true), 0.01f)
    fun configureTileFocus(s: SpringAnimation, bounce: Boolean) =
        spring(s, 0f, FOCUS_STIFFNESS, refreshProfile.adaptDamping(if (bounce) FOCUS_DAMPING else 1f, bounce), 0.002f)
    fun configureEdgeBump(s: SpringAnimation) =
        spring(s, 0f, EDGE_BUMP_STIFFNESS, EDGE_BUMP_DAMPING, 0.25f)
    fun configureSwitch(s: SpringAnimation) =
        spring(s, 0f, SWITCH_SPRING_STIFFNESS, refreshProfile.adaptDamping(SWITCH_SPRING_DAMPING, true), 0.004f)
    fun configureStepper(s: SpringAnimation) =
        spring(s, 0f, STEPPER_SPRING_STIFFNESS, refreshProfile.adaptDamping(STEPPER_SPRING_DAMPING, true), 0.002f)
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

    fun duration(reduced: Boolean, normalMs: Int): Int =
        if (reduced) REDUCED_MS else refreshProfile.adaptDurationMs(normalMs)

    fun revealPopup(panel: View, offsetPx: Float, pivotY: Float, reduced: Boolean) {
        panel.animate().cancel()
        panel.alpha = 0f; panel.pivotY = pivotY; panel.scaleY = 0.92f; panel.translationY = offsetPx
        panel.animate().alpha(1f).scaleY(1f).translationY(0f)
            .setDuration(duration(reduced, POPUP_DROP_IN_MS).toLong()).setInterpolator(DECEL_CRISP).start()
    }

    fun fadeInPanel(panel: View, reduced: Boolean) {
        MotionTransitions.fadeTo(panel, 1f, DIALOG_REVEAL_MS, animate = true, reduced = reduced, interpolator = DECEL_CRISP, startAlpha = 0f)
    }

    fun revealDrawer(scrim: View?, drawer: View?, animate: Boolean, reduced: Boolean, rtl: Boolean) {
        MotionTransitions.cancel(scrim)
        MotionTransitions.cancel(drawer)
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
        MotionTransitions.cancel(scrim)
        MotionTransitions.cancel(drawer)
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
        MotionTransitions.cancel(view)
        view.text = line
        if (!animate) { view.alpha = 1f; view.translationY = 0f; return }
        view.alpha = 0f
        view.translationY = if (reduced) 0f else 6f * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f)
            .setDuration(duration(reduced, VERSE_REVEAL_MS).toLong()).setInterpolator(DECEL_SOFT).start()
    }
}

/**
 * Unified interruption-safe transition primitives: centralizes cancellation, reduced-motion clamping,
 * refresh-rate duration adaptation, and guarantees zero .withLayer() offscreen FBO leaks.
 */
internal object MotionTransitions {
    fun cancel(view: View?) {
        view?.animate()?.withEndAction(null)?.setListener(null)?.cancel()
    }

    fun fadeTo(
        view: View?,
        targetAlpha: Float,
        durationMs: Int,
        animate: Boolean,
        reduced: Boolean = false,
        interpolator: Interpolator = Motion.DECEL_SOFT,
        startAlpha: Float? = null,
        onEnd: Runnable? = null
    ) {
        if (view == null) { onEnd?.run(); return }
        cancel(view)
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            view.alpha = targetAlpha
            onEnd?.run()
            return
        }
        if (startAlpha != null) view.alpha = startAlpha
        val dur = Motion.duration(reduced, durationMs).toLong()
        val anim = view.animate().alpha(targetAlpha).setDuration(dur).setInterpolator(interpolator)
        if (onEnd != null) anim.withEndAction(onEnd)
        anim.start()
    }

    fun glideIn(
        view: View?,
        fromOffsetX: Float,
        fromAlpha: Float,
        durationMs: Int,
        animate: Boolean,
        reduced: Boolean = false,
        interpolator: Interpolator = Motion.DECEL_CRISP
    ) {
        if (view == null) return
        cancel(view)
        if (!animate || reduced || !ValueAnimator.areAnimatorsEnabled()) {
            view.translationX = 0f; view.alpha = 1f; return
        }
        view.translationX = fromOffsetX
        view.alpha = fromAlpha
        view.animate().alpha(1f).translationX(0f)
            .setDuration(Motion.duration(false, durationMs).toLong())
            .setInterpolator(interpolator)
            .start()
    }

    fun animateColor(
        reusable: ValueAnimator?,
        durationMs: Int,
        interpolator: Interpolator = Motion.DECEL_SOFT,
        onFraction: (Float) -> Unit
    ): ValueAnimator {
        val anim = reusable ?: ValueAnimator.ofFloat(0f, 1f).apply {
            this.interpolator = interpolator
            addUpdateListener { onFraction(it.animatedFraction) }
        }
        anim.cancel()
        anim.duration = Motion.duration(false, durationMs).toLong()
        anim.start()
        return anim
    }

    fun lerpArgb(start: Int, end: Int, fraction: Float): Int = ColorEngine.lerpArgb(start, end, fraction)
}

/**
 * Unified 10-foot D-pad tactile & acoustic feedback:
 * confirm-key release anti-bleed, vertical menu boundary elastic edge-bump, and toggleable UI sound.
 */
internal object MotionFeedback {
    /** Plays an Android TV navigation/click sound effect when Aura sound feedback is enabled. */
    fun play(view: View?, effect: Int) {
        if (view == null) return
        val enabled = view.context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
            .getBoolean(Config.KEY_SOUND_EFFECTS, true)
        if (enabled) view.playSoundEffect(effect)
    }

    /**
     * Guards D-pad OK / Enter so holding OK to open a menu never activates its first row on key-up.
     * Plays unified click feedback on confirmed activation.
     */
    fun bindConfirmKey(row: View, onActivate: Runnable) {
        row.setOnClickListener {
            play(row, SoundEffectConstants.CLICK)
            onActivate.run()
        }
        var pressed = false
        row.setOnKeyListener { v, code, ev ->
            if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) return@setOnKeyListener false
            if (ev.action == KeyEvent.ACTION_DOWN) {
                if (ev.repeatCount == 0) pressed = true
                return@setOnKeyListener true
            }
            val fire = pressed
            pressed = false
            if (fire) {
                play(v, SoundEffectConstants.CLICK)
                onActivate.run()
            }
            true
        }
    }

    /**
     * Combines confirm-key anti-bleed with vertical-menu dead-end boundary clamping and elastic [Motion.edgeBump],
     * giving every popup menu consistent tvOS tactile & acoustic polish.
     */
    fun bindMenuRowKeys(
        row: View,
        container: ViewGroup,
        reducedMotion: Boolean,
        clampHorizontal: Boolean = true,
        onActivate: Runnable
    ) {
        row.setOnClickListener {
            play(row, SoundEffectConstants.CLICK)
            onActivate.run()
        }
        var pressed = false
        row.setOnKeyListener { v, code, ev ->
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                if (ev.action == KeyEvent.ACTION_DOWN) {
                    if (ev.repeatCount == 0) pressed = true
                    return@setOnKeyListener true
                }
                val fire = pressed
                pressed = false
                if (fire) {
                    play(v, SoundEffectConstants.CLICK)
                    onActivate.run()
                }
                return@setOnKeyListener true
            }
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (clampHorizontal && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                Motion.edgeBump(v, if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1, 0, reducedMotion)
                return@setOnKeyListener true
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                val first = firstFocusableChild(container)
                val last = lastFocusableChild(container)
                if (code == KeyEvent.KEYCODE_DPAD_UP && v === first) {
                    Motion.edgeBump(v, 0, -1, reducedMotion)
                    return@setOnKeyListener true
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && v === last) {
                    Motion.edgeBump(v, 0, 1, reducedMotion)
                    return@setOnKeyListener true
                }
                play(v, if (code == KeyEvent.KEYCODE_DPAD_UP) SoundEffectConstants.NAVIGATION_UP else SoundEffectConstants.NAVIGATION_DOWN)
            }
            false
        }
    }

    private fun firstFocusableChild(container: ViewGroup): View? {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child.visibility == View.VISIBLE && child.isFocusable) return child
        }
        return null
    }

    private fun lastFocusableChild(container: ViewGroup): View? {
        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            if (child.visibility == View.VISIBLE && child.isFocusable) return child
        }
        return null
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

    private fun enabled() = !reduced && choices.getBoolean(Config.KEY_ANIMATIONS, animations) && ValueAnimator.areAnimatorsEnabled()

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
            spring = SpringForce(0f)
                .setStiffness(Motion.FOCUS_STIFFNESS)
                .setDampingRatio(Motion.refreshProfile.adaptDamping(Motion.FOCUS_DAMPING, true))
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
