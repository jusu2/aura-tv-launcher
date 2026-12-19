package com.gathin.tvhome

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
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
import kotlin.math.abs

/**
 * Cached wallpaper frost, liquid specular top rim follower, subtle focus ambient pool, and
 * morphing page indicator pills behind the dock; tile transforms never resize the slab.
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
    private val rowsBelowDock: Int = 0
) : RecyclerView.ItemDecoration() {

    private val bandAll = singleRow && bandAll
    private val namesRoom = if (names) 22 * density else 0f
    private val pagedDock = !singleRow && rowsBelowDock == 0

    private var host: RecyclerView? = null
    private var expansion = 0f
    private var lightX = Float.NaN
    private var focusedPosition = -1
    private var currentPage = 0
    private var totalPages = 1
    private var pagePos = 0f

    private fun spring(name: String, get: () -> Float, set: (Float) -> Unit) =
        SpringAnimation(this, object : FloatPropertyCompat<DockDecoration>(name) {
            override fun getValue(d: DockDecoration) = get()
            override fun setValue(d: DockDecoration, v: Float) { set(v); host?.invalidate() }
        })

    private val stretch = spring("dockStretch", { expansion }) { expansion = it }.also(Motion::configureDockStretch)
    private val lightSpring = spring("dockLightX", { if (lightX.isNaN()) 0f else lightX }) { lightX = it }.also(Motion::configureDockLight)
    private val pageSpring = spring("dockPagePos", { pagePos }) { pagePos = it }.also(Motion::configureDockPage)

    private val bandGradient = LinearGradient(
        0f, 0f, 0f, 1f,
        if (lightGlass) 0x70FFFFFF else if (translucent) 0x8C121014.toInt() else 0xFF141416.toInt(),
        if (lightGlass) 0x281D2430 else if (translucent) 0xA0101216.toInt() else 0xFF101216.toInt(),
        Shader.TileMode.CLAMP
    )
    private val edgeGradient = LinearGradient(0f, 0f, 0f, 1f, 0x88FFFFFF.toInt(), 0x18FFFFFF, Shader.TileMode.CLAMP)
    private val rimLightGradient = LinearGradient(
        -1f, 0f, 1f, 0f, intArrayOf(0x00FFFFFF, 0xD9FFFFFF.toInt(), 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
    )

    private val band = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = bandGradient }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density; shader = edgeGradient }
    private val rimLight = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * density; shader = rimLightGradient }
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val frost = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val poolPrevPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val poolCurrPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val pageDotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rimLightMatrix = Matrix()
    private val poolMatrix = Matrix()
    private val shaderMatrix = Matrix()
    private val backdropMatrix = Matrix()
    private val rect = RectF()
    private val dotRect = RectF()
    private val gridLocation = IntArray(2)
    private val rootLocation = IntArray(2)

    private var poolPrevShader: RadialGradient? = null
    private var poolCurrShader: RadialGradient? = null
    private var targetPoolRgb = -1
    private var poolMix = 1f
    private val poolAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Motion.DOCK_POOL_COLOR_MS.toLong(); interpolator = Motion.DECEL_SOFT
        addUpdateListener { poolMix = it.animatedFraction; host?.invalidate() }
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                poolMix = 1f; poolPrevShader = null; poolPrevPaint.shader = null; host?.invalidate()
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
    private var observedParent: View? = null
    private val backdropLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> backdropDirty = true }
    private var shaderTop = Float.NaN
    private var shaderBottom = Float.NaN

    init { setOpacity(opacity) }

    fun attach(view: RecyclerView?) { host = view }

    fun setOpacity(opacity: Int) {
        val alpha = Math.round(opacity.coerceIn(0, 100) * 2.55f)
        if (band.alpha == alpha && backing.color == ((alpha shl 24) or 0x1B2028)) return
        band.alpha = alpha; frost.alpha = alpha; edge.alpha = alpha
        backing.color = (alpha shl 24) or 0x1B2028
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
            lightSpring.cancel(); lightX = centerX; lightSpring.spring.finalPosition = centerX
        } else if (abs(centerX - lightX) > 0.5f || lightSpring.isRunning) {
            lightSpring.animateToFinalPosition(centerX)
        }
        val nextRgb = if (accentArgb == 0) 0xE8F0FF else ColorEngine.liftTowardsWhite(accentArgb, 0.25f) and 0xFFFFFF
        if (nextRgb != targetPoolRgb || poolCurrShader == null) {
            targetPoolRgb = nextRgb
            if (poolAnimator.isRunning) poolAnimator.cancel()
            val nextShader = RadialGradient(
                0f, 0f, 1f, intArrayOf((0x4A shl 24) or nextRgb, (0x1A shl 24) or nextRgb, nextRgb),
                floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP
            )
            if (animate && poolCurrShader != null) {
                poolPrevShader = poolCurrShader; poolPrevPaint.shader = poolPrevShader
                poolCurrShader = nextShader; poolCurrPaint.shader = nextShader
                poolMix = 0f; poolAnimator.start()
            } else {
                poolPrevShader = null; poolPrevPaint.shader = null
                poolCurrShader = nextShader; poolCurrPaint.shader = nextShader
                poolMix = 1f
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
            pageSpring.cancel(); pagePos = p.toFloat(); pageSpring.spring.finalPosition = p.toFloat(); host?.invalidate()
        } else pageSpring.animateToFinalPosition(p.toFloat())
    }

    private fun settleLightAndPool() {
        lightSpring.cancel()
        if (poolAnimator.isRunning) poolAnimator.cancel()
        poolPrevShader = null; poolPrevPaint.shader = null; poolMix = 1f
    }

    fun settle() {
        stretch.cancel(); pageSpring.cancel(); settleLightAndPool()
        expansion = if (focusedPosition >= 0) 1f else 0f; pagePos = currentPage.toFloat()
        host?.invalidate()
    }

    fun setBackdrop(bitmap: Bitmap?) {
        backdropShader = if (lightGlass && bitmap != null) BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) else null
        backdropWidth = bitmap?.width ?: 0; backdropHeight = bitmap?.height ?: 0
        frost.shader = backdropShader; backdropX = Int.MIN_VALUE; backdropDirty = true
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val pos = parent.getChildAdapterPosition(view)
        if (pos >= 0 && (singleRow || pagedDock || pos < dockSize)) {
            outRect.top = (6 * density).toInt()
            outRect.bottom = ((if (rowsBelowDock == 0) 56 else 12) * density).toInt()
        }
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val drawBand = bandVisible && band.alpha > 0
        val drawDots = pagedDock && totalPages > 1
        if (!drawBand && !drawDots) return
        val cardWidth = computeDockRect(parent)
        if (cardWidth <= 0) return

        val pad = 14 * density; val sidePad = 22 * density
        val side = minOf(sidePad, minOf(rect.left, parent.width - rect.right) - density).coerceAtLeast(0f)
        var radius = AppAdapter.cornerRadius(cardWidth, density)
        if (evenPadding) {
            val inner = parent.width - parent.paddingLeft - parent.paddingRight
            val room = (if (singleRow) rect.top else minOf(rect.top, minOf(rect.left, parent.width - rect.right))) - density
            val even = evenPaddingPx(inner, dockSize, cardWidth, room)
            rect.inset(-even, -even); radius = radiusPx(radius, even)
        } else {
            rect.inset(if (singleRow) -sidePad else -side, -pad); radius = 26 * density
        }
        if (singleRow) { rect.left = maxOf(rect.left, density); rect.right = minOf(rect.right, parent.width - density) }
        val breathe = 1.5f * density * expansion.coerceIn(0f, 1.12f)
        rect.inset(-breathe, 0f)
        rect.left = maxOf(density, rect.left); rect.right = minOf(parent.width - density, rect.right)
        rect.bottom += namesRoom

        if (drawBand) {
            if (rect.top != shaderTop || rect.bottom != shaderBottom) {
                shaderMatrix.setScale(1f, rect.height()); shaderMatrix.postTranslate(0f, rect.top)
                bandGradient.setLocalMatrix(shaderMatrix); edgeGradient.setLocalMatrix(shaderMatrix)
                shaderTop = rect.top; shaderBottom = rect.bottom
            }
            if (backdropShader != null) drawFrostedBackdrop(c, parent, radius)
            else if (lightGlass) c.drawRoundRect(rect, radius, radius, backing)
            c.drawRoundRect(rect, radius, radius, band)

            val lightFactor = expansion.coerceIn(0f, 1f)
            if (!lightX.isNaN() && lightFactor > 0.01f) {
                val cx = clampLightX(lightX, rect.left, rect.right, radius * 0.6f)
                drawAmbientPool(c, cardWidth, radius, cx, lightFactor)
                c.drawRoundRect(rect, radius, radius, edge)
                drawSpecularRim(c, cardWidth, radius, cx, lightFactor)
            } else c.drawRoundRect(rect, radius, radius, edge)
        }
        if (drawDots) drawPageDots(c, parent)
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

    private fun drawFrostedBackdrop(c: Canvas, parent: RecyclerView, radius: Float) {
        if (observedParent !== parent) {
            observedParent?.removeOnLayoutChangeListener(backdropLayout)
            observedParent = parent; parent.addOnLayoutChangeListener(backdropLayout); backdropDirty = true
        }
        if (backdropDirty) {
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
                }
                backdropDirty = false
            }
        }
        c.drawRoundRect(rect, radius, radius, frost)
    }

    private fun drawAmbientPool(c: Canvas, cardWidth: Int, radius: Float, cx: Float, lightFactor: Float) {
        if (poolCurrShader == null && poolPrevShader == null) return
        val poolCy = rect.bottom - maxOf(4f * density, namesRoom * 0.45f)
        val poolRx = maxOf(cardWidth * 0.62f, 88f * density)
        val poolRy = maxOf(rect.height() * 0.56f, 54f * density)
        poolMatrix.setScale(poolRx, poolRy); poolMatrix.postTranslate(cx, poolCy)
        val baseAlpha = Math.round(band.alpha * lightFactor)
        c.save()
        c.clipRect(maxOf(rect.left, cx - poolRx), maxOf(rect.top, poolCy - poolRy), minOf(rect.right, cx + poolRx), rect.bottom)
        poolPrevShader?.takeIf { poolMix < 1f }?.let {
            it.setLocalMatrix(poolMatrix); poolPrevPaint.alpha = Math.round(baseAlpha * (1f - poolMix))
            c.drawRoundRect(rect, radius, radius, poolPrevPaint)
        }
        poolCurrShader?.let {
            it.setLocalMatrix(poolMatrix); poolCurrPaint.alpha = Math.round(baseAlpha * poolMix)
            c.drawRoundRect(rect, radius, radius, poolCurrPaint)
        }
        c.restore()
    }

    private fun drawSpecularRim(c: Canvas, cardWidth: Int, radius: Float, cx: Float, lightFactor: Float) {
        val rx = maxOf(cardWidth * 0.65f, 80f * density)
        rimLightMatrix.setScale(rx, 1f); rimLightMatrix.postTranslate(cx, 0f)
        rimLightGradient.setLocalMatrix(rimLightMatrix); rimLight.alpha = Math.round(band.alpha * lightFactor)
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
            pageDotPaint.color = ColorEngine.lerpArgb(0x4DFFFFFF, 0xEBFFFFFF.toInt(), prox)
            dotRect.set(x, cy - dotR, x + w, cy + dotR)
            c.drawRoundRect(dotRect, dotR, dotR, pageDotPaint)
            x += w + gap
        }
    }

    companion object {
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
