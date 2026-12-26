package com.gathin.tvhome.wallpaper

import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.R
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import java.util.Locale

/**
 * Owns non-wallpaper backdrop layers (ambient app glow, time-of-day sky, cinematic blurred artwork,
 * and readability scrim) with hardware-safe dithering so mode switches need no activity recreation.
 */
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.HeroArt
import com.gathin.tvhome.glass.SkyView
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions

internal class BackdropController(
    private val context: Context,
    private val handler: Handler,
    private val sky: SkyView?,
    private val ambient: View?,
    private val heroArt: ImageView?,
    private val heroScrim: View?,
    cfg: Config
) {
    private val rtl = context.resources.getBoolean(R.bool.rtl_menu_bar)
    private val configuredAmbientGlow = cfg.ambientGlow
    private val cinematic = cfg.cinematicHome
    private val glowStyle = cfg.glowStyle
    private val skyIntensity = cfg.skyIntensity
    private val heroArtAlpha = cfg.cinematicArt / 100f
    private val scrimPercent = cfg.cinematicScrim

    private val heroArtCache = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean {
            if (size <= 8) return false
            val bmp = eldest.value
            if (!bmp.isRecycled && (heroArt?.drawable as? BitmapDrawable)?.bitmap !== bmp) bmp.recycle()
            return true
        }
    }
    private val heroArtLoader = LatestTaskExecutor.on(AppExecutors.decode())

    private var wallpaperMediaActive = false
    private var ambientGlowActive = false
    private var hostResumed = false
    private var disposed = false
    private var heroArtGeneration = 0
    private var heroArtKey: String? = null
    private var cachedScrim: Drawable? = null
    private var ambientColor = -1
    private var ambientStartColor = 0
    private var ambientAnimator: ValueAnimator? = null
    private var ambientTargetColor = 0

    init {
        ambient?.forceHasOverlappingRendering(false)
        heroArt?.forceHasOverlappingRendering(false)
        applyMediaVisibility(false, false)
    }

    fun isAmbientActive(): Boolean = ambientGlowActive
    fun onResume() { hostResumed = true }
    fun updateSky() { if (!wallpaperMediaActive) sky?.update() }

    fun setWallpaperMediaActive(
        mediaActive: Boolean, focusedPosition: Int, adapter: AppAdapter?, dockFocused: Boolean,
        animations: Boolean, reducedMotion: Boolean, homeResumed: Boolean, lastFocusedKey: String?
    ): Boolean {
        hostResumed = homeResumed
        if (mediaActive == wallpaperMediaActive) return false
        applyMediaVisibility(mediaActive, mediaActive && homeResumed && animations && !reducedMotion)
        if (!mediaActive && homeResumed && adapter != null && focusedPosition in 0 until adapter.appCount()) {
            val color = adapter.ambientColorAt(focusedPosition)
            if (ambientGlowActive && ambient != null) {
                setAmbientColor(color)
                MotionTransitions.fadeTo(ambient, 1f, Motion.AMBIENT_FADE_MS, animations && !reducedMotion, reducedMotion)
            }
            if (dockFocused && cinematic && heroArtAlpha > 0f) {
                showHeroArt(focusedPosition, adapter, animations, reducedMotion)
            }
        }
        return true
    }

    private fun applyMediaVisibility(mediaActive: Boolean, animateFadeOut: Boolean) {
        wallpaperMediaActive = mediaActive
        ambientGlowActive = !mediaActive && configuredAmbientGlow
        if (mediaActive) {
            stopAmbientAnimation()
            fadeOrHide(ambient, animateFadeOut, 0f)
            fadeOrHide(heroArt, animateFadeOut, 0f)
            fadeOrHide(heroScrim, animateFadeOut, 1f)
            fadeOrHide(sky, animateFadeOut, 1f)
            if (!animateFadeOut) clearHeroArtCache()
            return
        }
        cancelAnim(ambient); cancelAnim(heroArt); cancelAnim(heroScrim); cancelAnim(sky)
        ambient?.visibility = if (ambientGlowActive) View.VISIBLE else View.GONE
        sky?.let { it.alpha = 1f; it.setIntensity(skyIntensity) }
        heroScrim?.alpha = 1f
        if (cinematic) {
            heroArt?.visibility = if (heroArtAlpha > 0f && !wallpaperMediaActive) View.VISIBLE else View.GONE
            heroScrim?.let { scrimView ->
                if (scrimPercent <= 0 || wallpaperMediaActive) scrimView.visibility = View.GONE
                else {
                    val shade = scrimDrawable().apply { alpha = scrimPercent * 255 / 100 }
                    scrimView.background = shade; scrimView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun fadeOrHide(view: View?, animate: Boolean, resetAlpha: Float) {
        if (view == null) return
        if (!animate || view.visibility != View.VISIBLE) {
            MotionTransitions.cancel(view); view.alpha = resetAlpha; view.visibility = View.GONE; return
        }
        MotionTransitions.fadeTo(view, 0f, Motion.AMBIENT_FADE_MS, animate = true) {
            if (wallpaperMediaActive) { view.alpha = resetAlpha; view.visibility = View.GONE }
        }
    }

    private fun cancelAnim(v: View?) = MotionTransitions.cancel(v)

    fun setAmbientColor(color: Int) {
        val amb = ambient ?: return
        if (color == ambientColor && amb.background != null) return
        ambientColor = color
        val glow = (amb.background as? BitmapDrawable) ?: run {
            val w = 240; val h = 135
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
            when {
                cinematic -> paint.shader = RadialGradient(
                    w * if (rtl) 0.20f else 0.80f, h * 0.06f, w * 0.78f,
                    intArrayOf(0xA6FFFFFF.toInt(), 0x47FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                )
                Config.GLOW_HORIZON == glowStyle -> {
                    paint.shader = LinearGradient(
                        0f, 0f, 0f, h * 0.75f,
                        intArrayOf(0x66FFFFFF, 0x24FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                    paint.shader = RadialGradient(w * 0.5f, -h * 0.25f, w * 0.55f, intArrayOf(0x40FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
                }
                else -> paint.shader = RadialGradient(
                    w * 0.32f, h * 0.42f, w * 0.62f,
                    intArrayOf(0x5CFFFFFF, 0x26FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            fillDrawable(bmp).also { amb.background = it }
        }
        glow.colorFilter = LightingColorFilter(0xFF000000.toInt() or color, 0)
    }

    fun showForHero(
        position: Int, adapter: AppAdapter, heroShownBefore: Boolean, changed: Boolean, newTarget: Boolean,
        color: Int, animations: Boolean, reducedMotion: Boolean, advancedEffects: Boolean,
        homeResumed: Boolean, lastFocusedKey: String?
    ) {
        if (cinematic && heroArtAlpha > 0f && !wallpaperMediaActive) showHeroArt(position, adapter, animations, reducedMotion)
        if (!ambientGlowActive || ambient == null) return
        if (!animations || reducedMotion) {
            cancelAnim(ambient); setAmbientColor(color); ambient.alpha = 1f; return
        }
        when {
            !heroShownBefore -> {
                stopAmbientAnimation(); cancelAnim(ambient); setAmbientColor(color)
                MotionTransitions.fadeTo(ambient, 1f, Motion.AMBIENT_REVEAL_MS, animate = true)
            }
            newTarget || changed -> transitionAmbient(color)
        }
    }

    fun showGlowOnly(color: Int, animations: Boolean, reducedMotion: Boolean) {
        stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt)
        MotionTransitions.fadeTo(heroArt, 0f, Motion.HERO_SETTLE_MS, animations && !reducedMotion, reducedMotion)
        if (!ambientGlowActive || ambient == null) return
        if (!animations || reducedMotion) { setAmbientColor(color); ambient.alpha = 1f; return }
        transitionAmbient(color)
    }

    fun hideBackdrop(animations: Boolean, reducedMotion: Boolean) {
        stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt)
        val anim = animations && !reducedMotion
        if (ambientGlowActive) MotionTransitions.fadeTo(ambient, 0f, Motion.AMBIENT_FADE_MS, anim, reducedMotion)
        MotionTransitions.fadeTo(heroArt, 0f, Motion.AMBIENT_FADE_MS, anim, reducedMotion)
    }

    fun resetFocusAlpha() {
        ambient?.let { cancelAnim(it); it.alpha = 0f }
        heroArt?.let { cancelAnim(it); it.alpha = 0f }
    }

    fun invalidateArtwork(key: String?) {
        if (key != null) {
            heroArtCache.remove(key)?.let { bmp ->
                if (!bmp.isRecycled && (heroArt?.drawable as? BitmapDrawable)?.bitmap !== bmp) bmp.recycle()
            }
        }
        heroArtKey = null; heroArtGeneration++
    }

    fun clearHeroArtCache() {
        val activeBmp = if (hostResumed && !wallpaperMediaActive) (heroArt?.drawable as? BitmapDrawable)?.bitmap else null
        if (activeBmp == null) heroArt?.setImageDrawable(null)
        for (bmp in heroArtCache.values) {
            if (bmp !== activeBmp && !bmp.isRecycled) bmp.recycle()
        }
        heroArtCache.clear(); heroArtKey = null; heroArtGeneration++; heroArtLoader.cancelPending()
    }

    fun onPause() { hostResumed = false; stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt) }

    fun onDestroy() {
        disposed = true; hostResumed = false; stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt)
        heroArt?.setImageDrawable(null); clearHeroArtCache(); heroArtLoader.shutdownNow()
        (ambient?.background as? BitmapDrawable)?.bitmap?.takeUnless { it.isRecycled }?.recycle()
        ambient?.background = null
        (cachedScrim as? BitmapDrawable)?.bitmap?.takeUnless { it.isRecycled }?.recycle()
        heroScrim?.background = null; cachedScrim = null
    }

    private fun transitionAmbient(color: Int) {
        val amb = ambient ?: return
        if (ambientAnimator?.isRunning == true && ambientTargetColor == color) return
        stopAmbientAnimation(); cancelAnim(amb)
        if (amb.background == null) setAmbientColor(color)
        if (amb.alpha != 1f) MotionTransitions.fadeTo(amb, 1f, Motion.AMBIENT_FADE_MS, animate = true)
        if (color == ambientColor) return
        ambientTargetColor = color; ambientStartColor = ambientColor
        ambientAnimator = MotionTransitions.animateColor(ambientAnimator, Motion.AMBIENT_BLEND_MS) { f ->
            setAmbientColor(ColorEngine.lerpArgb(ambientStartColor, ambientTargetColor, f))
        }
    }

    private fun stopAmbientAnimation() { ambientAnimator?.cancel() }

    private fun scrimDrawable(): Drawable = cachedScrim ?: run {
        val w = 240; val h = 135
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = LinearGradient(
            if (rtl) w.toFloat() else 0f, 0f, if (rtl) 0f else w.toFloat(), 0f,
            intArrayOf(0xD1060406.toInt(), 0x59060406, 0x00060406), floatArrayOf(0f, 0.42f, 0.7f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        paint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x00060406, 0x00060406, 0xDB060406.toInt(), 0xFF060406.toInt()),
            floatArrayOf(0f, 0.28f, 0.58f, 0.76f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        fillDrawable(bmp).also { cachedScrim = it }
    }

    private fun showHeroArt(position: Int, adapter: AppAdapter, animations: Boolean, reducedMotion: Boolean) {
        val artView = heroArt ?: return
        if (wallpaperMediaActive) return
        val key = adapter.keyAt(position) ?: return
        artView.animate().cancel()
        if (key == heroArtKey) { fadeHeroArt(420, animations, reducedMotion); return }
        heroArtKey = key
        heroArtCache[key]?.let { applyHeroArt(it, animations, reducedMotion); return }
        val source = adapter.artworkAt(position)
        val state = source?.constantState
        if (state == null) {
            if (source == null) artView.setImageDrawable(null)
            else HeroArt.from(source)?.let { heroArtCache[key] = it; applyHeroArt(it, animations, reducedMotion) }
            return
        }
        val copy = try { state.newDrawable().mutate() } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to copy shelf artwork", e); return
        }
        val req = ++heroArtGeneration
        heroArtLoader.executeLatest {
            val result = try { HeroArt.from(copy) } catch (e: Throwable) {
                Log.w(TAG, "Unable to prepare shelf artwork", e); null
            }
            handler.post {
                if (disposed || req != heroArtGeneration || key != heroArtKey) { result?.recycle(); return@post }
                if (result != null) {
                    heroArtCache[key] = result
                    if (hostResumed && !wallpaperMediaActive) applyHeroArt(result, animations, reducedMotion) else heroArtKey = null
                }
            }
        }
    }

    private fun applyHeroArt(next: Bitmap, animations: Boolean, reducedMotion: Boolean) {
        val artView = heroArt ?: return
        cancelAnim(artView)
        artView.setImageDrawable(fillDrawable(next))
        if (!animations || reducedMotion) {
            artView.alpha = heroArtAlpha; return
        }
        if (artView.alpha < heroArtAlpha * 0.72f) {
            artView.alpha = maxOf(artView.alpha, heroArtAlpha * 0.45f)
        }
        fadeHeroArt(Motion.HERO_ART_FADE_MS, animations, reducedMotion)
    }

    private fun fillDrawable(bitmap: Bitmap) = BitmapDrawable(context.resources, bitmap).apply {
        setDither(true); isFilterBitmap = true; gravity = Gravity.FILL
    }

    private fun fadeHeroArt(ms: Int, animations: Boolean, reducedMotion: Boolean) {
        MotionTransitions.fadeTo(heroArt, heroArtAlpha, ms, animations, reducedMotion)
    }

    companion object { private const val TAG = "BackdropController" }
}
