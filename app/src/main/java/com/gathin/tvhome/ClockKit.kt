package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.MediaDecoder
import com.gathin.tvhome.wallpaper.MediaUrl
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextClock
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.WallpaperMood
import com.gathin.tvhome.wallpaper.WallpaperPrefs
import com.gathin.tvhome.wallpaper.WallpaperRotation
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Random
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** Offline NOAA solar sunrise/sunset equations (pure JVM math). */
object Sun {
    fun riseAndSet(date: LocalDate, latitude: Double, longitude: Double, zone: ZoneId): IntArray? {
        val offset = zone.rules.getOffset(date.atTime(12, 0)).totalSeconds / 60
        val g = 2 * PI / 365 * (date.dayOfYear - 1)
        val eqTime = 229.18 * (0.000075 + 0.001868 * cos(g) - 0.032077 * sin(g) - 0.014615 * cos(2 * g) - 0.040849 * sin(2 * g))
        val decl = 0.006918 - 0.399912 * cos(g) + 0.070257 * sin(g) - 0.006758 * cos(2 * g) + 0.000907 * sin(2 * g) -
            0.002697 * cos(3 * g) + 0.00148 * sin(3 * g)
        val lat = Math.toRadians(latitude)
        val cosHa = cos(Math.toRadians(90.833)) / (cos(lat) * cos(decl)) - tan(lat) * tan(decl)
        if (cosHa > 1 || cosHa < -1) return null
        val ha = Math.toDegrees(acos(cosHa))
        return intArrayOf(
            Math.round(720 - 4 * (longitude + ha) - eqTime + offset).toInt(),
            Math.round(720 - 4 * (longitude - ha) - eqTime + offset).toInt()
        )
    }
}

/** Streams one classical Chinese poetry/Ci line via O(1)-RAM reservoir sampling (0 permanent heap retention). */
object PoetryCatalog {
    fun interface Callback { fun onVerse(line: String) }

    const val ASSET_NAME = "poetry_zh.txt"
    private const val TAG = "PoetryCatalog"
    private val FALLBACK_LINES = arrayOf(
        "海内存知己，天涯若比邻。", "明月松间照，清泉石上流。",
        "山气日夕佳，飞鸟相与还。", "野芳发而幽香，佳木秀而繁阴。",
        "但愿人长久，千里共婵娟。", "小舟从此逝，江海寄余生。",
        "采菊东篱下，悠然见南山。", "春风又绿江南岸，明月何时照我还。"
    )
    private val random = Random()
    private val lock = Any()
    private var lastVerse: String? = null

    fun nextLine(context: Context, callback: Callback) {
        val app = context.applicationContext
        AppExecutors.io().execute {
            val prev = synchronized(lock) { lastVerse }
            val verse = sampleFromAsset(app, prev)
            synchronized(lock) { lastVerse = verse }
            AppExecutors.main().post { callback.onVerse(verse) }
        }
    }

    private fun sampleFromAsset(context: Context, exclude: String?): String = try {
        context.assets.open(ASSET_NAME).use { sampleOne(it, exclude, random) } ?: fallbackVerse(exclude)
    } catch (e: IOException) {
        Log.w(TAG, "Unable to read $ASSET_NAME, using built-in verses", e); fallbackVerse(exclude)
    }

    private fun fallbackVerse(exclude: String?): String {
        val prevIdx = if (exclude == null) -1 else FALLBACK_LINES.indexOf(exclude)
        val idx = pickNextIndex(FALLBACK_LINES.size, prevIdx, random)
        return FALLBACK_LINES[if (idx >= 0) idx else 0]
    }

    /** Single-pass uniform reservoir sample over UTF-8 lines; retains only 1 String in heap. */
    @Throws(IOException::class)
    fun sampleOne(input: InputStream, exclude: String?, rng: Random): String? {
        var chosen: String? = null
        var firstSeen: String? = null
        var eligible = 0
        input.bufferedReader(StandardCharsets.UTF_8).use { r ->
            while (true) {
                val raw = r.readLine() ?: break
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (firstSeen == null) firstSeen = line
                if (line == exclude) continue
                eligible++
                if (rng.nextInt(eligible) == 0) chosen = line
            }
        }
        return chosen ?: firstSeen
    }

    @Throws(IOException::class)
    fun parse(input: InputStream): Array<String> = ArrayList<String>().apply {
        input.bufferedReader(StandardCharsets.UTF_8).use { r ->
            r.forEachLine { line -> line.trim().takeIf { it.isNotEmpty() }?.let(::add) }
        }
    }.toTypedArray()

    fun pickNextIndex(count: Int, previousIndex: Int, random: Random): Int = when {
        count <= 0 -> -1
        count == 1 -> 0
        previousIndex !in 0 until count -> random.nextInt(count)
        else -> random.nextInt(count - 1).let { if (it >= previousIndex) it + 1 else it }
    }
}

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
    private var wallpaperAccent = 0
    private var darkInk = false
    private var colonColor = 0x8CFFFFFF.toInt()

    init {
        initialized = true
        setText(text, BufferType.NORMAL)
    }

    fun setMotionEnabled(enabled: Boolean) { motionEnabled = enabled; if (!enabled) settle() }
    fun setTinted(enabled: Boolean) { if (tinted != enabled) { tinted = enabled; invalidate() } }
    fun setWallpaperAccent(accent: Int) = setWallpaperTone(accent, darkInk)
    fun setWallpaperTone(accent: Int, useDarkInk: Boolean) {
        if (wallpaperAccent != accent || darkInk != useDarkInk) {
            wallpaperAccent = accent
            darkInk = useDarkInk
            val d = resources.displayMetrics.density
            if (darkInk) {
                val ink = ColorEngine.deepHarmonicInk(accent)
                colonColor = ColorEngine.withAlpha(ink, 0x88)
                setShadowLayer(7f * d, 0f, 1f * d, 0xA8FFFFFF.toInt())
            } else {
                colonColor = if (accent == 0) 0x8CFFFFFF.toInt()
                else ColorEngine.withAlpha(ColorEngine.luminousHarmonicTint(accent, 0.34f), 0xA4)
                setShadowLayer(7f * d, 0f, 2f * d, 0x8C000000.toInt())
            }
            updateGradient()
            if (tinted || darkInk) invalidate()
        }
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
        val colors = when {
            darkInk -> {
                val baseInk = ColorEngine.deepHarmonicInk(wallpaperAccent)
                intArrayOf(
                    ColorEngine.withAlpha(baseInk, 0xF5),
                    ColorEngine.withAlpha(ColorEngine.liftTowardsWhite(baseInk, 0.08f), 0xEB),
                    ColorEngine.withAlpha(ColorEngine.liftTowardsWhite(baseInk, 0.16f), 0xDE)
                )
            }
            wallpaperAccent == 0 -> intArrayOf(0xFFFFFFFF.toInt(), 0xFFF2F5FA.toInt(), 0xFFDCE5F2.toInt())
            else -> intArrayOf(
                ColorEngine.luminousHarmonicTint(wallpaperAccent, 0.16f),
                ColorEngine.luminousHarmonicTint(wallpaperAccent, 0.34f),
                ColorEngine.luminousHarmonicTint(wallpaperAccent, 0.50f)
            )
        }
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
        val shown = ctx.getSharedPreferences(WallpaperPrefs.ROTATION_PREFS, Context.MODE_PRIVATE)
            .getString(WallpaperPrefs.KEY_IMAGE, "").orEmpty()
        wallpaperFile = shown.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        if (cfg.wallpaperSource == UniversalWallpaperEngine.SOURCE_LOCAL || cfg.wallpaperSource == UniversalWallpaperEngine.SOURCE_CAROUSEL) {
            val list = ArrayList(cfg.wallpapers)
            val choices = ctx.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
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
        // Zero .withLayer() offscreen FBO allocation: direct RenderNode alpha transition via MotionTransitions.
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
