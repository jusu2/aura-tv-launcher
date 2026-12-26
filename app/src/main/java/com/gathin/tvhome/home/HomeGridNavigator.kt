package com.gathin.tvhome.home

import android.graphics.Rect
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.GridNavigation
import com.gathin.tvhome.GridViewport
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.DockDecoration
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import kotlin.math.abs

/**
 * Owns Home grid geometry, paged-dock alpha/scale transforms, smooth focus-scroll settling,
 * D-pad edge navigation, and tile/library focus coordination.
 */
internal class HomeGridNavigator(
    private val grid: RecyclerView,
    private val adapter: AppAdapter,
    private val glass: GlassView,
    private val focusHighlight: FocusHighlight,
    private val dockDecoration: DockDecoration?,
    private val heroShelf: HeroShelfController,
    private val topBarController: TopBarController,
    private val ui: HomeStateMachine,
    private val cfgProvider: () -> Config,
    private val density: Float,
    private val pagedDock: Boolean,
    private val rtlAppGrid: Boolean,
    private val advancedEffects: Boolean,
    private val currentFocusProvider: () -> View?,
    private val hasWindowFocusProvider: () -> Boolean,
    private val isAppLibraryOpen: () -> Boolean,
    private val applyAppHeaderAccent: (Int) -> Unit
) {
    private lateinit var reorderController: ReorderController
    private var pagedFadeRangePx = 0f
    private var glassAccent = 0
    private var pendingFocusScroll: RecyclerView.OnScrollListener? = null
    private val revealRect = Rect()

    fun attachReorderController(controller: ReorderController) {
        reorderController = controller
    }

    fun attachGridLayoutAndScrollListeners() {
        grid.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(v: View) {
                val pos = grid.getChildAdapterPosition(v)
                if (pagedDock) applyPagedRowTransform(v, pos, grid.paddingTop + (6 * density).toInt())
                else if (::reorderController.isInitialized) v.alpha = reorderController.tileAlpha(pos)
            }
            override fun onChildViewDetachedFromWindow(v: View) = Unit
        })
        if (pagedDock) {
            grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = updatePagedRowAlpha()
            })
        }
        grid.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val cfg = cfgProvider()
            val h = b - t; val basePadH = (8 * density).toInt()
            val spacingDp = Math.round(cfg.cardSpacing * 0.4f)
            val tileW = AppAdapter.tileWidthPx(r - l - 2 * basePadH, h, ui.columns, cfg.rowsBelowDock, cfg.dockTitle, cfg.dockRow, density, spacingDp, cfg.cardFocusScale)
            val itemH = AppAdapter.itemHeightPx(AppAdapter.tileHeightPx(tileW), density)
            val dockRowPx = itemH + (AppAdapter.DOCK_EXTRA_DP * density).toInt()
            val shelfClearance = if (cfg.appLibrary) heroShelf.measuredHeight() + (40 * density).toInt() else 0
            val bottomRoom = ((if (cfg.rowsBelowDock > 0) AppAdapter.BOTTOM_ROOM_DP else 48f) * density).toInt()
            var want = maxOf(shelfClearance, h - dockRowPx - itemH * cfg.rowsBelowDock - bottomRoom)
            if (cfg.dockRow && cfg.dockTitle && cfg.rowsBelowDock > 0) want = maxOf(want, (AppAdapter.TITLE_ROOM_DP * density).toInt())
            if (!cfg.dockRow) want = (AppAdapter.TOP_ROOM_DP * density).toInt()
            if (cfg.singleRow && !cfg.alwaysShowNames) want += (29 * density).toInt()
            if (pagedDock) pagedFadeRangePx = maxOf(1f, itemH * 0.55f)
            val bottomPad = if (pagedDock) maxOf((120 * density).toInt(), h - want - itemH) else grid.paddingBottom
            if (grid.paddingTop != want || grid.paddingLeft != basePadH || grid.paddingBottom != bottomPad) {
                grid.setPadding(basePadH, want, basePadH, bottomPad)
                if (cfg.singleRow) {
                    grid.post {
                        grid.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                            override fun onGlobalLayout() {
                                grid.viewTreeObserver.removeOnGlobalLayoutListener(this)
                                val pos = ui.lastFocused.coerceIn(0, maxOf(0, adapter.appCount() - 1))
                                val card = grid.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<View>(R.id.card)
                                if (card != null && card.isFocused) onTileFocused(pos, card)
                            }
                        })
                        grid.requestLayout()
                    }
                }
            }
            if (pagedDock) updatePagedRowAlpha()
        }
    }

    fun focusedTilePosition(): Int {
        val f = currentFocusProvider() ?: return -1
        if (f.id != R.id.card) return -1
        val parent = f.parent as? View ?: return -1
        return grid.getChildAdapterPosition(parent)
    }

    fun dimOthers() {
        val dockTop = if (pagedDock) grid.paddingTop + (6 * density).toInt() else 0
        for (i in 0 until grid.childCount) {
            val item = grid.getChildAt(i); val pos = grid.getChildAdapterPosition(item)
            if (pagedDock) applyPagedRowTransform(item, pos, dockTop) else item.alpha = reorderController.tileAlpha(pos)
        }
    }

    fun applyPagedRowTransform(item: View, pos: Int, dockTop: Int) {
        val targetAlpha = reorderController.tileAlpha(pos) * GridViewport.pagedRowAlpha(item.top, dockTop, pagedFadeRangePx)
        val targetScale = GridViewport.pagedRowScale(item.top, dockTop, pagedFadeRangePx)
        if (abs(item.alpha - targetAlpha) > 0.005f) item.alpha = targetAlpha
        if (abs(item.scaleX - targetScale) > 0.002f) item.scaleX = targetScale
        if (abs(item.scaleY - targetScale) > 0.002f) item.scaleY = targetScale
    }

    fun updatePagedRowAlpha() {
        if (!pagedDock || pagedFadeRangePx <= 0f) return
        val dockTop = grid.paddingTop + (6 * density).toInt()
        for (i in 0 until grid.childCount) {
            val item = grid.getChildAt(i)
            applyPagedRowTransform(item, grid.getChildAdapterPosition(item), dockTop)
        }
    }

    fun keepScroll(change: Runnable) {
        val cfg = cfgProvider()
        val lm = grid.layoutManager as GridLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        val firstView = if (first != RecyclerView.NO_POSITION) lm.findViewByPosition(first) else null
        val offset = when {
            firstView == null -> 0
            cfg.singleRow && rtlAppGrid -> grid.width - grid.paddingRight - lm.getDecoratedRight(firstView)
            cfg.singleRow -> lm.getDecoratedLeft(firstView) - grid.paddingLeft
            else -> lm.getDecoratedTop(firstView) - grid.paddingTop
        }
        change.run()
        if (firstView != null) lm.scrollToPositionWithOffset(first, offset)
    }

    fun refocusAfterLayout(pos: Int) {
        grid.postOnAnimation(object : Runnable {
            var frames = 0
            override fun run() {
                if ((grid.hasPendingAdapterUpdates() || grid.isLayoutRequested) && ++frames < 10) {
                    grid.postOnAnimation(this); return
                }
                focusTile(pos); dimOthers()
            }
        })
    }

    fun cancelPendingFocusScroll() {
        pendingFocusScroll?.let { grid.removeOnScrollListener(it); pendingFocusScroll = null; grid.stopScroll() }
    }

    private fun scrollAndFocus(position: Int, onArrived: () -> Unit) {
        if (!cfgProvider().animations) { grid.scrollToPosition(position); grid.post(onArrived); return }
        val listener = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) return
                rv.removeOnScrollListener(this)
                if (pendingFocusScroll !== this) return
                pendingFocusScroll = null; onArrived()
            }
        }
        pendingFocusScroll = listener
        grid.addOnScrollListener(listener)
        grid.smoothScrollToPosition(position)
    }

    fun focusLibrary() {
        cancelPendingFocusScroll()
        val pos = adapter.appCount()
        if (!adapter.isLibraryAt(pos)) return
        grid.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<View>(R.id.btnLibrary)?.let { btn ->
            val vis = Rect()
            if (pagedDock || (btn.getGlobalVisibleRect(vis) && vis.height() >= btn.height)) {
                if (btn.requestFocus()) ui.clearLibraryFocusPending()
                return
            }
        }
        scrollAndFocus(pos) {
            if (isAppLibraryOpen() || !hasWindowFocusProvider()) return@scrollAndFocus
            val footer = grid.findViewHolderForAdapterPosition(adapter.appCount())
            if (footer != null && adapter.isLibraryAt(adapter.appCount())
                && footer.itemView.findViewById<View>(R.id.btnLibrary).requestFocus()
            ) ui.clearLibraryFocusPending()
        }
    }

    fun focusTile(position: Int) {
        ui.clearLibraryFocusPending(); cancelPendingFocusScroll()
        if (adapter.appCount() == 0) {
            if (adapter.isLibraryAt(0)) focusLibrary() else topBarController.firstTopButton().requestFocus()
            return
        }
        val pos = adapter.focusablePosition(position.coerceIn(0, adapter.appCount() - 1))
        grid.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<View>(R.id.card)?.let { card ->
            if (card.isFocused) onTileFocused(pos, card) else card.requestFocus()
            return
        }
        scrollAndFocus(pos) {
            val target = grid.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<View>(R.id.card) ?: grid.getChildAt(0)
            target?.requestFocus()
        }
    }

    fun bumpTileEdge(position: Int, dirX: Int, dirY: Int) {
        adapter.bumpTile(position, dirX, dirY)
        focusHighlight.bump(dirX, dirY)
    }

    fun onTileFocused(position: Int, card: View) {
        val cfg = cfgProvider()
        ui.onTileFocused(position, adapter.keyAt(position))
        val inDock = cfg.dockRow && (cfg.singleRow || pagedDock || position < ui.columns)
        dockDecoration?.focus(position, inDock, cfg.animations && !cfg.reducedMotion)
        if (card.width == 0) {
            card.post { if (card.isFocused && card.width > 0) onTileFocused(position, card) }; return
        }
        val tileTop = focusHighlight.focus(card, adapter.focusScale(), adapter.focusLift(position))
        val coloured = cfg.appGlow || cfg.cinematicHome && !cfg.cinematicWhiteFocus && inDock
        val accent = if (coloured) adapter.ambientColorAt(position) else 0
        if ((cfg.cinematicHome || cfg.appGlow) && accent != glassAccent) {
            glassAccent = accent; glass.setAccent(accent, cfg.animations && !cfg.reducedMotion)
        }
        val item = card.parent as View
        dockDecoration?.let { dock ->
            val anim = cfg.animations && !cfg.reducedMotion
            if (pagedDock) {
                val total = DockDecoration.pageCount(adapter.appCount(), ui.columns)
                dock.setPageState(DockDecoration.pageIndex(position, ui.columns, total), total, anim)
            }
            if (inDock) dock.setFocusTarget(item.left + card.left + card.width * 0.5f, adapter.ambientColorAt(position), anim)
        }
        if (inDock) {
            val dy = (item.top - (6 * density).toInt()) - grid.paddingTop
            val scroll = !cfg.singleRow && abs(dy) > ((if (pagedDock) 2 else 8) * density).toInt()
            if (scroll) {
                if (!cfg.animations || cfg.reducedMotion) grid.scrollBy(0, dy)
                else grid.smoothScrollBy(0, dy, Motion.ROW_CURVE, Motion.ROW_MS)
            }
            heroShelf.showHero(
                position, (if (scroll) tileTop - dy else tileTop).toFloat(), adapter,
                cfg.animations, cfg.reducedMotion, advancedEffects, ui.isResumed, ui.lastFocusedKey, applyAppHeaderAccent
            )
        } else {
            heroShelf.showGlowOnly(position, adapter, cfg.animations, cfg.reducedMotion)
            val pad = Math.round(6f * density)
            revealRect.set(0, -pad * 2, item.width, item.height + pad)
            grid.requestChildRectangleOnScreen(item, revealRect, cfg.reducedMotion)
        }
    }

    fun onTileVerticalKey(position: Int, keyCode: Int): Boolean {
        val cfg = cfgProvider()
        val count = adapter.appCount()
        if (cfg.singleRow) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) return false
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) { bumpTileEdge(position, 0, 1); return true }
            val forward = if (rtlAppGrid) keyCode == KeyEvent.KEYCODE_DPAD_LEFT else keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if (forward && position >= adapter.focusablePosition(count - 1)) {
                if (adapter.isLibraryAt(count)) focusLibrary()
                else bumpTileEdge(position, if (rtlAppGrid) -1 else 1, 0)
                return true
            }
            if (!forward && position == 0) {
                bumpTileEdge(position, if (rtlAppGrid) 1 else -1, 0)
                return true
            }
            return false
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            val forward = if (rtlAppGrid) keyCode == KeyEvent.KEYCODE_DPAD_LEFT else keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if (forward && position == adapter.focusablePosition(count - 1) && adapter.isLibraryAt(count)) {
                focusLibrary(); return true
            }
            val rowCount = if (position < ui.columns) minOf(count, adapter.dockFilled()) else count
            if (GridNavigation.atHorizontalEdge(position, rowCount, ui.columns, rtlAppGrid, keyCode == KeyEvent.KEYCODE_DPAD_LEFT)) {
                bumpTileEdge(position, if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1, 0)
                return true
            }
            return false
        }
        val target = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (position < ui.columns) return false
            position - ui.columns
        } else {
            if (position >= ((count - 1) / ui.columns) * ui.columns) {
                if (adapter.isLibraryAt(count)) focusLibrary() else bumpTileEdge(position, 0, 1)
                return true
            }
            minOf(position + ui.columns, count - 1)
        }
        focusTile(target)
        MotionFeedback.play(grid, if (keyCode == KeyEvent.KEYCODE_DPAD_UP) SoundEffectConstants.NAVIGATION_UP else SoundEffectConstants.NAVIGATION_DOWN)
        return true
    }

    fun onLibraryFocused() {
        val cfg = cfgProvider()
        ui.onLibraryFocused()
        focusHighlight.hide(true); heroShelf.hideHero(cfg.animations, cfg.reducedMotion)
        if (pagedDock) {
            grid.findViewHolderForAdapterPosition(adapter.appCount())?.let { footer ->
                val dy = (footer.itemView.top - (6 * density).toInt()) - grid.paddingTop
                if (abs(dy) > (2 * density).toInt()) {
                    if (!cfg.animations || cfg.reducedMotion) grid.scrollBy(0, dy)
                    else grid.smoothScrollBy(0, dy, Motion.ROW_CURVE, Motion.ROW_MS)
                }
            }
        }
    }

    fun onLibraryUp() {
        if (adapter.appCount() == 0) { topBarController.firstTopButton().requestFocus(); return }
        val lastRow = ((adapter.appCount() - 1) / ui.columns) * ui.columns
        focusTile(minOf(lastRow + ui.lastFocused % ui.columns, adapter.appCount() - 1))
    }
}
