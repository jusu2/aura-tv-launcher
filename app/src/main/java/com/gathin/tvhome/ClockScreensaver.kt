package com.gathin.tvhome

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.LauncherPrefs
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import com.gathin.tvhome.wallpaper.MediaDecoder
import com.gathin.tvhome.wallpaper.MediaUrl
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.WallpaperMood
import com.gathin.tvhome.wallpaper.WallpaperPrefs
import com.gathin.tvhome.wallpaper.WallpaperRotation
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Random

/** Shared screensaver clock scene (drift + glow or dimmed wallpaper rotation) used by ClockDream and ClockActivity. */
internal class ClockScene(root: View) {
    private val handler = Handler(Looper.getMainLooper())
    private val random = Random()
    private val content: View = root.findViewById(R.id.dreamContent)
    private val ambient: ImageView = root.findViewById(R.id.dreamAmbient)
    private val glow = GradientDrawable().apply { gradientType = GradientDrawable.RADIAL_GRADIENT }
    private val glowColors = IntArray(3)

    private var colorIndex = random.nextInt(PALETTE.size)
    private var glowColor = 0
    private var wallpaperShown = false
    private var wallpaperFile: File? = null
    private var wallpaperShade = 0
    private var wallpaperRes: Resources? = null
    private var wallpaperGeneration = 0
    private var rotation: MutableList<File>? = null
    private var rotationMs = 0L
    private var shownMs = 0L
    private var order = ""
    private var moods: Map<String, Set<String>> = emptyMap()
    private var latitude = ""
    private var longitude = ""

    private val tick = object : Runnable {
        override fun run() {
            moveClock(); shiftGlow(); advanceWallpaper()
            handler.postDelayed(this, MOVE_MS)
        }
    }

    init {
        ambient.background = glow
        ambient.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ -> glow.gradientRadius = (r - l) * 0.55f }
        setGlow(PALETTE[colorIndex])
    }

    fun start() {
        content.alpha = 0f
        content.post {
            placeClock()
            MotionTransitions.fadeTo(content, 1f, Motion.CLOCK_DREAM_FADE_IN_MS, animate = true)
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, MOVE_MS)
        if (wallpaperFile != null && !wallpaperShown) loadWallpaper()
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        MotionTransitions.cancel(content)
        glowAnimator?.cancel()
        wallpaperGeneration++
        val layer = ambient.drawable as? LayerDrawable
        val bmp = (layer?.getDrawable(0) as? BitmapDrawable)?.bitmap
        ambient.setImageDrawable(null)
        bmp?.takeUnless { it.isRecycled }?.recycle()
        wallpaperShown = false
    }

    fun useHomeWallpaper(ctx: Context) {
        val cfg = try { Config.cached(ctx) ?: return } catch (_: RuntimeException) { return }
        if (!cfg.clockWallpaper) {
            if (!cfg.clockGlow) { wallpaperShown = true; ambient.background = null }
            return
        }
        val shown = LauncherPrefs.wallpaperRotation(ctx).getString(WallpaperPrefs.KEY_IMAGE, "").orEmpty()
        wallpaperFile = shown.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        if (cfg.wallpaperSource == UniversalWallpaperEngine.SOURCE_LOCAL || cfg.wallpaperSource == UniversalWallpaperEngine.SOURCE_CAROUSEL) {
            val list = ArrayList(cfg.wallpapers)
            val choices = LauncherPrefs.settings(ctx)
            if (!choices.contains(Config.WALLPAPER_CHOICE_KEY) && (choices.contains(UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE) || list.isEmpty())) {
                for (f in WallpaperRotation.allAvailable(ctx, null)) if (f !in list) list.add(f)
            }
            rotation = list
            val current = WallpaperRotation.find(list, shown)
            if (wallpaperFile == null && list.isNotEmpty()) wallpaperFile = current ?: list[0]
            val fallback = if (cfg.wallpaperRotationMinutes > 0) cfg.wallpaperRotationMinutes else UniversalWallpaperEngine.DEFAULT_INTERVAL_MIN
            rotationMs = choices.getInt(UniversalWallpaperEngine.KEY_ROTATION_INTERVAL, fallback) * 60_000L
            order = cfg.wallpaperOrder
            moods = cfg.wallpaperMoods
            latitude = if (moods.isEmpty()) "" else ctx.getString(R.string.latitude)
            longitude = if (moods.isEmpty()) "" else ctx.getString(R.string.longitude)
        }
        wallpaperShade = (cfg.clockWallpaperDim * 255 / 100) shl 24
        wallpaperRes = ctx.resources
    }

    private fun loadWallpaper() {
        val file = wallpaperFile ?: return
        val res = wallpaperRes ?: return
        val shade = wallpaperShade
        val dm = res.displayMetrics
        val gen = ++wallpaperGeneration
        AppExecutors.decode().execute {
            val bmp = decode(file, dm.widthPixels, dm.heightPixels) ?: return@execute
            handler.post {
                if (gen != wallpaperGeneration || wallpaperShown) { bmp.recycle(); return@post }
                wallpaperShown = true
                ambient.background = null
                ambient.setImageDrawable(LayerDrawable(arrayOf<Drawable>(BitmapDrawable(res, bmp), ColorDrawable(shade))))
            }
        }
    }

    private fun advanceWallpaper() {
        val list = rotation ?: return
        val current = wallpaperFile ?: return
        if (rotationMs <= 0 || list.size < 2) return
        shownMs += MOVE_MS
        if (shownMs < rotationMs) return
        shownMs = 0
        val pool = if (moods.isEmpty()) list else {
            val now = LocalDateTime.now()
            val sun = WallpaperMood.sun(now.toLocalDate(), latitude, longitude, ZoneId.systemDefault())
            WallpaperMood.select(list, moods, WallpaperMood.timeOfDay(now.hour * 60 + now.minute, sun[0], sun[1]))
        }
        val next = WallpaperRotation.pick(pool, current.name, order, random) ?: return
        if (next == current) return
        wallpaperFile = next; wallpaperShown = false; loadWallpaper()
    }

    private fun moveClock() {
        MotionTransitions.fadeTo(content, 0f, Motion.CLOCK_DREAM_FADE_OUT_MS, animate = true) {
            placeClock()
            MotionTransitions.fadeTo(content, 1f, Motion.CLOCK_DREAM_FADE_IN_MS, animate = true)
        }
    }

    private fun placeClock() {
        val parent = content.parent as View
        val x = maxOf(0, parent.width - content.width) * (0.1f + 0.8f * random.nextFloat())
        val y = maxOf(0, parent.height - content.height) * (0.1f + 0.8f * random.nextFloat())
        content.x = x; content.y = y
        if (parent.width > 0 && parent.height > 0) {
            glow.setGradientCenter((x + content.width / 2f) / parent.width, (y + content.height / 2f) / parent.height)
        }
    }

    private var glowAnimator: ValueAnimator? = null

    private fun shiftGlow() {
        if (wallpaperShown) return
        val from = glowColor
        colorIndex = (colorIndex + 1) % PALETTE.size
        val to = PALETTE[colorIndex]
        glowAnimator = MotionTransitions.animateColor(glowAnimator, GLOW_BLEND_MS) { f ->
            setGlow(ColorEngine.lerpArgb(from, to, f))
        }
    }

    private fun setGlow(color: Int) {
        glowColor = color
        val c = color and 0x00FFFFFF
        glowColors[0] = 0x40000000 or c; glowColors[1] = 0x14000000 or c; glowColors[2] = c
        glow.colors = glowColors
    }

    companion object {
        private const val MOVE_MS = 60_000L
        private const val GLOW_BLEND_MS = 8000
        private val PALETTE = intArrayOf(0xFF2B5CFF.toInt(), 0xFF00A39A.toInt(), 0xFF8A3FFC.toInt(), 0xFFE0661B.toInt(), 0xFFD6336C.toInt())

        private fun decode(file: File, screenW: Int, screenH: Int): Bitmap? =
            if (MediaUrl.isVideoFile(file)) MediaDecoder.extractVideoFrame(null, file.absolutePath, screenW, screenH)
            else MediaDecoder.decodeCoverImage(file, screenW, screenH, Bitmap.Config.RGB_565)
    }
}

/** Clock screensaver shown by Home itself after home_idle_clock_minutes without input. */
class ClockActivity : Activity() {
    private lateinit var scene: ClockScene

    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dream_clock)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE
        scene = ClockScene(window.decorView).apply { useHomeWallpaper(this@ClockActivity) }
    }

    override fun onResume() { super.onResume(); scene.start() }
    override fun onPause() { scene.stop(); super.onPause(); finish() }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean { if (event.action == KeyEvent.ACTION_UP) finish(); return true }
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean { finish(); return true }
    override fun finish() { super.finish(); @Suppress("DEPRECATION") overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out) }
}

/** System DreamService screensaver sharing ClockScene. */
class ClockDream : DreamService() {
    private var scene: ClockScene? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false; isFullscreen = true; isScreenBright = false
        window?.setBackgroundDrawable(ColorDrawable(0xFF000000.toInt()))
        setContentView(R.layout.dream_clock)
        scene = ClockScene(window.decorView).apply { useHomeWallpaper(this@ClockDream) }
    }

    override fun onDreamingStarted() { super.onDreamingStarted(); scene?.start() }
    override fun onDreamingStopped() { scene?.stop(); super.onDreamingStopped() }
    override fun onDetachedFromWindow() { scene?.stop(); super.onDetachedFromWindow() }
}
