package com.gathin.tvhome

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.StrictMode
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.animation.AnimationUtils
import android.view.animation.LayoutAnimationController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.cards.CardPromptController
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.SafeModeGuard
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.DockDecoration
import com.gathin.tvhome.glass.WallpaperTone
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.glass.TopFade
import com.gathin.tvhome.home.HeroShelfController
import com.gathin.tvhome.home.HomeChromeController
import com.gathin.tvhome.home.HomeGridNavigator
import com.gathin.tvhome.home.HomeHeaderBinder
import com.gathin.tvhome.home.HomeStateMachine
import com.gathin.tvhome.home.HomeSystemMonitors
import com.gathin.tvhome.home.HomeTileLoader
import com.gathin.tvhome.home.ReorderController
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.icons.TileMenuController
import com.gathin.tvhome.library.AppCatalog
import com.gathin.tvhome.library.AppLibraryDialog
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.platform.InputSourceController
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.platform.RemoteKeys
import com.gathin.tvhome.settings.SettingsDiff
import com.gathin.tvhome.wallpaper.BackdropController
import com.gathin.tvhome.wallpaper.WallpaperPlayer

/**
 * tvOS-style home screen coordinator.
 * Pure lifecycle & state orchestrator delegating header/top-bar, grid navigation, async tile loading,
 * overlay chrome, system monitors, hero shelf, inputs, reorder, and tile menus to focused controllers.
 */
open class MainActivity : Activity(), AppAdapter.TileListener {

    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))

    private lateinit var cfg: Config
    private var settingsRevision = 0L
    private var density = 1f
    private var rtlAppGrid = false
    private var advancedEffects = false
    private var pagedDock = false
    private var idleClockMs = 0L
    private var hiddenApps: Set<String> = emptySet()
    private var homeAppKeys: Map<Int, String> = emptyMap()

    private lateinit var root: FrameLayout
    private lateinit var desktopStage: FrameLayout
    private lateinit var grid: RecyclerView
    private lateinit var adapter: AppAdapter
    private lateinit var glass: GlassView
    private var dockDecoration: DockDecoration? = null
    private lateinit var focusHighlight: FocusHighlight
    private lateinit var wallpaperPlayer: WallpaperPlayer
    private lateinit var backdropController: BackdropController

    private lateinit var header: HomeHeaderBinder
    private lateinit var chrome: HomeChromeController
    private lateinit var gridNavigator: HomeGridNavigator
    private lateinit var tileLoader: HomeTileLoader
    private lateinit var systemMonitors: HomeSystemMonitors
    private lateinit var heroShelf: HeroShelfController
    private lateinit var reorderController: ReorderController
    private lateinit var inputController: InputSourceController
    private lateinit var tileMenuController: TileMenuController
    private lateinit var cardPromptController: CardPromptController

    private val ui = HomeStateMachine()
    private var appLibrary: AppLibraryDialog? = null
    private val handler = AppExecutors.main()
    private val showIdleClock = Runnable { startActivity(Intent(this, ClockActivity::class.java)) }
    private val releaseHiddenVideo = Runnable {
        if (ui.shouldReleaseHiddenMedia() && !isDestroyed) {
            wallpaperPlayer.releaseHiddenVideo()
            dockDecoration?.releaseGpuCaches()
            glass.releaseCache()
            backdropController.clearHeroArtCache()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build()
            )
        }
        super.onCreate(savedInstanceState)
        Motion.syncDisplayRefreshRate(this)
        AuraLog.init(this)
        AppCustomizationManager.preloadAsync(this)
        setContentView(R.layout.activity_main)
        BootHome.onHomeCreated(this)

        density = resources.displayMetrics.density
        val heroDockGap = resources.getDimension(R.dimen.hero_dock_gap)
        cfg = Config.fastForColdStart(this)
        settingsRevision = settingsRevision()
        AuraLog.d("MainActivity", "onCreate: wallpaperSource=${cfg.wallpaperSource}, wallpaperEnabled=${cfg.wallpaperEnabled}")

        if (savedInstanceState != null) {
            ui.lastFocused = savedInstanceState.getInt(STATE_LAST_FOCUSED, 0)
            ui.lastFocusedKey = savedInstanceState.getString(STATE_LAST_FOCUSED_KEY)
        }

        if (cfg.restoreKeyServices) ServiceRepair.restore(this)
        homeAppKeys = RemoteKeys.parseAppKeys(cfg.appKeys)
        ui.columns = cfg.columns
        advancedEffects = cfg.animations && cfg.advancedEffects
        pagedDock = cfg.dockRow && !cfg.singleRow && cfg.rowsBelowDock == 0
        idleClockMs = cfg.homeIdleClockMinutes * HomeSystemMonitors.MINUTE_MS
        hiddenApps = HashSet(cfg.hiddenApps)

        root = findViewById<FrameLayout>(R.id.root).apply { background = null }
        desktopStage = findViewById(R.id.desktopStage)
        window.setBackgroundDrawable(null)
        rtlAppGrid = resources.getBoolean(R.bool.rtl_app_grid)
        chrome = HomeChromeController(this, handler, root, desktopStage, { cfg }, density, rtlAppGrid)

        val wallpaperContainer = findViewById<FrameLayout>(R.id.wallpaperContainer) ?: root
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? WallpaperPlayer.Retained
        wallpaperPlayer = WallpaperPlayer(this, wallpaperContainer, cfg, retained)

        glass = findViewById<GlassView>(R.id.glass).apply { setRadius(Config.cardCornerRadiusDp(cfg.cardCornerRadius) * density) }
        backdropController = BackdropController(
            this, handler, findViewById(R.id.sky), findViewById(R.id.ambient),
            findViewById(R.id.heroArt), findViewById(R.id.heroScrim), cfg
        )
        heroShelf = HeroShelfController(
            this, findViewById(R.id.hero), findViewById(R.id.heroName), findViewById(R.id.heroMeta),
            findViewById(R.id.heroDots), backdropController, cfg, density, heroDockGap, pagedDock, rtlAppGrid
        )

        initHeader()
        initGridAndControllers()
        initWallpaperListeners()
        if (SafeModeGuard.isActive(this)) chrome.mountSafeModeBanner()
        initSystemMonitors()

        if (savedInstanceState == null && !openLauncherSettingsIfAsked(intent)) {
            inputController.openInputsIfAsked(intent) { setIntent(Intent(Intent.ACTION_MAIN)) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_LAST_FOCUSED, ui.lastFocused)
        outState.putString(STATE_LAST_FOCUSED_KEY, ui.lastFocusedKey)
    }

    private fun initHeader() {
        header = HomeHeaderBinder(this, handler, ui, { cfg }, density, object : HomeHeaderBinder.Host {
            override fun openExternal(intent: Intent) = chrome.openExternal(intent)
            override fun showInputs() = inputController.showInputs()
            override fun openLauncherSettings() = this@MainActivity.openLauncherSettings()
            override fun showSettingsMenu() = tileMenuController.showSettingsMenu()
            override fun showTopMenu() = tileMenuController.showTopMenu()
            override fun toggleReorder() = reorderController.toggleReorder()
            override fun openLibrary(returnTarget: HomeStateMachine.LibraryReturn) {
                onLibraryRequested(); ui.libraryReturn = returnTarget
            }
            override fun focusFirstRowTile() = gridNavigator.focusTile(if (cfg.singleRow) ui.lastFocused else ui.lastFocused % ui.columns)
        }).also { it.bind() }
    }

    private fun initWallpaperListeners() {
        wallpaperPlayer.setToneListener { tone ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::header.isInitialized) {
                    val anim = cfg.animations && !cfg.reducedMotion
                    header.applyWallpaperTone(tone, anim)
                    heroShelf.applyWallpaperTone(tone, anim)
                    if (::adapter.isInitialized) adapter.applyWallpaperTone(tone)
                    dockDecoration?.setDarkPageDots(tone.isBrightBottom, ColorEngine.deepHarmonicInk(tone.accent))
                }
            }
        }
        wallpaperPlayer.setSurfaceStateListener { mediaActive ->
            runOnUiThread {
                if (isFinishing || isDestroyed || !::adapter.isInitialized) return@runOnUiThread
                val focusPos = ui.lastFocused.coerceIn(0, maxOf(0, adapter.appCount() - 1))
                val changed = backdropController.setWallpaperMediaActive(
                    mediaActive, focusPos, adapter, cfg.dockRow && (cfg.singleRow || pagedDock || focusPos < ui.columns),
                    cfg.animations, cfg.reducedMotion, ui.isResumed, ui.lastFocusedKey
                )
                if (!changed) return@runOnUiThread
                if (!mediaActive && backdropController.isAmbientActive() && focusPos < adapter.appCount()) {
                    val appAccent = adapter.ambientColorAt(focusPos)
                    val anim = cfg.animations && !cfg.reducedMotion
                    header.applyAppHeaderAccent(appAccent)
                    val ambientTone = WallpaperTone(ColorEngine.tuneAccentForHeader(appAccent), 0f, 0f)
                    heroShelf.applyWallpaperTone(ambientTone, anim)
                    adapter.applyWallpaperTone(ambientTone)
                    dockDecoration?.setDarkPageDots(false, 0)
                } else if (mediaActive) {
                    val tone = wallpaperPlayer.currentTone()
                    val anim = cfg.animations && !cfg.reducedMotion
                    header.applyWallpaperTone(tone, anim)
                    heroShelf.applyWallpaperTone(tone, anim)
                    adapter.applyWallpaperTone(tone)
                    dockDecoration?.setDarkPageDots(tone.isBrightBottom, ColorEngine.deepHarmonicInk(tone.accent))
                }
            }
        }
    }

    private fun initGridAndControllers() {
        grid = findViewById(R.id.grid)
        val glm = HomeGridLayoutManager(this, cfg).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(pos: Int) = if (!cfg.singleRow && ::adapter.isInitialized && adapter.isLibraryAt(pos)) ui.columns else 1
            }
            isItemPrefetchEnabled = true
            initialPrefetchItemCount = ui.columns * 2
        }
        grid.apply {
            layoutManager = glm
            setHasFixedSize(true); itemAnimator = null; setItemViewCacheSize(ui.columns)
            recycledViewPool.setMaxRecycledViews(0, ui.columns * 2)
        }
        focusHighlight = FocusHighlight(desktopStage, grid, glass, cfg)
        if (cfg.dockRow) {
            val dock = DockDecoration(
                ui.columns, density, cfg.cinematicHome, cfg.alwaysShowNames, cfg.dockOpacity, cfg.dockGlass,
                cfg.dockEvenPadding, cfg.dockBand, cfg.singleRow, cfg.dockBandAll, cfg.rowsBelowDock,
                Config.cardCornerRadiusDp(cfg.cardCornerRadius)
            ).also { dockDecoration = it; it.attach(grid); grid.addItemDecoration(it) }
            wallpaperPlayer.setBackdropListener { bmp -> dock.setBackdrop(bmp); grid.invalidate() }
        }
        if (cfg.fadeRows && !pagedDock) TopFade.attach(grid, 48 * density)
        if (cfg.animations && !cfg.reducedMotion) {
            grid.layoutAnimation = LayoutAnimationController(AnimationUtils.loadAnimation(this, R.anim.tile_enter), 0.06f)
        }
        adapter = AppAdapter(this, this, ui.columns, cfg).also { grid.adapter = it }

        gridNavigator = HomeGridNavigator(
            grid, adapter, glass, focusHighlight, dockDecoration, heroShelf, header.topBarController, ui,
            { cfg }, density, pagedDock, rtlAppGrid, advancedEffects,
            { currentFocus }, { hasWindowFocus() }, { appLibrary != null }, header::applyAppHeaderAccent
        )

        reorderController = ReorderController(this, adapter, object : ReorderController.Host {
            override fun focusedTilePosition() = gridNavigator.focusedTilePosition()
            override fun currentFocus() = currentFocus
            override fun isGridFocused() = grid.hasFocus()
            override fun lastFocused() = ui.lastFocused
            override fun focusTile(position: Int) = gridNavigator.focusTile(position)
            override fun refocusAfterLayout(position: Int) = gridNavigator.refocusAfterLayout(position)
            override fun keepScroll(change: Runnable) = gridNavigator.keepScroll(change)
            override fun dimOthers() = gridNavigator.dimOthers()
            override fun onLibraryRequested() = this@MainActivity.onLibraryRequested()
            override fun setReorderVisuals(active: Boolean) {
                glass.setAccent(if (active) ReorderController.REORDER_ACCENT else 0)
                header.btnReorder.isActivated = active
            }
        }, cfg, rtlAppGrid)
        gridNavigator.attachReorderController(reorderController)
        gridNavigator.attachGridLayoutAndScrollListeners()

        inputController = InputSourceController(this, object : InputSourceController.Host {
            override fun root() = root
            override fun anchor(underGear: Boolean) = if (underGear) header.btnSettings else header.btnInputs
            override fun glassPopup(panel: View, width: Int) = chrome.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = chrome.dropIn(popup, panel, anchor, gravity)
            override fun addSeparator(rows: LinearLayout) = chrome.addSeparator(rows)
            override fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) =
                chrome.addInputRow(rows, popup, iconRes, title, state, action)
            override fun open(intent: Intent) = chrome.openExternal(intent)
            override fun setInputsPillVisible(visible: Boolean) { header.btnInputs.visibility = if (visible) View.VISIBLE else View.GONE }
        }, cfg, density).also { it.applyViewInputsHandler(cfg.handleViewInputs) }

        cardPromptController = CardPromptController(this, object : CardPromptController.Host {
            override fun root() = root
            override fun settingsAnchor() = header.btnSettings
            override fun glassPopup(panel: View, width: Int) = chrome.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = chrome.dropIn(popup, panel, anchor, gravity)
            override fun reloadApps(animate: Boolean) = tileLoader.reloadApps(animate)
            override fun restoreFocus() = tileLoader.restoreFocus()
        }, cfg, density)

        tileLoader = HomeTileLoader(
            this, handler, grid, adapter, focusHighlight, dockDecoration, heroShelf, backdropController,
            reorderController, cardPromptController, gridNavigator, ui, { cfg }, hiddenApps, pagedDock,
            { appLibrary != null }, ::startPendingSettingsReorder
        )

        tileMenuController = TileMenuController(this, adapter, object : TileMenuController.Host {
            override fun root() = root
            override fun settingsAnchor() = header.btnSettings
            override fun currentNetworkLabel() = header.topBarController.currentNetworkLabel()
            override fun glassPopup(panel: View, width: Int) = chrome.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = chrome.dropIn(popup, panel, anchor, gravity)
            override fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) =
                chrome.addInputRow(rows, popup, iconRes, title, state, action)
            override fun openLauncherSettings() = this@MainActivity.openLauncherSettings()
            override fun open(intent: Intent) = chrome.openExternal(intent)
            override fun showInputs() = inputController.showInputs()
            override fun showModuleCards() = cardPromptController.showModuleCards()
            override fun hasModuleCards() = cardPromptController.hasModuleCardsAvailable()
            override fun toggleReorder() = reorderController.toggleReorder()
            override fun startDockEdit() = reorderController.startDockEdit()
            override fun startDockEditFor(key: String, inDock: Boolean) = reorderController.startDockEditFor(key, inDock)
            override fun beginReorderAndPickUp(key: String): Boolean {
                if (!reorderController.beginReorder()) return false
                val at = adapter.positionOf(key).takeIf { it >= 0 } ?: return false
                gridNavigator.focusTile(at); reorderController.pickUp(at); return true
            }
            override fun reloadApps(animate: Boolean) = tileLoader.reloadApps(animate)
            override fun openNetworkPill() = header.topBarController.openNetworkPill()
        }, cfg, density, inputController.showInputsMenuRow())

        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newF ->
            if (newF == null || newF.id != R.id.card) {
                focusHighlight.hide(true)
                heroShelf.hideHero(cfg.animations, cfg.reducedMotion)
                dockDecoration?.focus(-1, false, cfg.animations && !cfg.reducedMotion)
            }
        }
    }

    private fun initSystemMonitors() {
        systemMonitors = HomeSystemMonitors(this, handler, ui, object : HomeSystemMonitors.Host {
            override fun cfg() = cfg
            override fun settingsRevision() = this@MainActivity.settingsRevision()
            override fun isUiAlive() = !isDestroyed && !isFinishing
            override fun onPackagesChanged() {
                if (!tileLoader.onPackagesChanged()) return
                tileLoader.reloadApps(false); appLibrary?.refresh()
            }
            override fun onTimeChanged() = header.updateClockVisibility()
            override fun onInputsChanged() { if (::inputController.isInitialized) inputController.updateInputsButton() }
            override fun onMinuteTick() { header.updateGreeting(); backdropController.updateSky(); wallpaperPlayer.update() }
            override fun onOverlayStateChanged(open: Boolean) {
                chrome.setOverlayDepth(open)
                wallpaperPlayer.onOverlayStateChanged(open)
            }
            override fun onRotateWallpaperRequested() = wallpaperPlayer.rotateNextNow()
            override fun onNetworkStatus(status: NetworkStatus) = header.applyNetworkStatus(status)
            override fun hasWifiNoInternetTint() = header.hasWifiNoInternetTint()
            override fun applyLivePrefsPreview(dockOpacity: Int?, cardRadiusDp: Int?, iconStyle: Int?) {
                if (dockOpacity != null) {
                    dockDecoration?.setOpacity(dockOpacity)
                    if (::adapter.isInitialized) adapter.setDockOpacity(dockOpacity)
                }
                if (cardRadiusDp != null) applyCardCornerRadiusDp(cardRadiusDp)
                if (iconStyle != null && ::adapter.isInitialized && iconStyle != adapter.currentGlobalIconStyle()) {
                    adapter.setGlobalIconStyle(iconStyle)
                    tileLoader.reloadApps(false)
                    grid.post { focusHighlight.refitNow() }
                }
            }
            override fun applyHotReload(nextCfg: Config, diff: SettingsDiff, newRevision: Long) =
                applyHotReloadSettings(nextCfg, diff, newRevision)
            override fun applyVisualDelta(nextCfg: Config, dock: Boolean, radius: Boolean, wallpaper: Boolean) =
                this@MainActivity.applyVisualDelta(nextCfg, dock, radius, wallpaper)
            override fun recreateActivity() { settingsRevision = settingsRevision(); recreate() }
            override fun openExternal(intent: Intent) = chrome.openExternal(intent)
            override fun liveTvIntent() = inputController.liveTvIntent()
        })
        systemMonitors.registerOnCreate()
        systemMonitors.reconcileExternalConfigAsync()
    }

    private fun applyCardCornerRadiusDp(rDp: Int) {
        glass.setRadius(rDp * density)
        focusHighlight.setCornerRadius(rDp)
        dockDecoration?.setCardCornerRadius(rDp)
        if (::adapter.isInitialized) adapter.setCardCornerRadius(rDp)
    }

    private fun applyVisualDelta(nextCfg: Config, dock: Boolean, radius: Boolean, wallpaper: Boolean) {
        if (dock) {
            dockDecoration?.setOpacity(nextCfg.dockOpacity)
            if (::adapter.isInitialized) adapter.setDockOpacity(nextCfg.dockOpacity)
        }
        if (radius) applyCardCornerRadiusDp(Config.cardCornerRadiusDp(nextCfg.cardCornerRadius))
        if (wallpaper) {
            val sourceChanged = cfg.wallpaperEnabled != nextCfg.wallpaperEnabled || cfg.wallpaperSource != nextCfg.wallpaperSource
            if (sourceChanged || cfg.wallpaperRotationMinutes != nextCfg.wallpaperRotationMinutes) {
                wallpaperPlayer.reloadConfig(nextCfg, sourceChanged)
            }
        }
    }

    private fun applyHotReloadSettings(nextCfg: Config, diff: SettingsDiff, newRevision: Long) {
        val sourceChanged = cfg.wallpaperEnabled != nextCfg.wallpaperEnabled || cfg.wallpaperSource != nextCfg.wallpaperSource
        cfg = nextCfg; settingsRevision = newRevision
        if (diff.dockOpacityChanged) {
            dockDecoration?.setOpacity(nextCfg.dockOpacity)
            adapter.setDockOpacity(nextCfg.dockOpacity)
        }
        if (diff.cardCornerRadiusChanged) applyCardCornerRadiusDp(Config.cardCornerRadiusDp(nextCfg.cardCornerRadius))
        if (diff.iconStyleChanged) {
            adapter.setGlobalIconStyle(nextCfg.iconStyle)
            tileLoader.reloadApps(false)
            grid.post { focusHighlight.refitNow() }
        }
        if (diff.wallpaperChanged) wallpaperPlayer.reloadConfig(nextCfg, sourceChanged)
    }

    private fun settingsRevision(): Long =
        getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE).getLong(Config.SETTINGS_REVISION_KEY, 0)

    private fun openLauncherSettings() {
        @Suppress("DEPRECATION") startActivityForResult(Intent(this, LauncherSettingsActivity::class.java), LAUNCHER_SETTINGS_REQUEST)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    private fun openLauncherSettingsIfAsked(intent: Intent?): Boolean {
        if (intent == null || intent.action != ACTION_LAUNCHER_SETTINGS) return false
        setIntent(Intent(Intent.ACTION_MAIN)); openLauncherSettings(); return true
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (openLauncherSettingsIfAsked(intent)) return
        if (inputController.openInputsIfAsked(intent) { setIntent(Intent(Intent.ACTION_MAIN)) }) return
        if (intent == null || !intent.hasCategory(Intent.CATEGORY_HOME)) return
        appLibrary?.close(); gridNavigator.cancelPendingFocusScroll()
        ui.onHomeIntent(if (adapter.itemCount > 0) adapter.keyAt(0) else null)
        (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(0, 0)
        if (ui.isStopped) tileLoader.onHomeAgain() else grid.post { gridNavigator.focusTile(0) }
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(releaseHiddenVideo)
        ui.onStart(); systemMonitors.onStart()
        header.updateClockVisibility(); tileLoader.onStart()
    }

    override fun onResume() {
        super.onResume()
        Motion.syncDisplayRefreshRate(this)
        if (!SettingsLiveBridge.isOverlayOpen() && chrome.isDepthOffset()) chrome.setOverlayDepth(false)
        val currentRev = settingsRevision()
        if (Config.settingsChanged(settingsRevision, currentRev)) {
            val nextCfg = Config.cached(this) ?: Config.fastForColdStart(this)
            val diff = SettingsDiff.compare(cfg, nextCfg)
            if (diff.action == SettingsDiff.Action.RECREATE) { recreate(); return }
            applyHotReloadSettings(nextCfg, diff, currentRev)
            if (diff.action == SettingsDiff.Action.NONE) tileLoader.reloadApps(false)
        }
        ui.onResume()
        backdropController.onResume(); restartIdleClock(); cardPromptController.onResume()
        if (grid.adapter == null) grid.adapter = adapter
        tileLoader.onResume()
        if (systemMonitors.openLiveTvAfterBoot()) return
        header.onResume()
        if (ui.pillsShown) systemMonitors.refreshPillsAfterNextDraw(root)
        else { systemMonitors.updateWifiLabel(); inputController.updateInputsButton(); ui.pillsShown = true }
        backdropController.updateSky(); wallpaperPlayer.start(); refreshFocusedArtwork()
        systemMonitors.startMinuteTicker()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == LAUNCHER_SETTINGS_REQUEST && resultCode == RESULT_OK
            && data?.getBooleanExtra(LauncherSettingsActivity.EXTRA_REORDER, false) == true
        ) {
            intent.putExtra(LauncherSettingsActivity.EXTRA_REORDER, true)
            ui.settingsRecreationPending = true; settingsRevision = settingsRevision(); recreate()
        }
    }

    private fun startPendingSettingsReorder() {
        if (ui.settingsRecreationPending || !ui.tilesReady || !hasWindowFocus() || isFinishing
            || !intent.getBooleanExtra(LauncherSettingsActivity.EXTRA_REORDER, false)
        ) return
        intent.removeExtra(LauncherSettingsActivity.EXTRA_REORDER)
        reorderController.toggleReorder()
    }

    override fun onUserInteraction() { super.onUserInteraction(); restartIdleClock() }
    private fun restartIdleClock() { root.removeCallbacks(showIdleClock); if (idleClockMs > 0) root.postDelayed(showIdleClock, idleClockMs) }

    override fun onPause() {
        super.onPause()
        ui.onPause()
        tileLoader.onPause(); systemMonitors.onPause()
        root.removeCallbacks(showIdleClock); reorderController.endReorder()
        if (!SettingsLiveBridge.isOverlayOpen()) wallpaperPlayer.stop()
        adapter.settleTileMotion(); dockDecoration?.settle(); focusHighlight.settle()
        backdropController.onPause(); header.onPause(); heroShelf.onPause()
        gridNavigator.cancelPendingFocusScroll(); cardPromptController.onPause()
        appLibrary?.close(); chrome.dismissOpenPopup()
    }

    override fun onStop() {
        super.onStop()
        wallpaperPlayer.stop()
        ui.onStop(); systemMonitors.onStop(); header.onStop(); tileLoader.onStop()
        handler.postDelayed(releaseHiddenVideo, 30_000)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!MemoryTrimPolicy.shouldRelease(level, ui.isStarted)) return
        tileLoader.onTrimMemory(); adapter.clear()
        grid.adapter = null; grid.recycledViewPool.clear()
        AppCustomizationManager.getInstance(this).clearImageCache()
        AppCatalog.clearAll()
        backdropController.clearHeroArtCache(); dockDecoration?.releaseGpuCaches(); glass.releaseCache()
        wallpaperPlayer.releaseForMemoryPressure()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            heroShelf.hideHero(cfg.animations && !SettingsLiveBridge.isOverlayOpen(), cfg.reducedMotion)
            return
        }
        grid.post {
            if (!hasWindowFocus() || isFinishing || !ui.tilesReady || appLibrary != null) return@post
            val focused = currentFocus
            if (focused != null && focused.id == R.id.card) {
                val slot = grid.findContainingViewHolder(focused)?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                if (slot in 0 until adapter.appCount()) gridNavigator.onTileFocused(slot, focused)
                return@post
            }
            if (!grid.isFocused) return@post
            val pos = adapter.positionOf(ui.lastFocusedKey).let { if (it >= 0) it else ui.lastFocused }
            if (cfg.dockRow && !cfg.singleRow && pos in 0 until ui.columns) {
                (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(0, 0)
            }
            if (!grid.isInTouchMode) gridNavigator.focusTile(pos)
        }
        startPendingSettingsReorder()
        if (ui.isLibraryFocusPending && appLibrary == null) gridNavigator.focusLibrary()
        cardPromptController.showCardPrompt(ui.tilesReady, hasWindowFocus(), reorderController.isReordering())
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any? = wallpaperPlayer.retainImageForRecreation()

    override fun onDestroy() {
        ui.onDestroy()
        if (::systemMonitors.isInitialized) systemMonitors.destroy()
        if (::chrome.isInitialized) chrome.destroy()
        if (::tileLoader.isInitialized) tileLoader.destroy()
        if (::header.isInitialized) header.onDestroy()
        super.onDestroy()
        wallpaperPlayer.close(); focusHighlight.close(); dockDecoration?.releaseGpuCaches(); glass.releaseCache()
        inputController.close(); adapter.close(); backdropController.onDestroy()
        handler.removeCallbacksAndMessages(null)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode >= 1000 && RemoteKeys.handle(this, event, homeAppKeys[event.keyCode], null)) return true
        if (event.keyCode in cfg.settingsKeycodes) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                chrome.openExternal(if (cfg.settingsKeyPanel) Intent(this, QuickSettingsActivity::class.java) else SystemSettings.intent(this, Settings.ACTION_SETTINGS))
            }
            return true
        }
        if (cfg.tileMenu && !reorderController.isReordering() && !chrome.hasOpenPopup()
            && !cardPromptController.hasActivePrompt() && event.keyCode == KeyEvent.KEYCODE_MENU
        ) {
            val pos = gridNavigator.focusedTilePosition()
            if (pos in 0 until adapter.appCount() && packageName != adapter.packageAt(pos)) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) currentFocus?.let { onTileLongPress(pos, it) }
                return true
            }
        }
        if (reorderController.isReordering() && reorderController.dispatchKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = Unit

    // ---- TileListener ----

    override fun onLibraryRequested() {
        appLibrary?.close(); chrome.dismissOpenPopup()
        ui.onLibraryOpened(HomeStateMachine.LibraryReturn.FOOTER)
        val dialog = AppLibraryDialog(
            this, cfg.animations, cfg.reducedMotion, cfg.appLibrarySelection, cfg.libraryOkOpens,
            adapter::containsPackage, { tileLoader.reloadApps(false) }
        ) {
            appLibrary = null; chrome.setOpenPopup(null)
            val ret = ui.onLibraryClosed()
            if (ret == HomeStateMachine.LibraryReturn.TOP_BAR) { header.btnLibraryTop.requestFocus(); return@AppLibraryDialog }
            if (ret == HomeStateMachine.LibraryReturn.VPN_PILL && header.btnVpn.visibility == View.VISIBLE) { header.btnVpn.requestFocus(); return@AppLibraryDialog }
            grid.post { if (ui.isLibraryFocusPending && appLibrary == null && hasWindowFocus() && !isFinishing) gridNavigator.focusLibrary() }
        }
        appLibrary = dialog; chrome.setOpenPopup(dialog.popup); dialog.show()
    }

    override fun onTileFocused(position: Int, card: View) = gridNavigator.onTileFocused(position, card)
    override fun onTileVerticalKey(position: Int, keyCode: Int): Boolean = gridNavigator.onTileVerticalKey(position, keyCode)
    override fun onLibraryFocused() = gridNavigator.onLibraryFocused()
    override fun onLibraryUp() = gridNavigator.onLibraryUp()

    override fun onTileArtworkLoaded(position: Int) {
        val key = adapter.keyAt(position)
        tileMenuController.onTileArtworkLoaded(key, adapter.artworkAt(position))
        if (key == null || key != ui.lastFocusedKey) return
        backdropController.invalidateArtwork(key)
        ui.pendingArtworkFocusKey = key; refreshFocusedArtwork()
    }

    override fun onTileLongPress(position: Int, card: View) {
        if (!reorderController.isReordering()) tileMenuController.showTileMenu(position, card)
    }

    private fun refreshFocusedArtwork() {
        if (!ui.canApplyLiveUi() || ui.pendingArtworkFocusKey == null) return
        grid.post {
            val key = ui.pendingArtworkFocusKey ?: return@post
            if (!ui.canApplyLiveUi() || isFinishing) return@post
            if (key != ui.lastFocusedKey) { ui.pendingArtworkFocusKey = null; return@post }
            val pos = adapter.positionOf(key)
            if (pos < 0) { ui.pendingArtworkFocusKey = null; return@post }
            val card = grid.findViewHolderForAdapterPosition(pos)?.itemView?.findViewById<View>(R.id.card)
            if (card == null || !card.isFocused) return@post
            ui.pendingArtworkFocusKey = null
            if (backdropController.isAmbientActive()) backdropController.setAmbientColor(adapter.ambientColorAt(pos))
            gridNavigator.onTileFocused(pos, card)
        }
    }

    companion object {
        private const val LAUNCHER_SETTINGS_REQUEST = 42
        private const val STATE_LAST_FOCUSED = "aura.last_focused"
        private const val STATE_LAST_FOCUSED_KEY = "aura.last_focused_key"
        const val ACTION_LAUNCHER_SETTINGS = "com.gathin.tvhome.action.LAUNCHER_SETTINGS"
        const val ACTION_VIEW_INPUTS = "com.android.tv.action.VIEW_INPUTS"
    }
}
