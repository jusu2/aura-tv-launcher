package com.gathin.tvhome.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.R
import com.gathin.tvhome.motion.Motion
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pre-baked frosted wallpaper dock slab, liquid specular top rim follower, single-quad ambient
 * focus pool, and morphing page indicator pills; eliminates per-frame full-dock shader passes.
 */
open class DockDecoration constructor(
    private val dockSize: Int,
    private val density: Float,
    translucent: Boolean,
    names: Boolean,
    opacity: Int,
    private val lightGlass: Boolean,
    private val evenPadding: Boolean,
    private val bandVisible: Boolean,
    private val singleRow: Boolean,
    bandAll: Boolean,
    private val rowsBelowDock: Int = 0,
    private var cardCornerRadiusDp: Int = 22
) : RecyclerView.ItemDecoration() {

    private val bandAll = singleRow && bandAll
    private val namesRoom = if (names) 22 * density else 0f
    private val pagedDock = !singleRow && rowsBelowDock == 0

    private var host: RecyclerView? = null
    internal var expansion = 0f
    internal var lightX = Float.NaN
    private var focusedPosition = -1
    private var currentPage = 0
    private var totalPages = 1
    internal var pagePos = 0f
    private var dotIdleColor = 0x4DFFFFFF
    private var dotActiveColor = 0xEBFFFFFF.toInt()

    fun setDarkPageDots(dark: Boolean, inkArgb: Int) {
        val nextIdle = if (dark) ColorEngine.withAlpha(inkArgb, 0x48) else 0x4DFFFFFF
        val nextActive = if (dark) ColorEngine.withAlpha(inkArgb, 0xDC) else 0xEBFFFFFF.toInt()
        if (dotIdleColor != nextIdle || dotActiveColor != nextActive) {
            dotIdleColor = nextIdle; dotActiveColor = nextActive; host?.invalidate()
        }
    }

    internal fun invalidateHost() { host?.invalidate() }

    private val stretch = SpringAnimation(this, STRETCH_PROP).also(Motion::configureDockStretch)
    private var lightSpring: SpringAnimation? = null
    private var pageSpring: SpringAnimation? = null

    private fun requireLightSpring(): SpringAnimation =
        lightSpring ?: SpringAnimation(this, LIGHT_PROP).also { Motion.configureDockLight(it); lightSpring = it }

    private fun requirePageSpring(): SpringAnimation =
        pageSpring ?: SpringAnimation(this, PAGE_PROP).also { Motion.configureDockPage(it); pageSpring = it }

    private val bandGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        if (lightGlass) 0xA8111620.toInt() else if (translucent) 0x94121620.toInt() else 0xF210141C.toInt(),
        if (lightGlass) 0xC6080B12.toInt() else if (translucent) 0xB4090C13.toInt() else 0xFA090C12.toInt(),
        Shader.TileMode.CLAMP
    )
    private val topSheenGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(if (lightGlass) 0x1CFFFFFF else 0x14FFFFFF, 0x00FFFFFF),
        floatArrayOf(0f, 0.28f),
        Shader.TileMode.CLAMP
    )
    private val edgeGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        OpticalGlass.fresnelColors(0x74, 0x1E, 0x0E, 0x22),
        OpticalGlass.FRESNEL_STOPS,
        Shader.TileMode.CLAMP
    )
    private val rimLightGradient = LinearGradient(
        -1f, 0f, 1f, 0f, intArrayOf(0x00FFFFFF, 0xF0FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
    )

    private val band = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = bandGradient }
    private val topSheen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { shader = topSheenGradient }
    private val grain = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = OpticalGlass.grainShader() }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density; shader = edgeGradient }
    private val rimLight = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.8f * density; shader = rimLightGradient }
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val frost = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val slabPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val poolPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val pageDotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rimLightMatrix = Matrix()
    private val shaderMatrix = Matrix()
    private val edgeMatrix = Matrix()
    private val backdropMatrix = Matrix()
    private val rect = RectF()
    private val edgeRect = RectF()
    private val baseRect = RectF()
    private val slabLocal = RectF()
    private val poolDst = RectF()
    private val dotRect = RectF()
    private val gridLocation = IntArray(2)
    private val rootLocation = IntArray(2)

    private var startPoolRgb = -1
    private var currentPoolRgb = -1
    private var targetPoolRgb = -1
    private var lastFilterRgb = -1
    private val poolAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.duration(false, Motion.DOCK_POOL_COLOR_MS).toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener {
            if (startPoolRgb >= 0 && targetPoolRgb >= 0) {
                currentPoolRgb = ColorEngine.lerpArgb(0xFF000000.toInt() or startPoolRgb, 0xFF000000.toInt() or targetPoolRgb, it.animatedFraction) and 0xFFFFFF
                host?.invalidate()
            }
        }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                if (targetPoolRgb >= 0) { currentPoolRgb = targetPoolRgb; host?.invalidate() }
            }
        })
    }

    private var backdropShader: BitmapShader? = null
    private var backdropWidth = 0
    private var backdropHeight = 0
    private var backdropX = Int.MIN_VALUE
    private var backdropY = 0
    private var viewportWidth = 0
    private var viewportHeight = 0
    private var backdropDirty = true
    private var backdropGeneration = 0
    private var observedParent: View? = null
    private val backdropLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> backdropDirty = true }

    private var slabCache: Bitmap? = null
    private var slabW = 0
    private var slabH = 0
    private var slabRadius = -1f
    private var slabOpacityAlpha = 255
    private var slabBackdropGen = -1
    private var slabBaseLeft = Int.MIN_VALUE
    private var slabBaseTop = Int.MIN_VALUE
    private var poolBlob: Bitmap? = null

    init {
        backing.color = 0xFF12151C.toInt()
        setOpacity(opacity)
    }

    fun attach(view: RecyclerView?) { host = view }

    fun setOpacity(opacity: Int) {
        val alpha = Math.round(opacity.coerceIn(0, 100) * 2.55f)
        if (slabOpacityAlpha == alpha) return
        slabOpacityAlpha = alpha
        slabPaint.alpha = alpha
        edge.alpha = alpha
        host?.invalidate()
    }

    fun setCardCornerRadius(radiusDp: Int) {
        val next = radiusDp.coerceAtLeast(0)
        if (cardCornerRadiusDp == next) return
        cardCornerRadiusDp = next
        slabRadius = -1f
        host?.invalidate()
    }

    fun focus(position: Int, focused: Boolean, animate: Boolean) {
        val next = if (focused) position else -1
        if (focusedPosition == next) return
        val within = focusedPosition >= 0 && next >= 0
        focusedPosition = next
        val target = if (focused) 1f else 0f
        if (!animate) {
            stretch.cancel(); expansion = target; stretch.spring.finalPosition = target
            if (!focused) settleLightAndPool()
            host?.invalidate()
        } else {
            if (within && !stretch.isRunning) stretch.setStartVelocity(2f)
            stretch.animateToFinalPosition(target)
        }
    }

    fun setFocusTarget(centerX: Float, accentArgb: Int, animate: Boolean) {
        if (lightX.isNaN() || !animate) {
            lightSpring?.cancel(); lightX = centerX; lightSpring?.spring?.finalPosition = centerX
        } else if (abs(centerX - lightX) > 0.5f || lightSpring?.isRunning == true) {
            requireLightSpring().animateToFinalPosition(centerX)
        }
        val nextRgb = if (accentArgb == 0) 0xE8F0FF else ColorEngine.liftTowardsWhite(accentArgb, 0.25f) and 0xFFFFFF
        if (nextRgb != targetPoolRgb || currentPoolRgb < 0) {
            if (poolAnimator.isRunning) poolAnimator.cancel()
            targetPoolRgb = nextRgb
            if (animate && currentPoolRgb >= 0) {
                startPoolRgb = currentPoolRgb
                poolAnimator.duration = Motion.duration(false, Motion.DOCK_POOL_COLOR_MS).toLong()
                poolAnimator.start()
            } else {
                startPoolRgb = nextRgb; currentPoolRgb = nextRgb
            }
        }
        host?.invalidate()
    }

    fun setPageState(page: Int, total: Int, animate: Boolean) {
        val t = maxOf(1, total); val p = page.coerceIn(0, t - 1)
        if (totalPages == t && currentPage == p) return
        val countChanged = totalPages != t
        totalPages = t; currentPage = p
        if (!animate || countChanged) {
            pageSpring?.cancel(); pagePos = p.toFloat(); pageSpring?.spring?.finalPosition = p.toFloat(); host?.invalidate()
        } else requirePageSpring().animateToFinalPosition(p.toFloat())
    }

    private fun settleLightAndPool() {
        lightSpring?.cancel()
        if (poolAnimator.isRunning) poolAnimator.cancel()
        if (targetPoolRgb >= 0) currentPoolRgb = targetPoolRgb
    }

    fun settle() {
        stretch.cancel(); pageSpring?.cancel(); settleLightAndPool()
        expansion = if (focusedPosition >= 0) 1f else 0f; pagePos = currentPage.toFloat()
        host?.invalidate()
    }

    fun setBackdrop(bitmap: Bitmap?) {
        backdropShader = if (lightGlass && bitmap != null) BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) else null
        backdropWidth = bitmap?.width ?: 0; backdropHeight = bitmap?.height ?: 0
        frost.shader = backdropShader; backdropX = Int.MIN_VALUE; backdropDirty = true
        backdropGeneration++
    }

    fun releaseGpuCaches() {
        slabCache?.takeUnless { it.isRecycled }?.recycle()
        slabCache = null; slabW = 0; slabH = 0; slabBackdropGen = -1
        poolBlob?.takeUnless { it.isRecycled }?.recycle()
        poolBlob = null
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val pos = parent.getChildAdapterPosition(view)
        if (pos >= 0 && (singleRow || pagedDock || pos < dockSize)) {
            outRect.top = (6 * density).toInt()
            outRect.bottom = ((if (rowsBelowDock == 0) 56 else 12) * density).toInt()
        }
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val drawBand = bandVisible && slabOpacityAlpha > 0
        val drawDots = pagedDock && totalPages > 1
        if (!drawBand && !drawDots) return
        val cardWidth = computeDockRect(parent)
        if (cardWidth <= 0) return

        val pad = 14 * density; val sidePad = 22 * density
        val side = minOf(sidePad, minOf(rect.left, parent.width - rect.right) - density).coerceAtLeast(0f)
        var radius = AppAdapter.cornerRadius(cardWidth, density, cardCornerRadiusDp)
        if (evenPadding) {
            val inner = parent.width - parent.paddingLeft - parent.paddingRight
            val room = (if (singleRow) rect.top else minOf(rect.top, minOf(rect.left, parent.width - rect.right))) - density
            val even = evenPaddingPx(inner, dockSize, cardWidth, room)
            rect.inset(-even, -even); radius = radiusPx(radius, even)
        } else {
            rect.inset(if (singleRow) -sidePad else -side, -pad); radius = radiusPx(radius, pad)
        }
        if (singleRow) { rect.left = maxOf(rect.left, density); rect.right = minOf(rect.right, parent.width - density) }
        rect.bottom += namesRoom
        baseRect.set(maxOf(density, rect.left), rect.top, minOf(parent.width - density, rect.right), rect.bottom)

        val breathe = 1.5f * density * expansion.coerceIn(0f, 1.12f)
        rect.inset(-breathe, 0f)
        rect.left = maxOf(density, rect.left); rect.right = minOf(parent.width - density, rect.right)

        if (drawBand) {
            val slab = ensureSlabCache(parent, radius)
            if (slab != null) c.drawBitmap(slab, null, rect, slabPaint)
            val halfStroke = edge.strokeWidth * 0.5f
            edgeRect.set(rect.left + halfStroke, rect.top + halfStroke, rect.right - halfStroke, rect.bottom - halfStroke)
            edgeMatrix.setScale(1f, maxOf(1f, edgeRect.height()))
            edgeMatrix.postTranslate(0f, edgeRect.top)
            edgeGradient.setLocalMatrix(edgeMatrix)
            val rimR = maxOf(0f, radius - halfStroke)
            c.drawRoundRect(edgeRect, rimR, rimR, edge)

            val lightFactor = expansion.coerceIn(0f, 1f)
            if (!lightX.isNaN() && lightFactor > 0.01f) {
                val cx = clampLightX(lightX, rect.left, rect.right, radius * 0.6f)
                drawAmbientPool(c, cardWidth, radius, cx, lightFactor)
                drawSpecularRim(c, cardWidth, radius, cx, lightFactor)
            }
        }
        if (drawDots) drawPageDots(c, parent)
    }

    private fun ensureSlabCache(parent: RecyclerView, radius: Float): Bitmap? {
        if (backdropShader != null) syncBackdropMatrix(parent)
        val w = baseRect.width().roundToInt()
        val h = baseRect.height().roundToInt()
        if (w <= 2 || h <= 2) return null
        val bl = baseRect.left.roundToInt(); val bt = baseRect.top.roundToInt()
        val existing = slabCache
        if (existing != null && !existing.isRecycled && slabW == w && slabH == h && abs(slabRadius - radius) < 0.25f
            && slabBackdropGen == backdropGeneration
            && (backdropShader == null || (slabBaseLeft == bl && slabBaseTop == bt))
        ) {
            return existing
        }
        val bw = maxOf(2, w / 2); val bh = maxOf(2, h / 2)
        val bmp = if (existing != null && !existing.isRecycled && existing.width == bw && existing.height == bh) {
            existing.eraseColor(0); existing
        } else {
            slabCache?.takeUnless { it.isRecycled }?.recycle()
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { slabCache = it }
        }
        val canvas = Canvas(bmp)
        canvas.scale(bw.toFloat() / w.toFloat(), bh.toFloat() / h.toFloat())
        slabLocal.set(0f, 0f, w.toFloat(), h.toFloat())
        shaderMatrix.setScale(1f, slabLocal.height())
        bandGradient.setLocalMatrix(shaderMatrix)
        topSheenGradient.setLocalMatrix(shaderMatrix)

        if (backdropShader != null) {
            canvas.save()
            canvas.translate(-baseRect.left, -baseRect.top)
            canvas.drawRoundRect(baseRect, radius, radius, frost)
            canvas.restore()
        } else if (lightGlass) {
            canvas.drawRoundRect(slabLocal, radius, radius, backing)
        }
        canvas.drawRoundRect(slabLocal, radius, radius, band)
        canvas.drawRoundRect(slabLocal, radius, radius, topSheen)
        canvas.drawRoundRect(slabLocal, radius, radius, grain)

        slabW = w; slabH = h; slabRadius = radius
        slabBackdropGen = backdropGeneration
        slabBaseLeft = bl; slabBaseTop = bt
        return bmp
    }

    private fun ensurePoolBlob(): Bitmap {
        poolBlob?.takeUnless { it.isRecycled }?.let { return it }
        val w = 128; val h = 64
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val m = Matrix().apply { setScale(w * 0.5f, h * 0.5f); postTranslate(w * 0.5f, h * 0.5f) }
        val shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0x4AFFFFFF, 0x1AFFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP
        ).apply { setLocalMatrix(m) }
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { this.shader = shader }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        return bmp.also { poolBlob = it }
    }

    private fun computeDockRect(parent: RecyclerView): Int {
        if (pagedDock) {
            for (i in 0 until parent.childCount) {
                val vh = parent.getChildViewHolder(parent.getChildAt(i)) as? AppAdapter.Holder ?: continue
                val card = vh.card
                if (card.width > 0 && card.height > 0) {
                    val inner = parent.width - parent.paddingLeft - parent.paddingRight
                    val leftInset = (inner / dockSize.toFloat() - card.width) * 0.5f
                    val top = parent.paddingTop + (6 * density).toInt() + card.top.toFloat()
                    rect.set(parent.paddingLeft + leftInset, top, parent.width - parent.paddingRight - leftInset, top + card.height)
                    return card.width
                }
            }
            return 0
        }
        var cardWidth = 0; var any = false
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val pos = parent.getChildAdapterPosition(child)
            if (pos < 0 || (!bandAll && pos >= dockSize)) continue
            val card = (parent.getChildViewHolder(child) as? AppAdapter.Holder)?.card ?: child.findViewById(R.id.card) ?: continue
            val l = (child.left + card.left).toFloat()
            val t = child.top + card.top + child.translationY
            cardWidth = card.width
            if (!any) { rect.set(l, t, l + card.width, t + card.height); any = true }
            else rect.union(l, t, l + card.width, t + card.height)
        }
        return if (any) cardWidth else 0
    }

    private fun syncBackdropMatrix(parent: RecyclerView) {
        if (observedParent !== parent) {
            observedParent?.removeOnLayoutChangeListener(backdropLayout)
            observedParent = parent; parent.addOnLayoutChangeListener(backdropLayout); backdropDirty = true
        }
        if (!backdropDirty) return
        parent.getLocationInWindow(gridLocation)
        val window = parent.rootView.also { it.getLocationInWindow(rootLocation) }
        val x = rootLocation[0] - gridLocation[0]; val y = rootLocation[1] - gridLocation[1]
        val w = window.width; val h = window.height
        if (w > 0 && h > 0) {
            if (x != backdropX || y != backdropY || w != viewportWidth || h != viewportHeight) {
                backdropX = x; backdropY = y; viewportWidth = w; viewportHeight = h
                backdropMatrix.setScale(w / backdropWidth.toFloat(), h / backdropHeight.toFloat())
                backdropMatrix.postTranslate(x.toFloat(), y.toFloat())
                backdropShader?.setLocalMatrix(backdropMatrix)
                backdropGeneration++
            }
            backdropDirty = false
        }
    }

    private fun drawAmbientPool(c: Canvas, cardWidth: Int, radius: Float, cx: Float, lightFactor: Float) {
        if (currentPoolRgb < 0) return
        val poolCy = rect.bottom - maxOf(4f * density, namesRoom * 0.45f)
        val poolRx = maxOf(cardWidth * 0.62f, 88f * density)
        val poolRy = maxOf(rect.height() * 0.56f, 54f * density)
        val alpha = Math.round(slabOpacityAlpha * lightFactor)
        if (alpha <= 0) return
        val filterKey = if (poolAnimator.isRunning) (currentPoolRgb and 0xF8F8F8) else currentPoolRgb
        if (lastFilterRgb != filterKey) {
            lastFilterRgb = filterKey
            poolPaint.colorFilter = LightingColorFilter(0xFF000000.toInt() or filterKey, 0)
        }
        poolPaint.alpha = alpha
        val blob = ensurePoolBlob()
        poolDst.set(cx - poolRx, poolCy - poolRy, cx + poolRx, poolCy + poolRy)
        c.save()
        c.clipRect(
            maxOf(rect.left + radius * 0.25f, poolDst.left),
            maxOf(rect.top, poolDst.top),
            minOf(rect.right - radius * 0.25f, poolDst.right),
            rect.bottom
        )
        c.drawBitmap(blob, null, poolDst, poolPaint)
        c.restore()
    }

    private fun drawSpecularRim(c: Canvas, cardWidth: Int, radius: Float, cx: Float, lightFactor: Float) {
        val rx = maxOf(cardWidth * 0.65f, 80f * density)
        rimLightMatrix.setScale(rx, 1f); rimLightMatrix.postTranslate(cx, 0f)
        rimLightGradient.setLocalMatrix(rimLightMatrix); rimLight.alpha = Math.round(slabOpacityAlpha * lightFactor)
        c.save()
        c.clipRect(maxOf(rect.left - density, cx - rx), rect.top - 2f * density, minOf(rect.right + density, cx + rx), rect.top + radius + 2f * density)
        c.drawRoundRect(rect, radius, radius, rimLight)
        c.restore()
    }

    private fun drawPageDots(c: Canvas, parent: RecyclerView) {
        val visible = minOf(totalPages, 9)
        val startPage = if (totalPages <= visible) 0 else (currentPage - visible / 2).coerceIn(0, totalPages - visible)
        val inactiveW = 5f * density; val activeW = 18f * density; val dotH = 3.5f * density; val dotR = dotH * 0.5f; val gap = 6f * density
        val cy = minOf(rect.bottom + 12f * density, parent.height - 6f * density)
        var totalW = (visible - 1) * gap
        for (k in 0 until visible) totalW += inactiveW + (activeW - inactiveW) * maxOf(0f, 1f - abs(pagePos - (startPage + k)))
        var x = (rect.left + rect.right - totalW) * 0.5f
        for (k in 0 until visible) {
            val prox = maxOf(0f, 1f - abs(pagePos - (startPage + k)))
            val w = inactiveW + (activeW - inactiveW) * prox
            pageDotPaint.color = ColorEngine.lerpArgb(dotIdleColor, dotActiveColor, prox)
            dotRect.set(x, cy - dotR, x + w, cy + dotR)
            c.drawRoundRect(dotRect, dotR, dotR, pageDotPaint)
            x += w + gap
        }
    }

    companion object {
        private val STRETCH_PROP = object : FloatPropertyCompat<DockDecoration>("dockStretch") {
            override fun getValue(d: DockDecoration) = d.expansion
            override fun setValue(d: DockDecoration, v: Float) { d.expansion = v; d.invalidateHost() }
        }
        private val LIGHT_PROP = object : FloatPropertyCompat<DockDecoration>("dockLightX") {
            override fun getValue(d: DockDecoration) = if (d.lightX.isNaN()) 0f else d.lightX
            override fun setValue(d: DockDecoration, v: Float) { d.lightX = v; d.invalidateHost() }
        }
        private val PAGE_PROP = object : FloatPropertyCompat<DockDecoration>("dockPagePos") {
            override fun getValue(d: DockDecoration) = d.pagePos
            override fun setValue(d: DockDecoration, v: Float) { d.pagePos = v; d.invalidateHost() }
        }

        fun radiusPx(tileRadiusPx: Float, paddingPx: Float): Float = tileRadiusPx + paddingPx
        fun pageCount(appCount: Int, columns: Int): Int = if (columns <= 0 || appCount <= 0) 1 else (appCount + columns - 1) / columns
        fun pageIndex(position: Int, columns: Int, totalPages: Int): Int =
            if (position < 0 || columns <= 0) 0 else (position / columns).coerceIn(0, maxOf(1, totalPages) - 1)
        fun clampLightX(x: Float, left: Float, right: Float, insetPx: Float): Float {
            val lo = left + insetPx; val hi = right - insetPx
            return if (lo > hi) (left + right) * 0.5f else x.coerceIn(lo, hi)
        }
        fun evenPaddingPx(innerWidthPx: Int, columns: Int, tileWidthPx: Int, roomPx: Float): Float =
            (if (columns > 0) innerWidthPx / columns.toFloat() - tileWidthPx else 0f).coerceIn(0f, maxOf(0f, roomPx))
    }
}
