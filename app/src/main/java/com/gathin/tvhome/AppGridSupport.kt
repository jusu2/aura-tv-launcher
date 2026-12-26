package com.gathin.tvhome

import com.gathin.tvhome.motion.Motion
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/** Physical left/right boundaries for a grid whose first column follows its reading direction. */
object GridNavigation {
    fun atHorizontalEdge(position: Int, count: Int, columns: Int, rtl: Boolean, left: Boolean): Boolean =
        if (left != rtl) position % columns == 0 else position % columns == columns - 1 || position == count - 1
}

/** Stable collision-free IDs for tile keys during one adapter lifetime. */
class StableTileIds {
    private val ids = HashMap<String, Long>()
    private var next = 1L
    fun id(key: String): Long = ids.getOrPut(key) { next++ }
}

/** Tracks UI interest in one tile's background artwork load (UI-thread mutated). */
class ArtworkLoadState(private var ready: Boolean) {
    @Volatile private var interested = 0
    private var loading = false

    fun acquire() { interested++ }
    fun release() { if (interested > 0) interested-- }
    fun wanted(): Boolean = interested > 0
    fun ready(): Boolean = ready
    fun begin(): Boolean = if (!wanted() || loading || ready) false else { loading = true; true }
    fun skipped(): Boolean { loading = false; return wanted() && !ready }
    fun completed() { loading = false; ready = true }
}

/** Grid viewport scroll deltas and paged bottom-dock row alpha/depth-scale curves. */
object GridViewport {
    fun verticalDelta(top: Int, bottom: Int, height: Int, bottomPadding: Int): Int = when {
        top < 0 -> top
        bottom <= height -> 0
        else -> minOf(top, bottom - (height - bottomPadding))
    }

    fun horizontalDelta(left: Int, right: Int, width: Int, leftPadding: Int, rightPadding: Int): Int = when {
        left < leftPadding -> left - leftPadding
        right > width - rightPadding -> right - (width - rightPadding)
        else -> 0
    }

    fun pagedRowAlpha(childTop: Int, dockTop: Int, fadeRangePx: Float): Float {
        val dist = abs(childTop - dockTop).toFloat()
        if (fadeRangePx <= 0f || dist <= 2f) return 1f
        if (dist >= fadeRangePx) return 0f
        val t = 1f - dist / fadeRangePx
        return t * t
    }

    fun pagedRowScale(childTop: Int, dockTop: Int, fadeRangePx: Float): Float {
        val dist = abs(childTop - dockTop).toFloat()
        if (fadeRangePx <= 0f || dist <= 2f) return 1f
        if (dist >= fadeRangePx) return 0.91f
        return 0.91f + 0.09f * (1f - dist / fadeRangePx)
    }
}

/** UI-thread ownership of catalogue loads and their pending entrance animation. */
class TileLoads {
    class Presentation(val focus: Boolean, val entrance: Boolean)

    private var generation = 0
    private var pending = false
    private var focus = false
    private var entrance = false

    fun start(focus: Boolean, entrance: Boolean): Int {
        pending = true
        this.focus = this.focus || focus
        this.entrance = this.entrance || (focus && entrance)
        return ++generation
    }

    fun finish(request: Int): Presentation? {
        if (!pending || request != generation) return null
        return Presentation(focus, entrance).also { cancel() }
    }

    fun cancel(): Boolean {
        val was = pending
        generation++; pending = false; focus = false; entrance = false
        return was
    }
}

/** Pure dock-slot packing and focus-redirection math. */
object DockSlots {
    fun empty(docked: Int, dockSize: Int, tiles: Int, fill: Boolean): Int =
        if (fill || docked <= 0 || docked >= dockSize || tiles <= docked) 0 else dockSize - docked

    fun dockFirst(keys: List<String>, dockSize: Int, dock: Set<String>?): List<String> {
        val head = ArrayList<String>(); val tail = ArrayList<String>()
        keys.forEachIndexed { i, k -> (if (i < dockSize && dock != null && k in dock) head else tail).add(k) }
        head.addAll(tail)
        return head
    }

    fun dockCount(keys: List<String>, dockSize: Int, dock: Set<String>?): Int =
        if (dock == null) 0 else (0 until minOf(dockSize, keys.size)).count { keys[it] in dock }

    fun focusable(position: Int, docked: Int, empty: Int): Int =
        if (empty > 0 && position in docked until (docked + empty)) docked - 1 else position
}

/** Unified GridLayoutManager for dock, paged dock, grid, sideways single-row, and RTL layouts. */
internal class HomeGridLayoutManager(context: Context, config: Config) : GridLayoutManager(
    context,
    if (config.singleRow) 1 else config.columns,
    if (config.singleRow) RecyclerView.HORIZONTAL else RecyclerView.VERTICAL,
    false
) {
    private val rtl = context.resources.getBoolean(R.bool.rtl_app_grid)
    private val singleRow = config.singleRow
    private val dockRow = config.dockRow
    private val pagedDock = config.dockRow && !config.singleRow && config.rowsBelowDock == 0
    private val animations = config.animations
    private val reduced = config.reducedMotion
    private val columns = config.columns
    private val extraRow = Math.round((AppAdapter.DESIGN_H_DP + AppAdapter.ITEM_EXTRA_DP) * context.resources.displayMetrics.density)

    override fun isLayoutRTL(): Boolean = rtl

    @Deprecated("Deprecated in Java")
    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extra: IntArray) {
        @Suppress("DEPRECATION") super.calculateExtraLayoutSpace(state, extra)
        extra[0] = maxOf(extra[0], extraRow); extra[1] = maxOf(extra[1], extraRow)
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean
    ): Boolean {
        var dx = 0; var dy = 0
        if (singleRow) {
            dx = GridViewport.horizontalDelta(child.left, child.right, width, paddingLeft, paddingRight)
        } else {
            if (dockRow && (pagedDock || getPosition(child) < columns)) return false
            val top = child.top + rect.top
            dy = GridViewport.verticalDelta(top, top + rect.height(), height, paddingBottom)
        }
        if (dx == 0 && dy == 0) return false
        if (immediate || reduced || !animations) parent.scrollBy(dx, dy)
        else parent.smoothScrollBy(dx, dy, Motion.ROW_CURVE, Motion.ROW_MS)
        return true
    }
}

/** Tracks whether Home must rebuild tiles, simply refocus, or do nothing on resume. */
class TileRefresh {
    enum class Action { NOTHING, REFOCUS, REBUILD }

    private var started = false
    private var stale = true
    private var refocus = false

    fun onStart() { started = true }
    fun onStop() { started = false; refocus = true }
    fun onHomeAgain() { refocus = true }
    fun invalidate() { stale = true }
    fun onPackagesChanged(): Boolean = if (started) true else { stale = true; false }

    fun onResume(changedMeanwhile: Boolean): Action {
        val action = when {
            stale || changedMeanwhile -> Action.REBUILD
            refocus -> Action.REFOCUS
            else -> Action.NOTHING
        }
        stale = false; refocus = false
        return action
    }
}

/** Resolution & memory budget for tile banners and icons, preserving native alpha and crisp Leanback assets. */
object ArtworkBudget {
    private const val MIN_BANNER_W = 480
    private const val MAX_BANNER_W = 640
    private const val MIN_BANNER_H = 270
    private const val MAX_BANNER_H = 360
    private const val MIN_ICON_PX = 192
    private const val MAX_ICON_PX = 256
    private const val OVERSIZE_SLACK = 1.35f

    fun bannerBounds(tileWidthPx: Int, tileHeightPx: Int, focusScale: Float): IntArray {
        val s = maxOf(1f, focusScale)
        val w = if (tileWidthPx <= 0) MIN_BANNER_W else Math.round(tileWidthPx * s * 1.25f).coerceIn(MIN_BANNER_W, MAX_BANNER_W)
        val h = if (tileHeightPx <= 0) MIN_BANNER_H else Math.round(tileHeightPx * s * 1.25f).coerceIn(MIN_BANNER_H, MAX_BANNER_H)
        return intArrayOf(w, h)
    }

    fun iconBound(tileHeightPx: Int, focusScale: Float): Int =
        if (tileHeightPx <= 0) MIN_ICON_PX else Math.round(tileHeightPx * maxOf(1f, focusScale) * 1.15f).coerceIn(MIN_ICON_PX, MAX_ICON_PX)

    fun scaledDimensions(srcW: Int, srcH: Int, maxW: Int, maxH: Int): IntArray? {
        if (srcW <= 0 || srcH <= 0 || maxW <= 0 || maxH <= 0) return null
        if (srcW <= Math.round(maxW * OVERSIZE_SLACK) && srcH <= Math.round(maxH * OVERSIZE_SLACK)) return null
        val ratio = minOf(maxW.toFloat() / srcW, maxH.toFloat() / srcH)
        val tw = maxOf(1, Math.round(srcW * ratio)); val th = maxOf(1, Math.round(srcH * ratio))
        return if (tw >= srcW && th >= srcH) null else intArrayOf(tw, th)
    }

    fun capBitmapDrawable(res: Resources, drawable: Drawable?, maxW: Int, maxH: Int): Drawable? {
        val bd = drawable as? BitmapDrawable ?: return drawable
        val src = bd.bitmap?.takeUnless { it.isRecycled } ?: return drawable
        val target = scaledDimensions(src.width, src.height, maxW, maxH) ?: return drawable
        val scaled = Bitmap.createScaledBitmap(src, target[0], target[1], true)
        return BitmapDrawable(res, scaled)
    }
}
