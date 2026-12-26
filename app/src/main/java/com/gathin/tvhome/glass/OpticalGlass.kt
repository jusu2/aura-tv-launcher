package com.gathin.tvhome.glass

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.View
import com.gathin.tvhome.R
import com.gathin.tvhome.RustCore
import com.gathin.tvhome.motion.FocusMotion
import java.lang.ref.WeakReference

/** Shared optical-glass primitives: 16 KB procedural micro-grain, Fresnel rim tokens, and adaptive tint blending. */
internal object OpticalGlass {
    const val GRAIN_SIZE = 64
    val FRESNEL_STOPS = floatArrayOf(0f, 0.24f, 0.78f, 1f)

    @Volatile private var cachedGrainShader: BitmapShader? = null

    fun fresnelColors(topAlpha: Int, upperMidAlpha: Int, lowerMidAlpha: Int, bottomAlpha: Int): IntArray = intArrayOf(
        (topAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (upperMidAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (lowerMidAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF,
        (bottomAlpha.coerceIn(0, 255) shl 24) or 0xFFFFFF
    )

    /** Preserves base alpha while infusing a subtle fraction of wallpaper/app ambient color temperature. */
    fun blendAmbient(baseArgb: Int, accentArgb: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        if (t <= 0f || (accentArgb and 0xFFFFFF) == 0) return baseArgb
        return (baseArgb and 0xFF000000.toInt()) or (ColorEngine.mixRgb(baseArgb, accentArgb, t) and 0x00FFFFFF)
    }

    /** Immutable 16 KB repeating dual-polarity micro-grain shader synthesized in-place by RustCore. */
    fun grainShader(): BitmapShader {
        cachedGrainShader?.let { return it }
        synchronized(this) {
            cachedGrainShader?.let { return it }
            val bmp = Bitmap.createBitmap(GRAIN_SIZE, GRAIN_SIZE, Bitmap.Config.ARGB_8888)
            RustCore.fillMicroGrainInPlace(bmp)
            return BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).also { cachedGrainShader = it }
        }
    }
}

/**
 * Shared optical Liquid Glass surface: pre-bakes frosted wallpaper refraction, adaptive obsidian tint,
 * top sheen, and micro-grain into a compact half-res bitmap (75% less Mali-G31 fill-rate), then draws
 * a single scaled quad plus a full-resolution directional Fresnel hairline rim.
 */
internal class GlassSurface private constructor(owner: View, fullScreen: Boolean) : Drawable() {
    private val ownerRef = WeakReference(owner)
    private val res = owner.resources
    private val radius = if (fullScreen) 0f else res.getDimension(R.dimen.glass_panel_radius)
    private val strokeW = res.getDimension(R.dimen.glass_edge_width)
    private val texturePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val topSheen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val grain = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = OpticalGlass.grainShader() }
    private val cachePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
    }
    private val area = RectF()
    private val rimArea = RectF()
    private val localArea = RectF()
    private val matrix = Matrix()
    private val location = IntArray(2)
    private val baseTopColor = owner.context.getColor(R.color.glass_panel_top)
    private val baseBottomColor = owner.context.getColor(R.color.glass_panel_bottom)
    private var appliedAccent = Int.MIN_VALUE
    private var texture: Bitmap? = null
    private var shader: BitmapShader? = null
    private var cacheBitmap: Bitmap? = null
    private var cacheCanvas: Canvas? = null
    private var cacheW = 0
    private var cacheH = 0
    private var cacheDirty = true
    private var x = Int.MIN_VALUE
    private var y = 0

    init {
        owner.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { register(this@GlassSurface) }
            override fun onViewDetachedFromWindow(v: View) {
                releaseCache()
                unregister(this@GlassSurface)
            }
        })
    }

    internal fun releaseCache() {
        cacheCanvas?.setBitmap(null); cacheCanvas = null
        cacheBitmap?.takeUnless { it.isRecycled }?.recycle()
        cacheBitmap = null; cacheW = 0; cacheH = 0; cacheDirty = true
        texture = null; shader = null; texturePaint.shader = null
    }

    private fun markDirty() { cacheDirty = true; invalidateSelf() }

    override fun onBoundsChange(bounds: Rect) {
        area.set(bounds)
        val half = strokeW * 0.5f
        rimArea.set(area.left + half, area.top + half, area.right - half, area.bottom - half)
        val h = maxOf(1f, area.height())
        rebuildTintShader(h)
        topSheen.shader = LinearGradient(
            0f, 0f, 0f, maxOf(1f, h * 0.22f),
            0x1EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        if (radius > 0f) {
            edge.shader = LinearGradient(
                0f, rimArea.top, 0f, maxOf(rimArea.top + 1f, rimArea.bottom),
                OpticalGlass.fresnelColors(0x78, 0x24, 0x10, 0x28),
                OpticalGlass.FRESNEL_STOPS,
                Shader.TileMode.CLAMP
            )
        }
        x = Int.MIN_VALUE
        cacheDirty = true
    }

    private fun rebuildTintShader(h: Float) {
        val accent = ambientAccent
        appliedAccent = accent
        val topCol = OpticalGlass.blendAmbient(baseTopColor, accent, 0.08f)
        val botCol = OpticalGlass.blendAmbient(baseBottomColor, accent, 0.04f)
        tint.shader = LinearGradient(0f, 0f, 0f, maxOf(1f, h), topCol, botCol, Shader.TileMode.CLAMP)
    }

    private fun ensureFillCache(): Bitmap? {
        val w = area.width().toInt(); val h = area.height().toInt()
        if (w <= 2 || h <= 2) return null
        val current = currentBackdrop()
        if (texture !== current) {
            texture = current
            shader = current?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            texturePaint.shader = shader
            x = Int.MIN_VALUE; cacheDirty = true
        }
        if (appliedAccent != ambientAccent) { rebuildTintShader(h.toFloat()); cacheDirty = true }
        val bmp = texture
        val s = shader
        val owner = ownerRef.get()
        if (owner != null && s != null && bmp != null && !bmp.isRecycled
            && (x == Int.MIN_VALUE || (owner.translationX == 0f && owner.translationY == 0f))
        ) {
            owner.getLocationOnScreen(location)
            if (x != location[0] || y != location[1]) {
                x = location[0]; y = location[1]
                val dm = res.displayMetrics
                matrix.setScale(dm.widthPixels / bmp.width.toFloat(), dm.heightPixels / bmp.height.toFloat())
                matrix.postTranslate(-x.toFloat(), -y.toFloat())
                s.setLocalMatrix(matrix)
                cacheDirty = true
            }
        }
        val existing = cacheBitmap
        if (!cacheDirty && existing != null && !existing.isRecycled && cacheW == w && cacheH == h) return existing
        val bw = maxOf(2, w / 2); val bh = maxOf(2, h / 2)
        val out = if (existing != null && !existing.isRecycled && existing.width == bw && existing.height == bh) {
            existing.eraseColor(0); existing
        } else {
            cacheBitmap?.takeUnless { it.isRecycled }?.recycle()
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { cacheBitmap = it }
        }
        val c = (cacheCanvas ?: Canvas().also { cacheCanvas = it }).apply { setBitmap(out) }
        c.save()
        c.scale(bw.toFloat() / w.toFloat(), bh.toFloat() / h.toFloat())
        localArea.set(0f, 0f, w.toFloat(), h.toFloat())
        if (s != null && bmp != null && !bmp.isRecycled) c.drawRoundRect(localArea, radius, radius, texturePaint)
        c.drawRoundRect(localArea, radius, radius, tint)
        c.drawRoundRect(localArea, radius, radius, topSheen)
        c.drawRoundRect(localArea, radius, radius, grain)
        c.restore()
        cacheW = w; cacheH = h; cacheDirty = false
        return out
    }

    override fun draw(canvas: Canvas) {
        if (area.isEmpty) return
        ensureFillCache()?.let { canvas.drawBitmap(it, null, area, cachePaint) }
        if (radius > 0f) {
            val rimR = maxOf(0f, radius - strokeW * 0.5f)
            canvas.drawRoundRect(rimArea, rimR, rimR, edge)
        }
    }

    override fun setAlpha(alpha: Int) {
        cachePaint.alpha = alpha; edge.alpha = alpha; invalidateSelf()
    }
    override fun setColorFilter(filter: ColorFilter?) {
        cachePaint.colorFilter = filter; edge.colorFilter = filter; invalidateSelf()
    }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private var backdrop: Bitmap? = null
        @Volatile private var ambientAccent = 0
        private val surfaces = ArrayList<WeakReference<GlassSurface>>(4)
        private var backdropObserver = WeakReference<Runnable>(null)

        fun currentBackdrop(): Bitmap? = backdrop?.takeUnless { it.isRecycled }
        fun setBackdropObserver(observer: Runnable?) { backdropObserver = WeakReference(observer) }

        private fun register(surface: GlassSurface) {
            var present = false
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s.ownerRef.get() == null) it.remove()
                else if (s === surface) present = true
            }
            if (!present) surfaces.add(WeakReference(surface))
        }

        private fun unregister(surface: GlassSurface) {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s === surface || s.ownerRef.get() == null) it.remove()
            }
        }

        private fun notifySurfaces() {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                val view = s?.ownerRef?.get()
                if (s == null || view == null) it.remove()
                else { s.markDirty(); view.invalidate() }
            }
        }

        internal fun activeSurfaceCount(): Int {
            val it = surfaces.iterator()
            while (it.hasNext()) {
                val s = it.next().get()
                if (s == null || s.ownerRef.get() == null) it.remove()
            }
            return surfaces.size
        }

        fun updateBackdrop(bitmap: Bitmap?) {
            val safe = bitmap?.takeUnless { it.isRecycled }
            if (backdrop === safe) return
            backdrop = safe
            notifySurfaces()
            backdropObserver.get()?.run()
        }

        fun updateAccent(accentArgb: Int) {
            val rgb = accentArgb and 0xFFFFFF
            if (ambientAccent == rgb) return
            ambientAccent = rgb
            notifySurfaces()
        }

        fun apply(view: View, fullScreen: Boolean) {
            val surface = GlassSurface(view, fullScreen)
            view.background = surface
            register(surface)
        }

        fun detach(view: View) {
            val surface = view.background as? GlassSurface ?: return
            view.background = null
            surface.releaseCache()
            unregister(surface)
        }
    }
}

/** Shared glass surface, dim standard, and focus policy for native AlertDialogs. */
class GlassDialogBuilder(context: Context) : AlertDialog.Builder(context) {
    override fun create(): AlertDialog = super.create().apply {
        setOnShowListener {
            window?.let { w ->
                w.setDimAmount(GlassOverlays.DIM_LIGHT)
                GlassSurface.apply(w.decorView, false)
                FocusMotion.install(w.decorView)
                (w.decorView as? android.view.ViewGroup)?.let(GlassOverlays::pushHost)
            }
        }
        setOnDismissListener {
            (window?.decorView as? android.view.ViewGroup)?.let(GlassOverlays::popHost)
            com.gathin.tvhome.AppAdapter.recordModalDismiss()
        }
    }
}

/** Resolves the shared UI typeface for code-created views, including locale-specific font fallback. */
object UiFont {
    fun get(context: Context): Typeface {
        val res = context.resources
        val value = TypedValue().also { res.getValue(R.string.font_ui, it, true) }
        val name = value.string.toString()
        return if (name.startsWith("res/")) res.getFont(value.resourceId) else Typeface.create(name, Typeface.NORMAL)
    }
}
