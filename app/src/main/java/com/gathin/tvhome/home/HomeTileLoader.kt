package com.gathin.tvhome.home

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.AuraLog
import com.gathin.tvhome.Config
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.Order
import com.gathin.tvhome.R
import com.gathin.tvhome.TileLoads
import com.gathin.tvhome.TileRefresh
import com.gathin.tvhome.cards.CardFeature
import com.gathin.tvhome.cards.CardPromptController
import com.gathin.tvhome.cards.Cards
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.SafeModeGuard
import com.gathin.tvhome.glass.DockDecoration
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.wallpaper.BackdropController

/**
 * Owns asynchronous app/card discovery, saved order restoration, snapshot presentation,
 * focus restoration after reloads, and Safe Mode healthy-boot confirmation.
 */
internal class HomeTileLoader(
    private val activity: Activity,
    private val handler: Handler,
    private val grid: RecyclerView,
    private val adapter: AppAdapter,
    private val focusHighlight: FocusHighlight,
    private val dockDecoration: DockDecoration?,
    private val heroShelf: HeroShelfController,
    private val backdropController: BackdropController,
    private val reorderController: ReorderController,
    private val cardPromptController: CardPromptController,
    private val gridNavigator: HomeGridNavigator,
    private val ui: HomeStateMachine,
    private val cfgProvider: () -> Config,
    private val hiddenApps: Set<String>,
    private val pagedDock: Boolean,
    private val isAppLibraryOpen: () -> Boolean,
    private val onStartPendingReorder: () -> Unit
) {
    private val loader = LatestTaskExecutor.on(AppExecutors.io())
    private val loads = TileLoads()
    private val refresh = TileRefresh()
    private val markHealthyTask = Runnable {
        if (!activity.isDestroyed && !activity.isFinishing) SafeModeGuard.markHealthy(activity)
    }

    fun onStart() = refresh.onStart()
    fun onHomeAgain() = refresh.onHomeAgain()
    fun onPackagesChanged(): Boolean = refresh.onPackagesChanged()

    fun onResume() {
        when (refresh.onResume(packagesChangedSinceRebuild())) {
            TileRefresh.Action.REBUILD -> { ui.onTilesLoading(); reloadApps(true) }
            TileRefresh.Action.REFOCUS -> { ui.onTilesLoading(); reloadApps(true, rebuild = false, entrance = false) }
            TileRefresh.Action.NOTHING -> Unit
        }
    }

    fun onPause() {
        handler.removeCallbacks(markHealthyTask)
    }

    fun onStop() {
        if (loads.cancel()) refresh.invalidate()
        loader.cancelPending()
        refresh.onStop()
    }

    fun onTrimMemory() {
        loads.cancel()
        loader.cancelPending()
        refresh.invalidate()
    }

    fun destroy() {
        handler.removeCallbacks(markHealthyTask)
        loads.cancel()
        loader.shutdownNow()
    }

    fun reloadApps(animate: Boolean, rebuild: Boolean = true, entrance: Boolean = true) {
        if (!rebuild) { presentTiles(null, animate, entrance); return }
        if (reorderController.isReordering()) reorderController.endReorder()
        ui.onTilesLoading()
        val req = loads.start(animate, entrance)
        val since = ui.packageSequence
        val needOrder = !ui.orderLoaded
        val orderFile = if (needOrder) Order.file(activity.applicationContext) else null
        val cfg = cfgProvider()
        loader.executeLatest {
            try {
                val loadedOrder = if (needOrder) Order.load(orderFile!!) else null
                val seq = activity.packageManager.getChangedPackages(since)?.sequenceNumber ?: since
                val leanback = activity.packageManager.queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0
                )
                val discovered = if (cfg.moduleCards) CardFeature.run({
                    Cards.discover(activity, hiddenApps, { Cards.load(Cards.storeFile(activity)) }, leanback)
                }, emptyList()) else emptyList()
                val shown = if (discovered.isEmpty()) emptyList() else CardFeature.run({ Cards.shown(discovered) }, emptyList())
                val snapshot = adapter.prepare(shown, leanback)
                handler.post {
                    val pres = loads.finish(req) ?: return@post
                    if (activity.isDestroyed) return@post
                    if (needOrder) {
                        ui.orderLoaded = true
                        adapter.setSavedOrder(Order.ranks(loadedOrder, cfg.dockApps), Order.docked(loadedOrder, cfg.dockApps))
                    }
                    cardPromptController.setCards(discovered); ui.packageSequence = seq
                    presentTiles(snapshot, pres.focus, pres.entrance)
                }
            } catch (e: RuntimeException) {
                handler.post {
                    if (loads.finish(req) == null || activity.isDestroyed) return@post
                    refresh.invalidate(); ui.onTilesLoadFailed(adapter.appCount() > 0)
                    AuraLog.w("Aura.Tiles", "Unable to refresh applications", e)
                }
            }
        }
    }

    fun restoreFocus() {
        val returnKey = ui.lastFocusedKey
        grid.post {
            if (!ui.canRestoreFocus() || activity.isDestroyed) return@post
            when (val target = ui.resolveRestoreTarget(adapter.positionOf(returnKey))) {
                HomeStateMachine.RestoreTarget.HomeFirst -> gridNavigator.focusTile(0)
                HomeStateMachine.RestoreTarget.LibraryFooter -> gridNavigator.focusLibrary()
                is HomeStateMachine.RestoreTarget.Tile -> gridNavigator.focusTile(target.position)
            }
            markTilesReady()
        }
    }

    private fun presentTiles(snapshot: AppAdapter.Snapshot?, animate: Boolean, entrance: Boolean) {
        val cfg = cfgProvider()
        if (snapshot != null && reorderController.isReordering()) reorderController.endReorder()
        gridNavigator.cancelPendingFocusScroll()
        val footer = grid.findViewHolderForAdapterPosition(adapter.appCount())
        val restoreLibrary = !ui.isHomeFocusPending && adapter.isLibraryAt(adapter.appCount())
            && footer?.itemView?.findViewById<View>(R.id.btnLibrary)?.hasFocus() == true
        val returnKey = ui.lastFocusedKey; val returnSlot = ui.lastFocused
        val restoreFocus = !isAppLibraryOpen() && (animate || grid.hasFocus())
        if (restoreFocus) { focusHighlight.hide(false); heroShelf.resetOnReload(); backdropController.resetFocusAlpha() }
        if (snapshot != null) {
            backdropController.clearHeroArtCache()
            adapter.apply(snapshot)
            ui.lastFocusedKey = returnKey; ui.lastFocused = returnSlot
            if (pagedDock) {
                dockDecoration?.let { dock ->
                    val total = DockDecoration.pageCount(adapter.appCount(), ui.columns)
                    val fp = adapter.positionOf(returnKey)
                    dock.setPageState(DockDecoration.pageIndex(if (fp >= 0) fp else returnSlot, ui.columns, total), total, false)
                }
                grid.post(gridNavigator::updatePagedRowAlpha)
            }
        }
        if (animate && entrance && cfg.animations && !cfg.reducedMotion) {
            grid.scheduleLayoutAnimation()
            if (snapshot == null) grid.invalidate()
        }
        if (restoreFocus) {
            if (restoreLibrary) grid.post(gridNavigator::focusLibrary) else restoreFocus()
        } else {
            val pos = adapter.positionOf(returnKey)
            ui.lastFocused = (if (pos >= 0) pos else returnSlot).coerceIn(0, maxOf(0, adapter.appCount() - 1))
            ui.lastFocusedKey = adapter.keyAt(ui.lastFocused)
            if (pos < 0) heroShelf.hideHero(cfg.animations, cfg.reducedMotion)
            markTilesReady()
        }
    }

    private fun markTilesReady() {
        if (ui.onTilesReady()) {
            runCatching { activity.reportFullyDrawn() }
            handler.removeCallbacks(markHealthyTask)
            handler.postDelayed(markHealthyTask, SafeModeGuard.HEALTHY_SETTLE_MS)
        }
        onStartPendingReorder()
        cardPromptController.showCardPrompt(ui.tilesReady, activity.hasWindowFocus(), reorderController.isReordering())
    }

    private fun packagesChangedSinceRebuild(): Boolean =
        activity.packageManager.getChangedPackages(ui.packageSequence)?.packageNames?.isNotEmpty() == true
}
