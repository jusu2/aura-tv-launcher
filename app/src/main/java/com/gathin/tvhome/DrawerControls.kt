@file:JvmName("DrawerControls")

package com.gathin.tvhome

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.widget.SeekBar
import android.widget.TextView
import java.util.EnumMap
import java.util.function.IntFunction
import kotlin.math.abs
import kotlin.math.roundToInt

/** Zero-allocation Canvas-drawn tvOS-style pill toggle switch. */
class GlassSwitchView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val density = context.resources.displayMetrics.density
    private val trackOff = context.getColor(R.color.drawer_switch_off)
    private val trackOn = context.getColor(R.color.drawer_switch_on)
    private val rimOff = context.getColor(R.color.glass_edge)
    private val rimOn = context.getColor(R.color.drawer_switch_on_rim)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.9f * density }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x2E000000 }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val trackRect = RectF()
    private var checked = false
    private var progress = 0f
    private var animator: ValueAnimator? = null

    init { isFocusable = false; isClickable = false }

    fun setChecked(checked: Boolean, animate: Boolean) {
        if (this.checked == checked && animator?.isRunning != true) {
            progress = if (checked) 1f else 0f; invalidate(); return
        }
        this.checked = checked
        val target = if (checked) 1f else 0f
        animator?.cancel(); animator = null
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) { progress = target; invalidate(); return }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 180L; interpolator = Motion.DECEL_CRISP
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) =
        setMeasuredDimension(resolveSize((44 * density).roundToInt(), wSpec), resolveSize((25 * density).roundToInt(), hSpec))

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = density * 0.5f
        trackRect.set(inset, inset, w - inset, h - inset)
        val r = (h - 2f * inset) * 0.5f
        trackPaint.color = EVAL.evaluate(progress, trackOff, trackOn) as Int
        rimPaint.color = EVAL.evaluate(progress, rimOff, rimOn) as Int
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        canvas.drawRoundRect(trackRect, r, r, rimPaint)
        val pad = 3.2f * density
        val thumbR = maxOf(2f, (h - pad * 2f) * 0.5f)
        val cx = (pad + thumbR) + ((w - pad - thumbR) - (pad + thumbR)) * progress
        val cy = h * 0.5f
        if (isEnabled) canvas.drawCircle(cx, cy + 0.9f * density, thumbR + 0.8f * density, thumbShadowPaint)
        thumbPaint.alpha = if (isEnabled) 255 else 150
        canvas.drawCircle(cx, cy, thumbR, thumbPaint)
    }

    override fun onDetachedFromWindow() { animator?.cancel(); animator = null; super.onDetachedFromWindow() }
    companion object { private val EVAL = ArgbEvaluator() }
}

/** Zero-allocation Canvas glowing progress track for inline D-pad Left/Right live parameter tuning. */
class InlineStepperTrackView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val density = context.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.drawer_track_bg) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x45DCEBFF }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x36000000 }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val fillStart = context.getColor(R.color.drawer_track_fill_start)
    private val fillEnd = context.getColor(R.color.drawer_track_fill_end)
    private val trackRect = RectF()
    private val fillRect = RectF()
    private var fraction = 0f
    private var activeFocus = false
    private var animator: ValueAnimator? = null

    init { isFocusable = false; isClickable = false }

    fun setProgressFraction(target: Float, animate: Boolean) {
        val clamped = target.coerceIn(0f, 1f)
        animator?.cancel(); animator = null
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || abs(clamped - fraction) < 0.002f) {
            fraction = clamped; invalidate(); return
        }
        animator = ValueAnimator.ofFloat(fraction, clamped).apply {
            duration = 140L; interpolator = Motion.DECEL_CRISP
            addUpdateListener { fraction = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun setActiveFocus(focused: Boolean) { if (activeFocus != focused) { activeFocus = focused; invalidate() } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w > 0) fillPaint.shader = LinearGradient(0f, 0f, w.toFloat(), 0f, fillStart, fillEnd, Shader.TileMode.CLAMP)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) =
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, wSpec), resolveSize((16 * density).roundToInt(), hSpec))

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val thumbR = (if (activeFocus) 5.5f else 4.2f) * density
        val left = 6.5f * density; val right = maxOf(left + 1f, w - left)
        val cy = h * 0.5f; val r = 2f * density
        trackRect.set(left, cy - r, right, cy + r)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        val thumbX = left + (right - left) * fraction
        if (thumbX > left) { fillRect.set(left, cy - r, thumbX, cy + r); canvas.drawRoundRect(fillRect, r, r, fillPaint) }
        if (activeFocus) canvas.drawCircle(thumbX, cy, thumbR + 3.4f * density, haloPaint)
        canvas.drawCircle(thumbX, cy + 0.7f * density, thumbR + 0.7f * density, thumbShadowPaint)
        canvas.drawCircle(thumbX, cy, thumbR, thumbPaint)
    }

    override fun onDetachedFromWindow() { animator?.cancel(); animator = null; super.onDetachedFromWindow() }

    companion object {
        fun stepValue(current: Int, delta: Int, min: Int, max: Int) = (current + delta).coerceIn(min, max)
    }
}

/** Single-drawer subpage navigator with ViewStub lazy inflation and hardware-layered directional slides. */
internal class SettingsDrawerNavigator(private val density: Float) {
    enum class Page { ROOT, APPEARANCE, WALLPAPER, MOTION, SYSTEM }
    fun interface LazyPageBinder { fun bind(inflatedPage: View): View? }

    class State {
        private var current = Page.ROOT
        private var lastDetail = Page.APPEARANCE
        fun current() = current
        fun lastDetail() = lastDetail
        fun isAtRoot() = current == Page.ROOT
        fun push(target: Page?): Boolean {
            if (target == null || target == Page.ROOT || target == current) return false
            current = target; lastDetail = target; return true
        }
        fun popToRoot(): Boolean = if (current == Page.ROOT) false else { current = Page.ROOT; true }
    }

    private val state = State()
    private val pageViews = EnumMap<Page, View>(Page::class.java)
    private val lazyStubs = EnumMap<Page, ViewStub>(Page::class.java)
    private val lazyBinders = EnumMap<Page, LazyPageBinder>(Page::class.java)
    private val defaultFocus = EnumMap<Page, View>(Page::class.java)
    private val rootTriggers = EnumMap<Page, View>(Page::class.java)
    private var animateTransitions = true
    private var reducedMotion = false

    fun setMotion(animations: Boolean, reducedMotion: Boolean) {
        this.animateTransitions = animations; this.reducedMotion = reducedMotion
    }

    fun registerPage(page: Page, pageView: View, initialFocus: View?, rootTrigger: View?) {
        pageViews[page] = pageView
        initialFocus?.let { defaultFocus[page] = it }
        rootTrigger?.let { rootTriggers[page] = it }
        pageView.visibility = if (page == Page.ROOT) View.VISIBLE else View.GONE
    }

    fun registerLazyPage(page: Page, stub: ViewStub, rootTrigger: View?, binder: LazyPageBinder) {
        lazyStubs[page] = stub; lazyBinders[page] = binder
        rootTrigger?.let { rootTriggers[page] = it }
    }

    fun currentPage() = state.current()
    fun isAtRoot() = state.isAtRoot()

    fun navigateTo(target: Page) {
        val from = state.current()
        if (!pageViews.containsKey(target)) {
            val stub = lazyStubs.remove(target); val binder = lazyBinders.remove(target)
            if (stub != null) {
                val inflated = stub.inflate().apply { visibility = View.GONE }
                pageViews[target] = inflated
                binder?.bind(inflated)?.let { defaultFocus[target] = it }
            }
        }
        if (!state.push(target)) return
        transition(from, target, true, defaultFocus[target])
    }

    fun navigateBack(): Boolean {
        val from = state.current()
        if (!state.popToRoot()) return false
        val restore = rootTriggers[from]?.takeIf { it.visibility == View.VISIBLE } ?: defaultFocus[Page.ROOT]
        transition(from, Page.ROOT, false, restore)
        return true
    }

    private fun transition(from: Page, to: Page, forward: Boolean, focusTarget: View?) {
        val outgoing = pageViews[from]; val incoming = pageViews[to] ?: return
        for ((_, v) in pageViews) if (v !== outgoing && v !== incoming) {
            v.animate().withEndAction(null).cancel(); v.visibility = View.GONE; v.alpha = 1f; v.translationX = 0f
        }
        outgoing?.animate()?.withEndAction(null)?.cancel()
        incoming.animate().withEndAction(null).cancel()
        if (!animateTransitions) {
            outgoing?.apply { visibility = View.GONE; alpha = 1f; translationX = 0f }
            incoming.apply { visibility = View.VISIBLE; alpha = 1f; translationX = 0f }
            focusView(incoming, focusTarget); return
        }
        val travelOut = if (reducedMotion) 0f else (if (forward) -24f else 28f) * density
        val travelIn = if (reducedMotion) 0f else (if (forward) 34f else -22f) * density
        outgoing?.animate()?.alpha(0f)?.translationX(travelOut)
            ?.setDuration(Motion.duration(reducedMotion, 140).toLong())
            ?.setInterpolator(Motion.DECEL_CRISP)?.withLayer()
            ?.withEndAction { if (state.current() != from) outgoing.visibility = View.GONE; outgoing.alpha = 1f; outgoing.translationX = 0f }
            ?.start()
        incoming.visibility = View.VISIBLE; incoming.alpha = 0f; incoming.translationX = travelIn
        incoming.animate().alpha(1f).translationX(0f)
            .setDuration(Motion.duration(reducedMotion, if (forward) 220 else 210).toLong())
            .setInterpolator(Motion.ROW_CURVE).withLayer()
            .withEndAction { incoming.alpha = 1f; incoming.translationX = 0f }.start()
        focusView(incoming, focusTarget)
    }

    private fun focusView(pageRoot: View, preferred: View?) {
        pageRoot.post {
            if (preferred != null && preferred.visibility == View.VISIBLE && preferred.isFocusable) preferred.requestFocus()
            else if (pageRoot is ViewGroup) findFocusable(pageRoot)?.requestFocus()
        }
    }

    private fun findFocusable(g: ViewGroup): View? {
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c.visibility != View.VISIBLE) continue
            if (c.isFocusable) return c
            if (c is ViewGroup) findFocusable(c)?.let { return it }
        }
        return null
    }
}

/** Reusable frosted-glass 0–100 slider dialog with D-pad preset shortcuts. */
internal object SliderDialogHelper {
    fun interface Callback { fun onApplied(progress: Int) }

    fun showDpOrScale(
        activity: Activity, title: String, initialProgress: Int, unitPrefix: String,
        unitMultiplier: Float, unitName: String, presetVals: IntArray, presetLabels: Array<String>,
        callback: Callback?
    ) = show(activity, title, initialProgress, 2, { p ->
        if (unitMultiplier > 0f) activity.getString(R.string.slider_value_dp_fmt, unitPrefix, p, (p * unitMultiplier).roundToInt(), unitName)
        else activity.getString(R.string.slider_value_scale_fmt, unitPrefix, p, 1f + (p / 100f) * 0.25f)
    }, presetVals, presetLabels, callback)

    fun show(
        activity: Activity, title: String, initialProgress: Int, increment: Int,
        valueLabel: IntFunction<String>, presetVals: IntArray, presetLabels: Array<String>, callback: Callback?
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_slider_setting, null)
        view.findViewById<TextView>(R.id.dialogTitle).text = title
        val valueText = view.findViewById<TextView>(R.id.valueText)
        val seekBar = view.findViewById<SeekBar>(R.id.sliderSeekBar).apply {
            progress = initialProgress.coerceIn(0, 100); keyProgressIncrement = increment
        }
        val update = { valueText.text = valueLabel.apply(seekBar.progress) }
        update()
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) = update()
            override fun onStartTrackingTouch(sb: SeekBar) = Unit
            override fun onStopTrackingTouch(sb: SeekBar) = Unit
        })
        intArrayOf(R.id.presetBtn1, R.id.presetBtn2, R.id.presetBtn3, R.id.presetBtn4, R.id.presetBtn5)
            .forEachIndexed { i, id ->
                val btn = view.findViewById<TextView>(id)
                if (i < presetVals.size && i < presetLabels.size) {
                    btn.text = presetLabels[i]; btn.setOnClickListener { seekBar.progress = presetVals[i] }
                } else btn.visibility = View.GONE
            }
        GlassDialogBuilder(activity).setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ -> callback?.onApplied(seekBar.progress) }
            .setNegativeButton(android.R.string.cancel, null).show()
        seekBar.requestFocus()
    }
}
