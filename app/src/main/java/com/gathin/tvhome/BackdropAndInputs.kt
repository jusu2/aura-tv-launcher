package com.gathin.tvhome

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
                if (animations && !reducedMotion) ambient.animate().alpha(1f).setDuration(300).start() else ambient.alpha = 1f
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
        view.animate().withEndAction(null).cancel()
        if (!animate || view.visibility != View.VISIBLE) {
            view.alpha = resetAlpha; view.visibility = View.GONE; return
        }
        view.animate().alpha(0f).setDuration(280).withEndAction {
            if (wallpaperMediaActive) { view.alpha = resetAlpha; view.visibility = View.GONE }
        }.start()
    }

    private fun cancelAnim(v: View?) { v?.animate()?.withEndAction(null)?.cancel() }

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
                ambient.animate().alpha(1f).setDuration(600).start()
            }
            changed && newTarget -> {
                if (advancedEffects) transitionAmbient(color)
                else if (color != ambientColor) crossFadeAmbient(color, 200)
            }
            newTarget -> transitionAmbient(color)
        }
    }

    fun showGlowOnly(color: Int, animations: Boolean, reducedMotion: Boolean) {
        stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt)
        heroArt?.let { if (animations && !reducedMotion) it.animate().alpha(0f).setDuration(180).start() else it.alpha = 0f }
        if (!ambientGlowActive || ambient == null) return
        if (!animations || reducedMotion) { setAmbientColor(color); ambient.alpha = 1f; return }
        if (color == ambientColor && ambient.background != null) {
            if (ambient.alpha != 1f) ambient.animate().alpha(1f).setDuration(300).start(); return
        }
        crossFadeAmbient(color, if (ambient.alpha > 0.35f) 200 else 0)
    }

    private fun crossFadeAmbient(color: Int, fadeOutMs: Long) {
        val amb = ambient ?: return
        cancelAnim(amb)
        amb.animate().alpha(0.35f).setDuration(fadeOutMs).withEndAction {
            if (disposed || !hostResumed || !ambientGlowActive) return@withEndAction
            setAmbientColor(color)
            amb.animate().alpha(1f).setDuration(500).start()
        }.start()
    }

    fun hideBackdrop(animations: Boolean, reducedMotion: Boolean) {
        stopAmbientAnimation(); cancelAnim(ambient); cancelAnim(heroArt)
        if (animations && !reducedMotion) {
            if (ambientGlowActive) ambient?.animate()?.alpha(0f)?.setDuration(300)?.start()
            heroArt?.animate()?.alpha(0f)?.setDuration(300)?.start()
        } else {
            ambient?.alpha = 0f; heroArt?.alpha = 0f
        }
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
        stopAmbientAnimation(); amb.animate().cancel()
        if (amb.alpha != 1f) amb.animate().alpha(1f).setDuration(180).start()
        if (color == ambientColor) return
        ambientTargetColor = color; ambientStartColor = ambientColor
        val anim = ambientAnimator ?: ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 360
            addUpdateListener { setAmbientColor(ColorEngine.lerpArgb(ambientStartColor, ambientTargetColor, it.animatedFraction)) }
            ambientAnimator = this
        }
        anim.start()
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
        if (!animations || reducedMotion || artView.alpha == 0f) {
            artView.setImageDrawable(fillDrawable(next)); fadeHeroArt(600, animations, reducedMotion); return
        }
        artView.animate().alpha(0f).setDuration(140).withEndAction {
            if (disposed || !hostResumed || wallpaperMediaActive) return@withEndAction
            artView.setImageDrawable(fillDrawable(next))
            artView.animate().alpha(heroArtAlpha).setDuration(420).start()
        }.start()
    }

    private fun fillDrawable(bitmap: Bitmap) = BitmapDrawable(context.resources, bitmap).apply {
        setDither(true); isFilterBitmap = true; gravity = Gravity.FILL
    }

    private fun fadeHeroArt(ms: Int, animations: Boolean, reducedMotion: Boolean) {
        val artView = heroArt ?: return
        if (!animations) artView.alpha = heroArtAlpha
        else artView.animate().alpha(heroArtAlpha).setDuration(if (reducedMotion) minOf(ms, Motion.REDUCED_MS).toLong() else ms.toLong()).start()
    }

    companion object { private const val TAG = "BackdropController" }
}

/** Vendor source numbers for passthrough inputs, such as Xiaomi's EXTSRC_PLAY route. */
object InputSources {
    fun mapped(mappings: List<String>?, inputId: String?): Int? {
        if (inputId == null || mappings == null) return null
        val input = inputId.substring(inputId.lastIndexOf('/') + 1)
        for (mapping in mappings) {
            val eq = mapping.indexOf('=')
            if (eq <= 0 || mapping.substring(0, eq).trim() != input) continue
            val value = mapping.substring(eq + 1).trim()
            return if (value == "-") -1 else value.toIntOrNull()
        }
        return null
    }
}

/** Strips Philips "Name&TYPE" suffixes into clean emoji-prefixed labels and drops literal "null". */
object InputNames {
    private val TYPE_SUFFIX = Regex("[A-Z][A-Z0-9_]{2,}")

    fun tidy(raw: CharSequence?): String? {
        val s = raw?.toString()?.trim() ?: return null
        if (s.isEmpty() || s == "null") return null
        val amp = s.lastIndexOf('&')
        if (amp < 0 || !TYPE_SUFFIX.matches(s.substring(amp + 1))) return s
        val name = s.substring(0, amp).trim()
        val t = s.substring(amp + 1).uppercase(Locale.ROOT)
        val icon = when {
            "GAME" in t -> "🎮"
            "COMPUTER" in t || t == "PC" -> "💻"
            "BLU" in t || "DVD" in t || "DISC" in t -> "📀"
            "BOX" in t || "STB" in t || "SAT" in t || "CABLE" in t -> "📡"
            "AUDIO" in t || "SOUND" in t || "AMP" in t -> "🔊"
            "CAM" in t -> "📷"
            else -> null
        }
        return when {
            name.isEmpty() -> icon
            icon == null -> name
            else -> "$icon $name"
        }
    }
}

/** Inputs on Coocaa OS (Skyworth) TVs, which register nothing with TvInputManager. */
object CoocaaSources {
    private val LIST = Uri.parse("content://com.skyworth.tv.provider/system/source_list")
    private val METHOD = Uri.parse("content://com.skyworth.tv.sdk.provider/method")
    private val COLUMNS = arrayOf("sourceName", "sourceIndex", "displayName")

    data class Source(val name: String, val index: Int, val label: String)

    fun list(ctx: Context): List<Source> {
        val out = ArrayList<Source>()
        try {
            ctx.contentResolver.query(LIST, COLUMNS, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val label = c.getString(2)?.takeIf { it.isNotEmpty() } ?: name
                    out.add(Source(name, c.getInt(1), label))
                }
            }
        } catch (_: RuntimeException) { return emptyList() }
        out.sortWith(compareBy<Source> { when (it.name) { "HDMI" -> 0; "AV" -> 1; "VOD" -> 3; else -> 2 } }.thenBy { it.index })
        return out
    }

    fun open(ctx: Context, source: Source): Boolean = try {
        val extras = Bundle().apply { putString("name", source.name); putInt("index", source.index) }
        ctx.contentResolver.call(METHOD, "METHOD_GOTO_SOURCE", null, extras)?.getBoolean("ret") == true
    } catch (_: RuntimeException) { false }
}

/** Owns TV input enumeration (HDMI, CEC, AV, Tuner, Coocaa, OEM source panels) and the Inputs menu. */
internal class InputSourceController(
    private val activity: Activity,
    private val host: Host,
    cfg: Config,
    private val density: Float
) {
    interface Host {
        fun root(): ViewGroup
        fun anchor(underGear: Boolean): View
        fun glassPopup(panel: View, width: Int): PopupWindow
        fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int)
        fun addSeparator(rows: LinearLayout)
        fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable)
        fun open(intent: Intent)
        fun setInputsPillVisible(visible: Boolean)
    }

    private val liveTvPkg = cfg.liveTvPackage
    private val liveTvAction = cfg.liveTvAction
    private val liveTvInputId = cfg.liveTvInputId
    private val inputAction = cfg.inputAction
    private val inputSources = cfg.inputSources
    private val inputUriScheme = cfg.inputUriScheme
    private val sourcePanelService = cfg.sourcePanelService
    private val sourcePanelAction = cfg.sourcePanelAction
    private val sourcePanelExtra = cfg.sourcePanelExtra
    private val coocaaSources = cfg.coocaaSources
    private val topMenu = cfg.topMenu
    private val showInputsMenuRow = cfg.showInputsPill
    private val showInputsPill = cfg.showInputsPill && !cfg.topMenu
    private val probeLane = LatestTaskExecutor.on(AppExecutors.io())

    fun showInputsMenuRow(): Boolean = showInputsMenuRow
    fun close() = probeLane.shutdownNow()

    fun applyViewInputsHandler(on: Boolean) {
        val app = activity.applicationContext
        AppExecutors.io().execute {
            val handler = ComponentName(app, InputsRequestActivity::class.java)
            val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            if (app.packageManager.getComponentEnabledSetting(handler) != want) {
                app.packageManager.setComponentEnabledSetting(handler, want, PackageManager.DONT_KILL_APP)
            }
        }
    }

    fun openInputsIfAsked(intent: Intent?, clearIntent: Runnable): Boolean {
        if (intent == null || MainActivity.ACTION_VIEW_INPUTS != intent.action) return false
        clearIntent.run()
        val anchor = host.anchor(topMenu)
        val openNow = { anchor.post { if (!activity.isFinishing && anchor.visibility == View.VISIBLE) { anchor.requestFocus(); showInputs() } } }
        if (anchor.isLaidOut) { openNow(); return true }
        anchor.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() { anchor.viewTreeObserver.removeOnGlobalLayoutListener(this); openNow() }
        })
        return true
    }

    fun updateInputsButton() {
        if (!showInputsPill) { host.setInputsPillVisible(false); return }
        val app = activity.applicationContext
        probeLane.executeLatest {
            var any = liveTvIntent() != null || sourcePanelService.isNotEmpty() || (coocaaSources && CoocaaSources.list(app).isNotEmpty())
            if (!any) {
                val tim = app.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
                any = tim?.tvInputList?.any { it.isPassthroughInput && !it.isHidden(app) } == true
            }
            AppExecutors.main().post { if (!activity.isFinishing && !activity.isDestroyed) host.setInputsPillVisible(any) }
        }
    }

    fun liveTvIntent(): Intent? {
        if (liveTvPkg.isEmpty()) return null
        val pm = activity.packageManager
        pm.getLeanbackLaunchIntentForPackage(liveTvPkg)?.let { return it }
        if (liveTvAction.isEmpty()) return null
        return Intent(liveTvAction).setPackage(liveTvPkg).takeIf { pm.resolveActivity(it, 0) != null }
    }

    fun openSourcePanel() {
        val i = Intent(sourcePanelAction).apply {
            ComponentName.unflattenFromString(sourcePanelService)?.let(::setComponent)
            val eq = sourcePanelExtra.indexOf('=')
            if (eq > 0) sourcePanelExtra.substring(eq + 1).trim().toIntOrNull()?.let {
                putExtra(sourcePanelExtra.substring(0, eq).trim(), it)
            }
        }
        try {
            if (activity.packageManager.resolveActivity(i, 0) != null) {
                activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
            }
            activity.startService(i)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
        }
    }

    fun openInput(inputId: String) {
        val tim = activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        val sourceId = runCatching { tim?.getTvInputInfo(inputId)?.parentId }.getOrNull() ?: inputId
        val source = InputSources.mapped(inputSources, sourceId)
        if (source != null && source >= 0 && inputAction.isNotEmpty()) {
            if (tryStart(Intent(inputAction).putExtra("input", source).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) return
        }
        val uri = TvContract.buildChannelUriForPassthroughInput(inputId)
        val view = (if (inputUriScheme.isEmpty()) Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.cursor.item/channel")
        else Intent(Intent.ACTION_VIEW, uri.buildUpon().scheme(inputUriScheme).build())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (liveTvPkg.isNotEmpty() && tryStart(Intent(view).setPackage(liveTvPkg))) return
        if (tryStart(view)) return
        if (inputAction.isEmpty()) Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
        else host.open(Intent(inputAction).setDataAndType(uri, "vnd.android.cursor.item/channel"))
    }

    private fun tryStart(intent: Intent): Boolean = try {
        activity.startActivity(intent); true
    } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    fun showInputs() {
        val coocaa = if (coocaaSources) CoocaaSources.list(activity) else emptyList()
        if (coocaa.isEmpty() && sourcePanelService.isNotEmpty() && liveTvIntent() == null) { openSourcePanel(); return }
        val anchor = host.anchor(topMenu)
        val panel = activity.layoutInflater.inflate(R.layout.popup_inputs, host.root(), false)
        val rows = panel.findViewById<LinearLayout>(R.id.rows)
        val width = maxOf(anchor.width, (150 * density).toInt())
        val popup = host.glassPopup(panel, width)
        val tunerId = populateTvInputs(rows, popup)

        if (rows.childCount == 0) {
            for (s in coocaa) {
                val icon = when (s.name) { "HDMI" -> R.drawable.ic_input; "VOD" -> R.drawable.ic_livetv; else -> R.drawable.ic_av }
                host.addInputRow(rows, popup, icon, s.label, -1) {
                    if (!CoocaaSources.open(activity, s)) Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (rows.childCount == 0 && sourcePanelService.isNotEmpty()) {
            host.addInputRow(rows, popup, R.drawable.ic_input, activity.getString(R.string.inputs), -1, ::openSourcePanel)
        }
        resolveLiveTvRowIntent(tunerId)?.let { live ->
            if (rows.childCount > 0) host.addSeparator(rows)
            host.addInputRow(rows, popup, R.drawable.ic_livetv, activity.getString(R.string.live_tv), -1) { host.open(live) }
        }
        if (rows.childCount == 0) { Toast.makeText(activity, R.string.no_inputs, Toast.LENGTH_SHORT).show(); return }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf(width, minOf(panel.measuredWidth, (360 * density).toInt()))
        val align = if (activity.resources.getBoolean(R.bool.rtl_menu_bar) != topMenu) Gravity.END else Gravity.START
        host.dropIn(popup, panel, anchor, align)
        rows.getChildAt(0).requestFocus()
    }

    private fun populateTvInputs(rows: LinearLayout, popup: PopupWindow): String? {
        val tim = activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return null
        val inputs = ArrayList(tim.tvInputList).apply {
            sortWith { a, b ->
                val ha = a.type == TvInputInfo.TYPE_HDMI; val hb = b.type == TvInputInfo.TYPE_HDMI
                if (ha != hb) if (ha) -1 else 1
                else a.loadLabel(activity).toString().compareTo(b.loadLabel(activity).toString(), ignoreCase = true)
            }
        }
        val inputIds = inputs.mapTo(HashSet()) { it.id }
        val cecDevices = HashMap<String, MutableList<TvInputInfo>>()
        var hdmiPorts = 0; var hdmiConnected = 0
        for (info in inputs) {
            val parent = info.parentId
            if (parent != null && parent in inputIds) {
                if (info.isPassthroughInput && !info.isHidden(activity)) cecDevices.getOrPut(parent) { ArrayList() }.add(info)
                continue
            }
            if (info.isPassthroughInput && info.type == TvInputInfo.TYPE_HDMI) {
                hdmiPorts++
                if (tim.getInputState(info.id) == TvInputManager.INPUT_STATE_CONNECTED) hdmiConnected++
            }
        }
        val hdmiStateBogus = hdmiPorts > 1 && hdmiConnected == hdmiPorts
        var sawNonHdmi = false
        var tunerId: String? = null; var tunerIsHw = false; var tunerIsAnalog = false

        for (info in inputs) {
            if (info.type == TvInputInfo.TYPE_TUNER
                && (info.serviceInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                && (liveTvInputId.isEmpty() || liveTvInputId == info.id)
            ) {
                val hw = info.id.matches(HW_TUNER); val analog = "analog" in info.id.lowercase(Locale.ROOT)
                val better = tunerId == null || (hw && !tunerIsHw) || (hw == tunerIsHw && tunerIsAnalog && !analog)
                    || (hw == tunerIsHw && analog == tunerIsAnalog && info.id < tunerId)
                if (better) { tunerId = info.id; tunerIsHw = hw; tunerIsAnalog = analog }
            }
            if (!info.isPassthroughInput || info.isHidden(activity)) continue
            if (InputSources.mapped(inputSources, info.id) == -1) continue
            if (info.parentId != null && info.parentId in inputIds) continue

            var label = info.loadLabel(activity)?.toString() ?: info.id
            val hdmi = info.type == TvInputInfo.TYPE_HDMI
            if (hdmi && "HDMI" !in label.uppercase(Locale.ROOT)) label = "HDMI $label"
            val custom = InputNames.tidy(info.loadCustomLabel(activity))
            val named = !custom.isNullOrEmpty() && custom != label
            if (!hdmi && rows.childCount > 0 && !sawNonHdmi) host.addSeparator(rows)
            if (!hdmi) sawNonHdmi = true

            val devices = cecDevices[info.id]
            if (devices != null) {
                for (dev in devices) {
                    val name = InputNames.tidy(dev.loadCustomLabel(activity))?.takeIf { it.isNotEmpty() }
                        ?: (if (named) custom else dev.loadLabel(activity))
                    val devLabel = if (name.isNullOrEmpty()) label else "$name · $label"
                    val state = if (hdmiStateBogus) -1 else tim.getInputState(dev.id)
                    host.addInputRow(rows, popup, R.drawable.ic_input, devLabel, state) { openInput(dev.id) }
                }
                continue
            }
            if (named) label = "$custom · $label"
            val state = if (!hdmi || hdmiStateBogus) -1 else tim.getInputState(info.id)
            host.addInputRow(rows, popup, if (hdmi) R.drawable.ic_input else R.drawable.ic_av, label, state) { openInput(info.id) }
        }
        return tunerId
    }

    private fun resolveLiveTvRowIntent(tunerId: String?): Intent? {
        val liveTv = liveTvIntent() ?: return null
        if (tunerId == null) return liveTv
        val configured = liveTvInputId.isNotEmpty()
        val tuned = Intent(Intent.ACTION_VIEW)
            .setDataAndType(
                if (configured) TvContract.buildChannelsUriForInput(tunerId) else TvContract.buildChannelUriForPassthroughInput(tunerId),
                if (configured) TvContract.Channels.CONTENT_TYPE else TvContract.Channels.CONTENT_ITEM_TYPE
            ).setPackage(liveTvPkg)
        return if (tuned.resolveActivity(activity.packageManager) != null) tuned else liveTv
    }

    companion object { private val HW_TUNER = Regex(".*/HW\\d+$") }
}
