@file:JvmName("DrawerControls")

package com.gathin.tvhome.settings

import com.gathin.tvhome.R
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.util.EnumMap
import java.util.function.IntFunction
import kotlin.math.abs
import kotlin.math.roundToInt

/** Zero-allocation spring-driven tvOS-style pill toggle switch with velocity thumb squish and a11y semantics. */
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
    private val thumbRect = RectF()
    private var checked = false
    internal var progress = 0f
    internal var squish = 0f
    private val spring = SpringAnimation(this, PROGRESS_PROP).apply {
        Motion.configureSwitch(this)
        addEndListener { _, _, _, _ -> if (squish != 0f) { squish = 0f; invalidate() } }
    }

    init {
        isFocusable = false; isClickable = false
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Switch"
                info.isCheckable = true
                info.isChecked = checked
            }
        }
    }

    fun setChecked(checked: Boolean, animate: Boolean) {
        val target = if (checked) 1f else 0f
        if (this.checked == checked && !spring.isRunning && abs(progress - target) < 0.002f) {
            progress = target; squish = 0f; invalidate(); return
        }
        this.checked = checked
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            spring.cancel(); progress = target; squish = 0f; invalidate(); return
        }
        spring.animateToFinalPosition(target)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) =
        setMeasuredDimension(resolveSize((44 * density).roundToInt(), wSpec), resolveSize((25 * density).roundToInt(), hSpec))

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val clamped = progress.coerceIn(0f, 1f)
        val inset = density * 0.5f
        trackRect.set(inset, inset, w - inset, h - inset)
        val r = (h - 2f * inset) * 0.5f
        trackPaint.color = ColorEngine.lerpArgb(trackOff, trackOn, clamped)
        rimPaint.color = ColorEngine.lerpArgb(rimOff, rimOn, clamped)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        canvas.drawRoundRect(trackRect, r, r, rimPaint)
        val pad = 3.2f * density
        val thumbR = maxOf(2f, (h - pad * 2f) * 0.5f)
        val halfW = thumbR * (1f + squish)
        val minCx = pad + halfW; val maxCx = maxOf(minCx, w - pad - halfW)
        val cx = minCx + (maxCx - minCx) * clamped
        val cy = h * 0.5f
        if (isEnabled) {
            thumbRect.set(cx - halfW - 0.7f * density, cy - thumbR + 0.2f * density, cx + halfW + 0.7f * density, cy + thumbR + 1.6f * density)
            canvas.drawRoundRect(thumbRect, thumbR + 0.7f * density, thumbR + 0.7f * density, thumbShadowPaint)
        }
        thumbPaint.alpha = if (isEnabled) 255 else 150
        thumbRect.set(cx - halfW, cy - thumbR, cx + halfW, cy + thumbR)
        canvas.drawRoundRect(thumbRect, thumbR, thumbR, thumbPaint)
    }

    override fun onDetachedFromWindow() { spring.cancel(); squish = 0f; super.onDetachedFromWindow() }
    companion object {
        private val PROGRESS_PROP = object : FloatPropertyCompat<GlassSwitchView>("switchProgress") {
            override fun getValue(v: GlassSwitchView) = v.progress
            override fun setValue(v: GlassSwitchView, value: Float) {
                val delta = abs(value - v.progress)
                v.progress = value
                v.squish = minOf(0.22f, delta * 2.2f)
                v.invalidate()
            }
        }
    }
}

/** Zero-allocation spring-driven glowing progress track with a11y progress semantics for inline D-pad tuning. */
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
    internal var fraction = 0f
    private var activeFocus = false
    private val spring = SpringAnimation(this, FRACTION_PROP).also(Motion::configureStepper)

    init {
        isFocusable = false; isClickable = false
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.SeekBar"
                val pct = fraction.coerceIn(0f, 1f) * 100f
                info.rangeInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    AccessibilityNodeInfo.RangeInfo(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, pct)
                } else {
                    @Suppress("DEPRECATION")
                    AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, pct)
                }
            }
        }
    }

    fun setProgressFraction(target: Float, animate: Boolean) {
        val clamped = target.coerceIn(0f, 1f)
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || abs(clamped - fraction) < 0.002f) {
            spring.cancel(); fraction = clamped; invalidate(); return
        }
        spring.animateToFinalPosition(clamped)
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
        val clamped = fraction.coerceIn(0f, 1f)
        val thumbR = (if (activeFocus) 5.5f else 4.2f) * density
        val left = 6.5f * density; val right = maxOf(left + 1f, w - left)
        val cy = h * 0.5f; val r = 2f * density
        trackRect.set(left, cy - r, right, cy + r)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        val thumbX = left + (right - left) * clamped
        if (thumbX > left) { fillRect.set(left, cy - r, thumbX, cy + r); canvas.drawRoundRect(fillRect, r, r, fillPaint) }
        if (activeFocus) canvas.drawCircle(thumbX, cy, thumbR + 3.4f * density, haloPaint)
        canvas.drawCircle(thumbX, cy + 0.7f * density, thumbR + 0.7f * density, thumbShadowPaint)
        canvas.drawCircle(thumbX, cy, thumbR, thumbPaint)
    }

    override fun onDetachedFromWindow() { spring.cancel(); super.onDetachedFromWindow() }

    companion object {
        private val FRACTION_PROP = object : FloatPropertyCompat<InlineStepperTrackView>("stepperFraction") {
            override fun getValue(v: InlineStepperTrackView) = v.fraction
            override fun setValue(v: InlineStepperTrackView, value: Float) { v.fraction = value; v.invalidate() }
        }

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

    fun clear() {
        for ((_, v) in pageViews) {
            v.animate().withEndAction(null).cancel()
            (v.getTag(R.id.motion_page_x) as? SpringAnimation)?.cancel()
        }
        pageViews.clear(); lazyStubs.clear(); lazyBinders.clear(); defaultFocus.clear(); rootTriggers.clear()
    }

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

    private var transitionGen = 0

    private fun pageSpring(view: View): SpringAnimation =
        (view.getTag(R.id.motion_page_x) as? SpringAnimation)
            ?: SpringAnimation(view, DynamicAnimation.TRANSLATION_X, 0f).apply {
                spring = SpringForce(0f).setStiffness(Motion.PAGE_SPRING_STIFFNESS).setDampingRatio(Motion.PAGE_SPRING_DAMPING)
                minimumVisibleChange = 0.5f
                view.setTag(R.id.motion_page_x, this)
            }

    private fun transition(from: Page, to: Page, forward: Boolean, focusTarget: View?) {
        val outgoing = pageViews[from]; val incoming = pageViews[to] ?: return
        val gen = ++transitionGen
        for ((_, v) in pageViews) if (v !== outgoing && v !== incoming) {
            v.animate().withEndAction(null).cancel()
            (v.getTag(R.id.motion_page_x) as? SpringAnimation)?.cancel()
            v.visibility = View.GONE; v.alpha = 1f; v.translationX = 0f
        }
        outgoing?.animate()?.withEndAction(null)?.cancel()
        (outgoing?.getTag(R.id.motion_page_x) as? SpringAnimation)?.cancel()
        incoming.animate().withEndAction(null).cancel()
        (incoming.getTag(R.id.motion_page_x) as? SpringAnimation)?.cancel()
        if (!animateTransitions || reducedMotion || !ValueAnimator.areAnimatorsEnabled()) {
            outgoing?.apply { visibility = View.GONE; alpha = 1f; translationX = 0f }
            incoming.apply { visibility = View.VISIBLE; alpha = 1f; translationX = 0f }
            focusView(incoming, focusTarget); return
        }
        // Dual-page synchronized parallax push/pop: outgoing counter-slides and fades out (zero text ghosting)
        // while incoming springs cleanly into place with spatial continuity.
        val containerW = (incoming.parent as? View)?.width?.toFloat()?.takeIf { it > 0f } ?: (350f * density)
        val travelIn = if (forward) containerW * 0.16f else -containerW * 0.12f
        val travelOut = if (forward) -containerW * 0.10f else containerW * 0.14f

        if (outgoing != null && outgoing !== incoming) {
            outgoing.visibility = View.VISIBLE
            outgoing.alpha = 1f
            outgoing.animate()
                .alpha(0f)
                .translationX(travelOut)
                .setDuration(Motion.duration(false, Motion.DRAWER_PAGE_OUT_MS).toLong())
                .setInterpolator(Motion.DECEL_CRISP)
                .withEndAction {
                    if (gen == transitionGen && state.current() != from) {
                        outgoing.visibility = View.GONE
                        outgoing.alpha = 1f
                        outgoing.translationX = 0f
                    }
                }
                .start()
        }

        incoming.visibility = View.VISIBLE
        incoming.bringToFront()
        incoming.translationX = travelIn
        MotionTransitions.fadeTo(incoming, 1f, Motion.DRAWER_PAGE_IN_MS, animate = true, startAlpha = 0f)
        pageSpring(incoming).apply { setStartValue(travelIn); animateToFinalPosition(0f) }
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
