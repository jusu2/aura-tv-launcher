package com.gathin.tvhome.motion

import android.app.ActivityOptions
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.glass.TileRimDrawable
import kotlin.math.abs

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

    /** Re-evaluates target geometry (e.g. live 16:9 <-> 1:1 minimal puck switch behind Settings overlay). */
    fun refitNow() {
        card?.let { if (shown && it.isAttachedToWindow) fit() }
    }

    private fun refit() { card?.let { if (it.isFocused && it.isAttachedToWindow) fit() } }

    private fun fit() {
        val c = card ?: return
        if (c.width <= 0 || c.parent == null) return
        rect.set(0, 0, c.width, c.height)
        root.offsetDescendantRectToMyCoords(c, rect)
        val puckPx = (c.getTag(R.id.tile_focus_puck_px) as? Int)?.takeIf { it > 0 } ?: 0
        val targetW = if (puckPx > 0) minOf(puckPx, c.width) else c.width
        val targetH = if (puckPx > 0) minOf(puckPx, c.height) else c.height
        val w = (targetW * scale + 2 * pad).toInt(); val h = (targetH * scale + 2 * pad).toInt()
        if (glass.layoutParams.width != w || glass.layoutParams.height != h) {
            glass.layoutParams = glass.layoutParams.apply { width = w; height = h }
        }
        val baseRadius = when {
            puckPx > 0 -> com.gathin.tvhome.icons.TileArtworkEngine.minimalPuckRadiusPx(targetW)
            scaleRadiusWithTile -> AppAdapter.cornerRadius(c.width, density, cornerRadius)
            else -> cornerRadius * density
        }
        glass.setRadius(if (puckPx > 0 || scaleRadiusWithTile) baseRadius * scale else baseRadius)
        val x = rect.exactCenterX() - w / 2f; val y = rect.exactCenterY() - h / 2f - lift
        if (!shown) {
            springX.cancel(); springY.cancel(); anchor.reset(x, y)
            glass.translationX = x; glass.translationY = y
            MotionTransitions.fadeTo(glass, 1f, Motion.FOCUS_FADE_IN_MS, animations && !reduced, reduced)
            glass.setHardwareLayer(true)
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
        shown = false; springX.cancel(); springY.cancel()
        MotionTransitions.fadeTo(glass, 0f, Motion.FOCUS_FADE_OUT_MS, animate && animations && !reduced, reduced) {
            if (!shown) glass.setHardwareLayer(false)
        }
    }

    fun settle() {
        springX.cancel(); springY.cancel(); MotionTransitions.cancel(glass); glass.settleAccent()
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
        MotionTransitions.cancel(card)
        val scale = focusedScale * if (pressed) 0.955f else 1f
        card.animate().scaleX(scale).scaleY(scale)
            .setDuration(Motion.duration(reduced, if (pressed) Motion.PRESS_DOWN_MS else Motion.PRESS_RELEASE_MS).toLong())
            .setInterpolator(Motion.PRESS_CURVE).start()
    }
}
