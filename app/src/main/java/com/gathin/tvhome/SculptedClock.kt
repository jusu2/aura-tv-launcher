package com.gathin.tvhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.view.View
import android.widget.TextClock
import com.gathin.tvhome.glass.ClockToneTokens
import com.gathin.tvhome.glass.DesktopToneEngine
import com.gathin.tvhome.glass.applyTextShadow
import com.gathin.tvhome.motion.Motion

/** Architectural tabular clock; native TextClock owns timekeeping with zero idle animation loop. */
class SculptedClock @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextClock(context, attrs) {

    private var initialized = false
    private val digits = Array(4) { Digit() }
    private val separator = object : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, metrics: Paint.FontMetricsInt?) =
            Math.round(paint.textSize * .24f)
        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val prevColor = paint.color
            val prevShader = paint.shader
            paint.shader = null
            paint.color = colonColor
            val w = paint.measureText(":")
            val cx = x + Math.round(paint.textSize * .24f) * .5f
            canvas.drawText(":", cx - w * .5f, y - paint.textSize * .07f, paint)
            paint.color = prevColor
            paint.shader = prevShader
        }
    }
    private val transition = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.duration(false, Motion.CLOCK_DIGIT_MS).toLong(); interpolator = Motion.ROW_CURVE
        addUpdateListener { progress = it.animatedFraction; invalidate() }
    }

    private var displayed = ""
    private var progress = 1f
    private var motionEnabled = false
    private var tinted = true
    private var gradient: Shader? = null
    private var toneTokens: ClockToneTokens = DesktopToneEngine.resolveClock(0, false)
    private var darkInk = false
    private var colonColor = toneTokens.colonColor

    init {
        initialized = true
        setText(text, BufferType.NORMAL)
    }

    fun setMotionEnabled(enabled: Boolean) { motionEnabled = enabled; if (!enabled) settle() }
    fun setTinted(enabled: Boolean) { if (tinted != enabled) { tinted = enabled; invalidate() } }
    fun setWallpaperAccent(accent: Int) = applyToneTokens(DesktopToneEngine.resolveClock(accent, darkInk))
    fun setWallpaperTone(accent: Int, useDarkInk: Boolean) = applyToneTokens(DesktopToneEngine.resolveClock(accent, useDarkInk))

    internal fun applyToneTokens(tokens: ClockToneTokens) {
        if (toneTokens == tokens) return
        toneTokens = tokens
        darkInk = tokens.darkInk
        colonColor = tokens.colonColor
        applyTextShadow(tokens.shadow, resources.displayMetrics.density)
        updateGradient()
        if (tinted || darkInk) invalidate()
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        if (!initialized || text == null) { super.setText(text, type); return }
        val value = text.toString()
        if (value == displayed) return
        val colon = value.indexOf(':')
        if (colon !in 1..2 || value.length != colon + 3) {
            settle(); displayed = value; super.setText(text, type); return
        }
        val animate = motionEnabled && displayed.isNotEmpty() && isShown && hasWindowFocus() && ValueAnimator.areAnimatorsEnabled()
        transition.cancel()
        progress = if (animate) 0f else 1f
        val styled = SpannableString(value)
        var slot = 2 - colon
        for (i in value.indices) {
            if (i == colon) styled.setSpan(separator, i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            else {
                val d = digits[slot++]
                d.changed = displayed.length != value.length || displayed[i] != value[i]
                d.glyph = value.substring(i, i + 1)
                styled.setSpan(d, i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        displayed = value
        super.setText(styled, type)
        if (animate) transition.start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); updateGradient() }

    private fun updateGradient() {
        if (width <= 0 || height <= 0) return
        val colors = intArrayOf(toneTokens.gradientTop, toneTokens.gradientMid, toneTokens.gradientBot)
        gradient = LinearGradient(0f, 0f, 0f, height.toFloat(), colors, null, Shader.TileMode.CLAMP)
    }

    override fun onWindowFocusChanged(focused: Boolean) { super.onWindowFocusChanged(focused); if (!focused) settle() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) { super.onVisibilityChanged(changedView, visibility); if (!isShown) settle() }
    override fun onDetachedFromWindow() { settle(); super.onDetachedFromWindow() }

    private fun settle() {
        if (!initialized) return
        transition.cancel()
        if (progress != 1f) { progress = 1f; invalidate() }
    }

    private inner class Digit : ReplacementSpan() {
        var changed = false
        var glyph = ""
        private var glyphWidth = 0f

        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
            glyphWidth = paint.measureText(glyph)
            metrics?.let { paint.getFontMetricsInt(it) }
            return Math.round(paint.textSize * .57f)
        }

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val sz = paint.textSize
            val rem = if (changed) 1f - progress else 0f
            val cx = x + Math.round(sz * .57f) * .5f
            val base = y - sz * rem * .06f
            val prev = paint.shader
            val prevAlpha = paint.alpha
            paint.shader = if (tinted) gradient else null
            if (rem > 0f) paint.alpha = Math.round(prevAlpha * (1f - rem * 0.45f))
            canvas.drawText(glyph, cx - glyphWidth * .5f, base, paint)
            paint.alpha = prevAlpha
            paint.shader = prev
        }
    }
}
