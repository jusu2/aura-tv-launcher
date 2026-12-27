package com.gathin.tvhome.home

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.LastOpened
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.HeroToneTokens
import com.gathin.tvhome.glass.applyTextShadow
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import com.gathin.tvhome.wallpaper.BackdropController
import java.util.function.IntConsumer

/** Owns the top hero shelf (focused app title, "Last opened" subtitle, and canvas-drawn dock dots). */
internal class HeroShelfController(
    private val context: Context,
    private val hero: View,
    private val heroName: TextView,
    private val heroMeta: TextView,
    private val heroDots: LinearLayout,
    private val backdropController: BackdropController,
    cfg: Config,
    private val density: Float,
    private val heroDockGap: Float,
    private val pagedDock: Boolean,
    private val rtlAppGrid: Boolean
) {
    private val columns = cfg.columns
    private val cinematic = cfg.cinematicHome
    private val heroDotsShown = cfg.cinematicDots
    private val dotsView = DotsView(context, density)

    private var heroShown = false
    private var heroTargetKey: String? = null
    private var lastHeroPosition = -1
    private var heroDarkInk = false
    private var heroPrimaryColor = 0xFFFFFFFF.toInt()
    private var heroMetaColor = 0xB8FFFFFF.toInt()
    private var heroMetaStrongColor = 0xFFFFFFFF.toInt()
    private var heroColorAnim: ValueAnimator? = null

    init {
        hero.forceHasOverlappingRendering(false)
        if (cinematic) {
            heroName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            heroName.letterSpacing = -0.025f
            heroName.setShadowLayer(6f * density, 0f, 2f * density, 0x7A000000)
            heroMeta.setShadowLayer(4f * density, 0f, 1f * density, 0x70000000)
            heroMeta.visibility = View.INVISIBLE
            heroDots.removeAllViews()
            heroDots.addView(dotsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (6 * density).toInt()))
            heroDots.visibility = if (heroDotsShown) View.VISIBLE else View.GONE
        }
        if (!cfg.dockTitle) hero.visibility = View.GONE
    }

    fun applyToneTokens(tokens: HeroToneTokens, animate: Boolean) {
        heroName.applyTextShadow(tokens.titleShadow, density)
        heroMeta.applyTextShadow(tokens.metaShadow, density)
        heroDarkInk = tokens.darkInk
        heroMetaStrongColor = tokens.metaStrong
        dotsView.setPalette(tokens.dotIdle, tokens.dotActive)
        heroColorAnim?.cancel()
        if (!animate) {
            heroPrimaryColor = tokens.primary; heroMetaColor = tokens.meta
            heroName.setTextColor(tokens.primary); heroMeta.setTextColor(tokens.meta)
            recolorMetaSpan()
            return
        }
        val sP = heroName.currentTextColor; val sM = heroMeta.currentTextColor
        heroPrimaryColor = tokens.primary; heroMetaColor = tokens.meta
        heroColorAnim = MotionTransitions.animateColor(heroColorAnim, Motion.HEADER_TINT_MS) { f ->
            heroName.setTextColor(ColorEngine.lerpArgb(sP, tokens.primary, f))
            heroMeta.setTextColor(ColorEngine.lerpArgb(sM, tokens.meta, f))
        }
        recolorMetaSpan()
    }

    private fun recolorMetaSpan() {
        val current = heroMeta.text as? SpannableString ?: return
        val spans = current.getSpans(0, current.length, ForegroundColorSpan::class.java)
        for (span in spans) {
            val start = current.getSpanStart(span); val end = current.getSpanEnd(span)
            current.removeSpan(span)
            current.setSpan(ForegroundColorSpan(heroMetaStrongColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        heroMeta.text = current
    }

    fun measuredHeight(): Int = hero.measuredHeight
    fun resetOnReload() { heroShown = false; lastHeroPosition = -1; hero.alpha = 0f; dotsView.settle() }
    fun onPause() { MotionTransitions.cancel(hero); heroColorAnim?.cancel(); dotsView.settle() }

    fun showHero(
        position: Int, dockTopInRoot: Float, adapter: AppAdapter,
        animations: Boolean, reducedMotion: Boolean, advancedEffects: Boolean,
        homeResumed: Boolean, lastFocusedKey: String?, onAmbientHeaderAccent: IntConsumer?
    ) {
        val label = adapter.labelAt(position)
        val color = adapter.ambientColorAt(position)
        if (backdropController.isAmbientActive() && color != 0) {
            onAmbientHeaderAccent?.accept(color)
        }
        val y = dockTopInRoot - heroDockGap - hero.height
        val changed = !label.contentEquals(heroName.text)
        val key = adapter.keyAt(position)
        val newTarget = heroTargetKey != key
        val prevPos = lastHeroPosition
        if (newTarget) { heroTargetKey = key; lastHeroPosition = position; MotionTransitions.cancel(hero) }
        backdropController.showForHero(position, adapter, heroShown, changed, newTarget, color, animations, reducedMotion, advancedEffects, homeResumed, lastFocusedKey)

        val anim = animations && !reducedMotion
        if (!anim) {
            MotionTransitions.cancel(hero)
            fillHero(position, label, adapter, false); hero.y = y; hero.translationX = 0f; hero.alpha = 1f; heroShown = true
            return
        }
        when {
            !heroShown -> {
                fillHero(position, label, adapter, false); hero.y = y; hero.translationX = 0f
                MotionTransitions.fadeTo(hero, 1f, Motion.HERO_REVEAL_MS, animate = true, reduced = false)
                heroShown = true
            }
            changed && newTarget -> {
                val rawDir = if (prevPos >= 0) (position - prevPos).compareTo(0) else 1
                val dir = if (rawDir == 0) 1 else if (rtlAppGrid) -rawDir else rawDir
                fillHero(position, label, adapter, true)
                hero.y = y
                MotionTransitions.glideIn(hero, dir * 10f * density, 0.65f, Motion.HERO_GLIDE_MS, animate = true, reduced = false)
            }
            else -> {
                hero.y = y
                if (newTarget) {
                    fillHero(position, label, adapter, true)
                    MotionTransitions.glideIn(hero, hero.translationX, hero.alpha, Motion.HERO_SETTLE_MS, animate = true, reduced = false)
                }
            }
        }
    }

    fun showGlowOnly(position: Int, adapter: AppAdapter, animations: Boolean, reducedMotion: Boolean) {
        heroTargetKey = null; lastHeroPosition = -1; heroShown = false
        MotionTransitions.fadeTo(hero, 0f, Motion.HERO_SETTLE_MS, animations && !reducedMotion, reducedMotion)
        backdropController.showGlowOnly(adapter.ambientColorAt(position), animations, reducedMotion)
    }

    fun hideHero(animations: Boolean, reducedMotion: Boolean) {
        heroTargetKey = null; lastHeroPosition = -1
        if (!heroShown) return
        heroShown = false
        MotionTransitions.fadeTo(hero, 0f, Motion.HERO_HIDE_MS, animations && !reducedMotion, reducedMotion)
        backdropController.hideBackdrop(animations, reducedMotion)
    }

    private fun fillHero(position: Int, label: String, adapter: AppAdapter, animateDots: Boolean) {
        heroName.text = label
        if (!cinematic) return
        val whenMs = LastOpened.get(context, adapter.packageAt(position))
        if (whenMs <= 0) heroMeta.visibility = View.INVISIBLE
        else {
            val rel = LastOpened.describe(context, whenMs)
            val text = context.getString(R.string.last_opened, rel)
            val line = SpannableString(text)
            val at = text.indexOf(rel)
            if (at >= 0) line.setSpan(ForegroundColorSpan(heroMetaStrongColor), at, at + rel.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            heroMeta.text = line; heroMeta.visibility = View.VISIBLE
        }
        if (heroDotsShown) {
            val rowStart = if (pagedDock) (position / columns) * columns else 0
            val count = if (!pagedDock || position < columns) minOf(adapter.dockFilled(), columns)
            else minOf(columns, maxOf(0, adapter.appCount() - rowStart))
            val active = if (pagedDock) position - rowStart else position
            heroDots.visibility = if (count > 1) View.VISIBLE else View.INVISIBLE
            dotsView.update(count, if (rtlAppGrid) count - 1 - active else active, animateDots)
        }
    }

    /** Fluid spring-morphed worm indicator pills synchronized with focus changes. */
    private class DotsView(context: Context, density: Float) : View(context) {
        private val dotSize = 5f * density
        private val activeWidth = 20f * density
        private val gap = 6f * density
        private val radius = dotSize * 0.5f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var count = 0
        private var activeIndex = 0
        private var pos = 0f
        private var idleColor = 0x48FFFFFF
        private var activeColor = 0xF2FFFFFF.toInt()
        private var spring: SpringAnimation? = null

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun setPalette(idle: Int, active: Int) {
            if (idleColor != idle || activeColor != active) {
                idleColor = idle; activeColor = active; invalidate()
            }
        }

        fun update(nextCount: Int, nextActive: Int, animate: Boolean) {
            val c = maxOf(0, nextCount)
            val a = nextActive.coerceIn(0, maxOf(0, c - 1))
            val resized = c != count
            if (!resized && a == activeIndex) return
            count = c; activeIndex = a
            if (resized) requestLayout()
            if (!animate || resized || !ValueAnimator.areAnimatorsEnabled()) {
                spring?.cancel(); pos = a.toFloat(); spring?.spring?.finalPosition = pos; invalidate()
            } else {
                val s = spring ?: SpringAnimation(this, POS_PROP).also { Motion.configureDockPage(it); spring = it }
                s.animateToFinalPosition(a.toFloat())
            }
        }

        fun settle() {
            spring?.cancel()
            pos = activeIndex.toFloat()
            invalidate()
        }

        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val w = if (count <= 0) 0 else Math.round(activeWidth + maxOf(0, count - 1) * (dotSize + gap))
            setMeasuredDimension(resolveSize(w, wSpec), resolveSize(Math.round(dotSize), hSpec))
        }

        override fun onDraw(canvas: Canvas) {
            if (count <= 1) return
            var x = 0f; val top = (height - dotSize) * 0.5f; val bottom = top + dotSize
            for (i in 0 until count) {
                val prox = maxOf(0f, 1f - kotlin.math.abs(pos - i))
                val w = dotSize + (activeWidth - dotSize) * prox
                paint.color = ColorEngine.lerpArgb(idleColor, activeColor, prox)
                rect.set(x, top, x + w, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)
                x += w + gap
            }
        }

        companion object {
            private val POS_PROP = object : FloatPropertyCompat<DotsView>("heroDotPos") {
                override fun getValue(v: DotsView) = v.pos
                override fun setValue(v: DotsView, value: Float) { v.pos = value; v.invalidate() }
            }
        }
    }
}
