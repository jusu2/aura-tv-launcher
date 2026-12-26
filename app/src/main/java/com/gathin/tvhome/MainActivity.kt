package com.gathin.tvhome

import com.gathin.tvhome.platform.RemoteKeys
import com.gathin.tvhome.cards.CardFeature
import com.gathin.tvhome.cards.CardPromptController
import com.gathin.tvhome.cards.Cards
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.DockDecoration
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.glass.TopFade
import com.gathin.tvhome.home.HeaderTintController
import com.gathin.tvhome.home.HeroShelfController
import com.gathin.tvhome.home.ReorderController
import com.gathin.tvhome.home.TopBarController
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.icons.TileMenuController
import com.gathin.tvhome.library.AppLibraryDialog
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.platform.InputSourceController
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.platform.SystemStatsMonitor
import com.gathin.tvhome.settings.SettingsDiff
import com.gathin.tvhome.wallpaper.BackdropController
import com.gathin.tvhome.wallpaper.WallpaperPlayer
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.media.tv.TvInputManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.StrictMode
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AnimationUtils
import android.view.animation.LayoutAnimationController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.SafeModeGuard
import com.gathin.tvhome.home.HomeStateMachine
import kotlin.math.abs

/**
 * tvOS-style home screen coordinator.
 * Delegates reorder/dock-edit, TV input switching, tile/app customization menus, module card
 * prompts, hero shelf rendering, and top-bar status/pills to focused single-responsibility controllers.
 */
open class MainActivity : Activity(), AppAdapter.TileListener {

    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))

    private lateinit var cfg: Config
    private var settingsRevision = 0L
    private var density = 1f
    private var rtlAppGrid = false
    private var advancedEffects = false
    private var pagedDock = false
    private var pagedFadeRangePx = 0f
    private var glassAccent = 0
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
    private lateinit var headerTint: HeaderTintController
    private lateinit var statsMonitor: SystemStatsMonitor

    private lateinit var heroShelf: HeroShelfController
    private lateinit var reorderController: ReorderController
    private lateinit var inputController: InputSourceController
    private lateinit var tileMenuController: TileMenuController
    private lateinit var cardPromptController: CardPromptController
    private lateinit var topBarController: TopBarController

    private lateinit var btnInputs: View
    private lateinit var btnWifi: TextView
    private lateinit var btnVpn: TextView
    private lateinit var btnSettings: View
    private lateinit var btnReorder: View
    private lateinit var btnLibraryTop: View
    private var poetryView: TextView? = null
    private var stats: TextView? = null

    private val ui = HomeStateMachine()
    private var openPopup: PopupWindow? = null
    private var appLibrary: AppLibraryDialog? = null
    private var pendingFocusScroll: RecyclerView.OnScrollListener? = null
    private var depthProgress = 0f
    private var depthSpring: SpringAnimation? = null

    private val revealRect = Rect()
    private val handler = AppExecutors.main()
    private val tileLoader = LatestTaskExecutor.on(AppExecutors.io())
    private val networkLoader = LatestTaskExecutor.on(AppExecutors.io())
    private val tileLoads = TileLoads()
    private val tileRefresh = TileRefresh()

    private val showIdleClock = Runnable { startActivity(Intent(this, ClockActivity::class.java)) }
    private val refreshNetwork = Runnable { updateWifiLabel() }
    private val markHealthyTask = Runnable { if (!isDestroyed && !isFinishing) SafeModeGuard.markHealthy(this) }
    private val releaseHiddenVideo = Runnable {
        if (ui.shouldReleaseHiddenMedia() && !isDestroyed) {
            wallpaperPlayer.releaseHiddenVideo()
            dockDecoration?.releaseGpuCaches()
            glass.releaseCache()
            backdropController.clearHeroArtCache()
        }
    }
    private val liveSettingsListener = object : SettingsLiveBridge.Listener {
        override fun onLiveSettingsChanged() = this@MainActivity.onLiveSettingsChanged()
        override fun onOverlayStateChanged(open: Boolean) {
            handler.post { if (!isDestroyed && !isFinishing) setOverlayDepth(open) }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var lastValidated = false
        override fun onAvailable(network: Network) = queueNetworkRefresh()
        override fun onLost(network: Network) = queueNetworkRefresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated != lastValidated) {
                lastValidated = validated
                if (::topBarController.isInitialized && topBarController.hasWifiNoInternetTint()) queueNetworkRefresh()
            }
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = queueNetworkRefresh()
        override fun onLost(network: Network) = queueNetworkRefresh()
    }

    private val inputCallback = object : TvInputManager.TvInputCallback() {
        override fun onInputAdded(inputId: String) { if (::inputController.isInitialized) inputController.updateInputsButton() }
        override fun onInputRemoved(inputId: String) { if (::inputController.isInitialized) inputController.updateInputsButton() }
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            if (!tileRefresh.onPackagesChanged()) return
            reloadApps(false)
            appLibrary?.refresh()
        }
    }

    private val timeFilter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (::topBarController.isInitialized) topBarController.updateClockVisibility()
        }
    }

    private val minuteTick = object : Runnable {
        override fun run() {
            topBarController.updateGreeting()
            backdropController.updateSky()
            wallpaperPlayer.update()
            handler.postDelayed(this, MINUTE_MS)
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
        idleClockMs = cfg.homeIdleClockMinutes * MINUTE_MS
        hiddenApps = HashSet(cfg.hiddenApps)

        root = findViewById<FrameLayout>(R.id.root).apply { background = null }
        desktopStage = findViewById(R.id.desktopStage)
        window.setBackgroundDrawable(null)

        val wallpaperContainer = findViewById<FrameLayout>(R.id.wallpaperContainer) ?: root
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? WallpaperPlayer.Retained
        wallpaperPlayer = WallpaperPlayer(this, wallpaperContainer, cfg, retained)

        glass = findViewById<GlassView>(R.id.glass).apply { setRadius(Config.cardCornerRadiusDp(cfg.cardCornerRadius) * density) }

        backdropController = BackdropController(
            this, handler, findViewById(R.id.sky), findViewById(R.id.ambient),
            findViewById(R.id.heroArt), findViewById(R.id.heroScrim), cfg
        )
        rtlAppGrid = resources.getBoolean(R.bool.rtl_app_grid)
        heroShelf = HeroShelfController(
            this, findViewById(R.id.hero), findViewById(R.id.heroName), findViewById(R.id.heroMeta),
            findViewById(R.id.heroDots), backdropController, cfg, density, heroDockGap, pagedDock, rtlAppGrid
        )

        initHeaderAndTopBar()
        initGridAndControllers()
        initWallpaperListeners()
        if (SafeModeGuard.isActive(this)) mountSafeModeBanner()
        registerSystemListeners()
        SettingsLiveBridge.register(liveSettingsListener)
        reconcileExternalConfigAsync()

        if (savedInstanceState == null && !openLauncherSettingsIfAsked(intent)) {
            inputController.openInputsIfAsked(intent) { setIntent(Intent(Intent.ACTION_MAIN)) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_LAST_FOCUSED, ui.lastFocused)
        outState.putString(STATE_LAST_FOCUSED_KEY, ui.lastFocusedKey)
    }

    /** Reconciles external SD-card config/wallpapers off the Main Thread after lock-free cold start. */
    private fun reconcileExternalConfigAsync() {
        Config.preloadAsync(this) { externalCfg ->
            handler.post {
                if (isDestroyed || isFinishing) return@post
                val currentRev = settingsRevision()
                val diff = SettingsDiff.compare(cfg, externalCfg)
                when (diff.action) {
                    SettingsDiff.Action.NONE -> Unit
                    SettingsDiff.Action.HOT_RELOAD -> applyHotReloadSettings(externalCfg, diff, currentRev)
                    SettingsDiff.Action.RECREATE -> {
                        settingsRevision = currentRev
                        recreate()
                    }
                }
            }
        }
    }

    private val depthOpenTask = Runnable { startOverlayDepthSpring(true) }

    private fun setOverlayDepth(open: Boolean) {
        if (!::desktopStage.isInitialized) return
        handler.removeCallbacks(depthOpenTask)
        if (!open) {
            startOverlayDepthSpring(false)
            return
        }
        // Stagger cleanly after the 5-frame drawer slide so MainActivity and Settings never contend on the same RenderThread VSync.
        if (cfg.animations && !cfg.reducedMotion && ValueAnimator.areAnimatorsEnabled()) {
            handler.postDelayed(depthOpenTask, 240L)
        } else {
            startOverlayDepthSpring(true)
        }
    }

    private fun startOverlayDepthSpring(open: Boolean) {
        if (!::desktopStage.isInitialized || isDestroyed || isFinishing) return
        if (open && !SettingsLiveBridge.isOverlayOpen()) return
        val target = if (open && cfg.animations && !cfg.reducedMotion) 1f else 0f
        desktopStage.pivotX = desktopStage.width * (if (rtlAppGrid) 0.72f else 0.28f)
        desktopStage.pivotY = desktopStage.height * 0.5f
        if (!cfg.animations || cfg.reducedMotion || !ValueAnimator.areAnimatorsEnabled()) {
            depthSpring?.cancel()
            applyDepthPushback(target)
            return
        }
        val spring = depthSpring ?: SpringAnimation(this, DEPTH_PROP).also { Motion.configureDepthPushback(it); depthSpring = it }
        spring.animateToFinalPosition(target)
    }

    internal fun applyDepthPushback(progress: Float) {
        depthProgress = progress
        if (!::desktopStage.isInitialized) return
        val s = Motion.depthScale(progress)
        val shiftX = Motion.depthShiftPx(progress, density, rtlAppGrid)
        desktopStage.scaleX = s
        desktopStage.scaleY = s
        desktopStage.translationX = shiftX
    }

    private fun initHeaderAndTopBar() {
        val greeting = findViewById<TextView>(R.id.greeting)
        val poetry = findViewById<TextView>(R.id.poetry).also { poetryView = it }
        val clockView = findViewById<SculptedClock>(R.id.clock).apply {
            setMotionEnabled(cfg.animations && !cfg.reducedMotion)
            setTinted(!cfg.headerWhite)
        }
        val clockBlock = findViewById<View>(R.id.leftBlock)
        val clockDivider = findViewById<View>(R.id.clockDivider)
        val dateView = findViewById<TextView>(R.id.date)
        val lunarDate = findViewById<TextView>(R.id.lunarDate)

        val (gCol, pCol, lCol) = intArrayOf(
            greeting.currentTextColor, poetry.currentTextColor, lunarDate.currentTextColor
        )
        if (!cfg.showGreeting) greeting.visibility = View.GONE
        if (cfg.headerWhite) {
            dateView.setTextColor(Color.WHITE); clockDivider.setBackgroundColor(Color.WHITE); poetry.setTextColor(Color.WHITE)
        }
        if (cfg.lunarDate) lunarDate.visibility = View.VISIBLE
        if (cfg.dateBelowClock) moveDateBelowClock()

        headerTint = HeaderTintController(
            clockView, greeting, poetry, clockDivider, dateView, lunarDate,
            cfg.headerWhite, cfg.lunarDate, gCol, pCol, lCol
        )
        stats = findViewById(R.id.stats)
        statsMonitor = SystemStatsMonitor(this) { line ->
            if (cfg.showStats && stats != null && !line.contentEquals(stats!!.text)) stats!!.text = line
        }

        btnInputs = findViewById(R.id.btnInputs)
        btnWifi = findViewById(R.id.btnWifi)
        btnVpn = findViewById(R.id.btnVpn)
        btnSettings = findViewById(R.id.btnSettings)
        btnReorder = findViewById(R.id.btnReorder)
        btnLibraryTop = findViewById(R.id.btnLibraryTop)
        val topButtons = findViewById<LinearLayout>(R.id.topButtons)

        topBarController = TopBarController(
            this, handler, object : TopBarController.Host {
                override fun open(intent: Intent) = this@MainActivity.open(intent)
                override fun openLibraryFromVpnPill() { onLibraryRequested(); ui.libraryReturn = HomeStateMachine.LibraryReturn.VPN_PILL }
            }, cfg, density, clockBlock, greeting, lunarDate,
            btnInputs, btnWifi, btnVpn, btnSettings, topButtons, headerTint
        )

        btnInputs.setOnClickListener { inputController.showInputs() }
        btnWifi.setOnClickListener { topBarController.openNetworkPill() }
        btnVpn.setOnClickListener { topBarController.openVpnPill() }
        btnWifi.setOnLongClickListener { open(SystemSettings.intent(this, Settings.ACTION_WIFI_SETTINGS)); true }

        val settingsText = btnSettings as TextView
        if (cfg.launcherSettingsButton) {
            settingsText.setText(R.string.launcher_settings)
            settingsText.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_home_settings_pill, 0, 0, 0)
        }
        btnSettings.setOnClickListener { if (cfg.launcherSettingsButton) openLauncherSettings() else tileMenuController.showSettingsMenu() }
        btnSettings.setOnLongClickListener { tileMenuController.showSettingsMenu(); true }
        btnReorder.setOnClickListener { reorderController.toggleReorder() }
        btnReorder.visibility = if (cfg.reorderButton) View.VISIBLE else View.GONE
        if (!cfg.showNetworkPill) btnWifi.visibility = View.GONE
        btnLibraryTop.setOnClickListener { onLibraryRequested(); ui.libraryReturn = HomeStateMachine.LibraryReturn.TOP_BAR }
        btnLibraryTop.visibility = if (cfg.libraryButton && cfg.appLibrary) View.VISIBLE else View.GONE

        if (cfg.topMenu) {
            btnInputs.visibility = View.GONE; btnWifi.visibility = View.GONE
            settingsText.setText(R.string.settings)
            settingsText.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_settings, 0, 0, 0)
            if (!cfg.iconOnlyButtons) topBarController.makeIconOnly(settingsText)
            btnSettings.setOnClickListener { tileMenuController.showTopMenu() }
            (greeting.layoutParams as RelativeLayout.LayoutParams).apply {
                removeRule(RelativeLayout.ALIGN_START); addRule(RelativeLayout.ALIGN_PARENT_END); marginStart = 0
                greeting.layoutParams = this
            }
            (topButtons.layoutParams as RelativeLayout.LayoutParams).apply {
                addRule(RelativeLayout.BELOW, R.id.greeting); bottomMargin = 0; topButtons.layoutParams = this
            }
            topButtons.gravity = Gravity.CENTER_VERTICAL
        }
        if (cfg.iconOnlyButtons) {
            if (cfg.wifiLabelWidth > 0) btnWifi.maxWidth = Math.round(cfg.wifiLabelWidth * density)
            else topBarController.makeIconOnly(btnWifi)
            topBarController.makeIconOnly(settingsText)
        }
        if (cfg.iconOnlyInputs) topBarController.makeIconOnly(btnInputs as TextView)

        val rtlMenuBar = resources.getBoolean(R.bool.rtl_menu_bar)
        val pillKeys = View.OnKeyListener { v, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (cfg.animations) Motion.edgeBump(v, 0, -1, cfg.reducedMotion)
                return@OnKeyListener true
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusTile(if (cfg.singleRow) ui.lastFocused else ui.lastFocused % ui.columns); return@OnKeyListener true
            }
            val first = if (btnInputs.visibility == View.VISIBLE) R.id.btnInputs else topBarController.firstTopButton().id
            val left = if (rtlMenuBar) R.id.btnSettings else first
            val right = if (rtlMenuBar) first else R.id.btnSettings
            val hitLeft = code == KeyEvent.KEYCODE_DPAD_LEFT && v.id == left
            val hitRight = code == KeyEvent.KEYCODE_DPAD_RIGHT && v.id == right
            if (hitLeft || hitRight) {
                if (cfg.animations) Motion.edgeBump(v, if (hitLeft) -1 else 1, 0, cfg.reducedMotion)
                return@OnKeyListener true
            }
            false
        }
        listOf(btnInputs, btnWifi, btnVpn, btnSettings, btnReorder, btnLibraryTop).forEach { it.setOnKeyListener(pillKeys) }
        topBarController.addTopBarAppsAsync(cfg.topBarApps, cfg.launchActions, pillKeys)

        FocusMotion.install(window.decorView)
    }

    private fun initWallpaperListeners() {
        wallpaperPlayer.setColorListener { accent ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::headerTint.isInitialized) {
                    applyDynamicHeaderColor(accent, cfg.animations && !cfg.reducedMotion)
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
                    applyAppHeaderAccent(adapter.ambientColorAt(focusPos))
                } else if (mediaActive) {
                    applyDynamicHeaderColor(0, cfg.animations && !cfg.reducedMotion)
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
            addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(v: View) {
                    val pos = getChildAdapterPosition(v)
                    if (pagedDock) applyPagedRowTransform(v, pos, paddingTop + (6 * density).toInt())
                    else if (::reorderController.isInitialized) v.alpha = reorderController.tileAlpha(pos)
                }
                override fun onChildViewDetachedFromWindow(v: View) = Unit
            })
        }
        focusHighlight = FocusHighlight(desktopStage, grid, glass, cfg)
        if (pagedDock) {
            grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = updatePagedRowAlpha()
            })
        }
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
        attachGridPaddingCalculator()

        reorderController = ReorderController(this, adapter, object : ReorderController.Host {
            override fun focusedTilePosition() = this@MainActivity.focusedTilePosition()
            override fun currentFocus() = currentFocus
            override fun isGridFocused() = grid.hasFocus()
            override fun lastFocused() = ui.lastFocused
            override fun focusTile(position: Int) = this@MainActivity.focusTile(position)
            override fun refocusAfterLayout(position: Int) = this@MainActivity.refocusAfterLayout(position)
            override fun keepScroll(change: Runnable) = this@MainActivity.keepScroll(change)
            override fun dimOthers() = this@MainActivity.dimOthers()
            override fun onLibraryRequested() = this@MainActivity.onLibraryRequested()
            override fun setReorderVisuals(active: Boolean) {
                glass.setAccent(if (active) ReorderController.REORDER_ACCENT else 0)
                btnReorder.isActivated = active
            }
        }, cfg, rtlAppGrid)

        inputController = InputSourceController(this, object : InputSourceController.Host {
            override fun root() = root
            override fun anchor(underGear: Boolean) = if (underGear) btnSettings else btnInputs
            override fun glassPopup(panel: View, width: Int) = this@MainActivity.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = this@MainActivity.dropIn(popup, panel, anchor, gravity)
            override fun addSeparator(rows: LinearLayout) = this@MainActivity.addSeparator(rows)
            override fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) =
                this@MainActivity.addInputRow(rows, popup, iconRes, title, state, action)
            override fun open(intent: Intent) = this@MainActivity.open(intent)
            override fun setInputsPillVisible(visible: Boolean) { btnInputs.visibility = if (visible) View.VISIBLE else View.GONE }
        }, cfg, density).also { it.applyViewInputsHandler(cfg.handleViewInputs) }

        cardPromptController = CardPromptController(this, object : CardPromptController.Host {
            override fun root() = root
            override fun settingsAnchor() = btnSettings
            override fun glassPopup(panel: View, width: Int) = this@MainActivity.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = this@MainActivity.dropIn(popup, panel, anchor, gravity)
            override fun reloadApps(animate: Boolean) = this@MainActivity.reloadApps(animate)
            override fun restoreFocus() = this@MainActivity.restoreFocus()
        }, cfg, density)

        tileMenuController = TileMenuController(this, adapter, object : TileMenuController.Host {
            override fun root() = root
            override fun settingsAnchor() = btnSettings
            override fun currentNetworkLabel() = topBarController.currentNetworkLabel()
            override fun glassPopup(panel: View, width: Int) = this@MainActivity.glassPopup(panel, width)
            override fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) = this@MainActivity.dropIn(popup, panel, anchor, gravity)
            override fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) =
                this@MainActivity.addInputRow(rows, popup, iconRes, title, state, action)
            override fun openLauncherSettings() = this@MainActivity.openLauncherSettings()
            override fun open(intent: Intent) = this@MainActivity.open(intent)
            override fun showInputs() = inputController.showInputs()
            override fun showModuleCards() = cardPromptController.showModuleCards()
            override fun hasModuleCards() = cardPromptController.hasModuleCardsAvailable()
            override fun toggleReorder() = reorderController.toggleReorder()
            override fun startDockEdit() = reorderController.startDockEdit()
            override fun startDockEditFor(key: String, inDock: Boolean) = reorderController.startDockEditFor(key, inDock)
            override fun beginReorderAndPickUp(key: String): Boolean {
                if (!reorderController.beginReorder()) return false
                val at = adapter.positionOf(key).takeIf { it >= 0 } ?: return false
                focusTile(at); reorderController.pickUp(at); return true
            }
            override fun reloadApps(animate: Boolean) = this@MainActivity.reloadApps(animate)
            override fun openNetworkPill() = topBarController.openNetworkPill()
        }, cfg, density, inputController.showInputsMenuRow())

        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newF ->
            if (newF == null || newF.id != R.id.card) {
                focusHighlight.hide(true)
                heroShelf.hideHero(cfg.animations, cfg.reducedMotion)
                dockDecoration?.focus(-1, false, cfg.animations && !cfg.reducedMotion)
            }
        }
    }

    private fun attachGridPaddingCalculator() {
        grid.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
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

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerLocalReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
    }

    private fun registerSystemListeners() {
        registerLocalReceiver(packageReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
        })
        (getSystemService(TV_INPUT_SERVICE) as? TvInputManager)?.registerCallback(inputCallback, handler)
        getSystemService(ConnectivityManager::class.java)?.let { cm ->
            cm.registerDefaultNetworkCallback(networkCallback)
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                vpnCallback
            )
        }
    }

    private fun queueNetworkRefresh() { handler.removeCallbacks(refreshNetwork); handler.postDelayed(refreshNetwork, 80) }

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
        appLibrary?.close(); cancelPendingFocusScroll()
        ui.onHomeIntent(if (adapter.itemCount > 0) adapter.keyAt(0) else null)
        (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(0, 0)
        if (ui.isStopped) tileRefresh.onHomeAgain() else grid.post { focusTile(0) }
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(releaseHiddenVideo)
        ui.onStart()
        registerLocalReceiver(timeReceiver, timeFilter)
        topBarController.updateClockVisibility(); tileRefresh.onStart()
    }

    override fun onResume() {
        super.onResume()
        Motion.syncDisplayRefreshRate(this)
        if (!SettingsLiveBridge.isOverlayOpen() && depthProgress > 0.001f) setOverlayDepth(false)
        val currentRev = settingsRevision()
        if (Config.settingsChanged(settingsRevision, currentRev)) {
            val nextCfg = Config.cached(this) ?: Config.fastForColdStart(this)
            val diff = SettingsDiff.compare(cfg, nextCfg)
            if (diff.action == SettingsDiff.Action.RECREATE) { recreate(); return }
            applyHotReloadSettings(nextCfg, diff, currentRev)
            if (diff.action == SettingsDiff.Action.NONE) reloadApps(false)
        }
        ui.onResume()
        backdropController.onResume(); restartIdleClock(); cardPromptController.onResume()
        if (grid.adapter == null) grid.adapter = adapter
        when (tileRefresh.onResume(packagesChangedSinceRebuild())) {
            TileRefresh.Action.REBUILD -> { ui.onTilesLoading(); reloadApps(true) }
            TileRefresh.Action.REFOCUS -> { ui.onTilesLoading(); reloadApps(true, rebuild = false, entrance = false) }
            TileRefresh.Action.NOTHING -> Unit
        }
        if (openLiveTvAfterBoot()) return
        topBarController.updateGreeting(); refreshPoetry()
        if (ui.pillsShown) refreshPillsAfterNextDraw()
        else { updateWifiLabel(); inputController.updateInputsButton(); ui.pillsShown = true }
        if (cfg.showStats) { stats?.visibility = View.VISIBLE; statsMonitor.start() }
        backdropController.updateSky(); wallpaperPlayer.start(); refreshFocusedArtwork()
        handler.postDelayed(minuteTick, MINUTE_MS)
    }

    private fun onLiveSettingsChanged() {
        if (isDestroyed || isFinishing) return
        if (Looper.myLooper() != Looper.getMainLooper()) { handler.post(::onLiveSettingsChanged); return }
        // Fast 0-disk-I/O live visual preview from RAM-cached SharedPreferences (eliminates 30-50ms slider stalls).
        val prefs = getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE)
        if (prefs.contains("dock_opacity")) {
            dockDecoration?.setOpacity(prefs.getInt("dock_opacity", cfg.dockOpacity))
        }
        if (prefs.contains("card_corner_radius")) {
            val rDp = Config.cardCornerRadiusDp(prefs.getInt("card_corner_radius", cfg.cardCornerRadius))
            glass.setRadius(rDp * density)
            focusHighlight.setCornerRadius(rDp)
            dockDecoration?.setCardCornerRadius(rDp)
            if (::adapter.isInitialized) adapter.setCardCornerRadius(rDp)
        }
        if (prefs.contains(Config.KEY_ICON_STYLE) && ::adapter.isInitialized) {
            val st = prefs.getInt(Config.KEY_ICON_STYLE, cfg.iconStyle)
            if (st != adapter.currentGlobalIconStyle()) {
                adapter.setGlobalIconStyle(st)
                reloadApps(false)
            }
        }
        val seq = ++ui.liveSettingsSeq
        val app = applicationContext
        AppExecutors.io().execute {
            val currentRev = prefs.getLong(Config.SETTINGS_REVISION_KEY, 0)
            val nextCfg = Config.load(app)
            handler.post {
                if (isDestroyed || isFinishing || seq != ui.liveSettingsSeq) return@post
                val diff = SettingsDiff.compare(cfg, nextCfg)
                if (diff.action == SettingsDiff.Action.HOT_RELOAD) applyHotReloadSettings(nextCfg, diff, currentRev)
                else if (diff.action == SettingsDiff.Action.RECREATE) applyVisualDelta(nextCfg, true, true, true)
            }
        }
    }

    private fun applyVisualDelta(nextCfg: Config, dock: Boolean, radius: Boolean, wallpaper: Boolean) {
        if (dock) dockDecoration?.setOpacity(nextCfg.dockOpacity)
        if (radius) {
            val rDp = Config.cardCornerRadiusDp(nextCfg.cardCornerRadius)
            glass.setRadius(rDp * density)
            focusHighlight.setCornerRadius(rDp)
            dockDecoration?.setCardCornerRadius(rDp)
            adapter.setCardCornerRadius(rDp)
        }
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
        if (diff.dockOpacityChanged) dockDecoration?.setOpacity(nextCfg.dockOpacity)
        if (diff.cardCornerRadiusChanged) {
            val rDp = Config.cardCornerRadiusDp(nextCfg.cardCornerRadius)
            glass.setRadius(rDp * density)
            focusHighlight.setCornerRadius(rDp)
            dockDecoration?.setCardCornerRadius(rDp)
            adapter.setCardCornerRadius(rDp)
        }
        if (diff.iconStyleChanged) {
            adapter.setGlobalIconStyle(nextCfg.iconStyle)
            reloadApps(false)
        }
        if (diff.wallpaperChanged) wallpaperPlayer.reloadConfig(nextCfg, sourceChanged)
    }

    private fun settingsRevision(): Long =
        getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE).getLong(Config.SETTINGS_REVISION_KEY, 0)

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

    private fun reloadApps(animate: Boolean, rebuild: Boolean = true, entrance: Boolean = true) {
        if (!rebuild) { presentTiles(null, animate, entrance); return }
        if (reorderController.isReordering()) reorderController.endReorder()
        ui.onTilesLoading()
        val req = tileLoads.start(animate, entrance)
        val since = ui.packageSequence
        val needOrder = !ui.orderLoaded
        val orderFile = if (needOrder) Order.file(applicationContext) else null
        tileLoader.executeLatest {
            try {
                val loadedOrder = if (needOrder) Order.load(orderFile!!) else null
                val seq = packageManager.getChangedPackages(since)?.sequenceNumber ?: since
                val leanback = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)
                val discovered = if (cfg.moduleCards) CardFeature.run({
                    Cards.discover(this, hiddenApps, { Cards.load(Cards.storeFile(this)) }, leanback)
                }, emptyList()) else emptyList()
                val shown = if (discovered.isEmpty()) emptyList() else CardFeature.run({ Cards.shown(discovered) }, emptyList())
                val snapshot = adapter.prepare(shown, leanback)
                handler.post {
                    val pres = tileLoads.finish(req) ?: return@post
                    if (isDestroyed) return@post
                    if (needOrder) { ui.orderLoaded = true; adapter.setSavedOrder(Order.ranks(loadedOrder, cfg.dockApps), Order.docked(loadedOrder, cfg.dockApps)) }
                    cardPromptController.setCards(discovered); ui.packageSequence = seq
                    presentTiles(snapshot, pres.focus, pres.entrance)
                }
            } catch (e: RuntimeException) {
                handler.post {
                    if (tileLoads.finish(req) == null || isDestroyed) return@post
                    tileRefresh.invalidate(); ui.onTilesLoadFailed(adapter.appCount() > 0)
                    AuraLog.w("Aura.Tiles", "Unable to refresh applications", e)
                }
            }
        }
    }

    private fun presentTiles(snapshot: AppAdapter.Snapshot?, animate: Boolean, entrance: Boolean) {
        if (snapshot != null && reorderController.isReordering()) reorderController.endReorder()
        cancelPendingFocusScroll()
        val footer = grid.findViewHolderForAdapterPosition(adapter.appCount())
        val restoreLibrary = !ui.isHomeFocusPending && adapter.isLibraryAt(adapter.appCount())
            && footer?.itemView?.findViewById<View>(R.id.btnLibrary)?.hasFocus() == true
        val returnKey = ui.lastFocusedKey; val returnSlot = ui.lastFocused
        val restoreFocus = appLibrary == null && (animate || grid.hasFocus())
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
                grid.post(::updatePagedRowAlpha)
            }
        }
        if (animate && entrance && cfg.animations && !cfg.reducedMotion) {
            grid.scheduleLayoutAnimation()
            if (snapshot == null) grid.invalidate()
        }
        if (restoreFocus) {
            if (restoreLibrary) grid.post(::focusLibrary) else restoreFocus()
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
            runCatching { reportFullyDrawn() }
            handler.removeCallbacks(markHealthyTask)
            handler.postDelayed(markHealthyTask, SafeModeGuard.HEALTHY_SETTLE_MS)
        }
        startPendingSettingsReorder()
        cardPromptController.showCardPrompt(ui.tilesReady, hasWindowFocus(), reorderController.isReordering())
    }

    private fun packagesChangedSinceRebuild(): Boolean =
        packageManager.getChangedPackages(ui.packageSequence)?.packageNames?.isNotEmpty() == true

    private fun restoreFocus() {
        val returnKey = ui.lastFocusedKey
        grid.post {
            if (!ui.canRestoreFocus() || isDestroyed) return@post
            when (val target = ui.resolveRestoreTarget(adapter.positionOf(returnKey))) {
                HomeStateMachine.RestoreTarget.HomeFirst -> focusTile(0)
                HomeStateMachine.RestoreTarget.LibraryFooter -> focusLibrary()
                is HomeStateMachine.RestoreTarget.Tile -> focusTile(target.position)
            }
            markTilesReady()
        }
    }

    override fun onUserInteraction() { super.onUserInteraction(); restartIdleClock() }
    private fun restartIdleClock() { root.removeCallbacks(showIdleClock); if (idleClockMs > 0) root.postDelayed(showIdleClock, idleClockMs) }

    override fun onPause() {
        super.onPause()
        ui.onPause()
        handler.removeCallbacks(markHealthyTask)
        handler.removeCallbacks(refreshNetwork); networkLoader.cancelPending()
        root.removeCallbacks(showIdleClock); reorderController.endReorder()
        wallpaperPlayer.stop(); adapter.settleTileMotion(); dockDecoration?.settle(); focusHighlight.settle()
        backdropController.onPause(); headerTint.finishAnimation()
        poetryView?.apply { animate().cancel(); alpha = 1f; translationY = 0f }
        heroShelf.onPause(); handler.removeCallbacks(minuteTick)
        statsMonitor.stop(); if (!cfg.showStats) stats?.visibility = View.GONE
        cancelPendingFocusScroll(); cardPromptController.onPause()
        appLibrary?.close(); openPopup?.dismiss()
    }

    override fun onStop() {
        super.onStop()
        ui.onStop(); unregisterReceiver(timeReceiver); topBarController.onStop()
        if (tileLoads.cancel()) tileRefresh.invalidate()
        tileLoader.cancelPending(); tileRefresh.onStop()
        handler.postDelayed(releaseHiddenVideo, 30_000)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!MemoryTrimPolicy.shouldRelease(level, ui.isStarted)) return
        tileLoads.cancel(); tileLoader.cancelPending(); adapter.clear()
        grid.adapter = null; grid.recycledViewPool.clear()
        AppCustomizationManager.getInstance(this).clearImageCache()
        backdropController.clearHeroArtCache(); dockDecoration?.releaseGpuCaches(); glass.releaseCache()
        wallpaperPlayer.releaseForMemoryPressure()
        tileRefresh.invalidate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            val anim = cfg.animations && !SettingsLiveBridge.isOverlayOpen()
            heroShelf.hideHero(anim, cfg.reducedMotion)
            return
        }
        grid.post {
            if (!hasWindowFocus() || isFinishing || !ui.tilesReady || appLibrary != null) return@post
            val focused = currentFocus
            if (focused != null && focused.id == R.id.card) {
                val slot = grid.findContainingViewHolder(focused)?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                if (slot in 0 until adapter.appCount()) onTileFocused(slot, focused)
                return@post
            }
            if (!grid.isFocused) return@post
            val pos = adapter.positionOf(ui.lastFocusedKey).let { if (it >= 0) it else ui.lastFocused }
            if (cfg.dockRow && !cfg.singleRow && pos in 0 until ui.columns) {
                (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(0, 0)
            }
            if (!grid.isInTouchMode) focusTile(pos)
        }
        startPendingSettingsReorder()
        if (ui.isLibraryFocusPending && appLibrary == null) focusLibrary()
        cardPromptController.showCardPrompt(ui.tilesReady, hasWindowFocus(), reorderController.isReordering())
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any? = wallpaperPlayer.retainImageForRecreation()

    override fun onDestroy() {
        ui.onDestroy()
        SettingsLiveBridge.unregister(liveSettingsListener)
        depthSpring?.cancel()
        super.onDestroy()
        runCatching { unregisterReceiver(packageReceiver) }
        wallpaperPlayer.close(); focusHighlight.close(); dockDecoration?.releaseGpuCaches(); glass.releaseCache(); tileLoads.cancel()
        tileLoader.shutdownNow(); networkLoader.shutdownNow(); inputController.close()
        adapter.close(); backdropController.onDestroy(); statsMonitor.stop()
        headerTint.finishAnimation(); handler.removeCallbacksAndMessages(null)
        runCatching { (getSystemService(TV_INPUT_SERVICE) as? TvInputManager)?.unregisterCallback(inputCallback) }
        getSystemService(ConnectivityManager::class.java)?.let { cm ->
            runCatching { cm.unregisterNetworkCallback(networkCallback); cm.unregisterNetworkCallback(vpnCallback) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode >= 1000 && RemoteKeys.handle(this, event, homeAppKeys[event.keyCode], null)) return true
        if (event.keyCode in cfg.settingsKeycodes) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                open(if (cfg.settingsKeyPanel) Intent(this, QuickSettingsActivity::class.java) else SystemSettings.intent(this, Settings.ACTION_SETTINGS))
            }
            return true
        }
        if (cfg.tileMenu && !reorderController.isReordering() && openPopup == null
            && !cardPromptController.hasActivePrompt() && event.keyCode == KeyEvent.KEYCODE_MENU
        ) {
            val pos = focusedTilePosition()
            if (pos in 0 until adapter.appCount() && packageName != adapter.packageAt(pos)) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) currentFocus?.let { onTileLongPress(pos, it) }
                return true
            }
        }
        if (reorderController.isReordering() && reorderController.dispatchKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun focusedTilePosition(): Int {
        val f = currentFocus ?: return -1
        if (f.id != R.id.card) return -1
        val parent = f.parent as? View ?: return -1
        return grid.getChildAdapterPosition(parent)
    }

    private fun dimOthers() {
        val dockTop = if (pagedDock) grid.paddingTop + (6 * density).toInt() else 0
        for (i in 0 until grid.childCount) {
            val item = grid.getChildAt(i); val pos = grid.getChildAdapterPosition(item)
            if (pagedDock) applyPagedRowTransform(item, pos, dockTop) else item.alpha = reorderController.tileAlpha(pos)
        }
    }

    private fun applyPagedRowTransform(item: View, pos: Int, dockTop: Int) {
        val targetAlpha = reorderController.tileAlpha(pos) * GridViewport.pagedRowAlpha(item.top, dockTop, pagedFadeRangePx)
        val targetScale = GridViewport.pagedRowScale(item.top, dockTop, pagedFadeRangePx)
        if (abs(item.alpha - targetAlpha) > 0.005f) item.alpha = targetAlpha
        if (abs(item.scaleX - targetScale) > 0.002f) item.scaleX = targetScale
        if (abs(item.scaleY - targetScale) > 0.002f) item.scaleY = targetScale
    }

    private fun updatePagedRowAlpha() {
        if (!pagedDock || pagedFadeRangePx <= 0f) return
        val dockTop = grid.paddingTop + (6 * density).toInt()
        for (i in 0 until grid.childCount) {
            val item = grid.getChildAt(i)
            applyPagedRowTransform(item, grid.getChildAdapterPosition(item), dockTop)
        }
    }

    private fun keepScroll(change: Runnable) {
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

    private fun refocusAfterLayout(pos: Int) {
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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = Unit

    // ---- TileListener ----

    override fun onLibraryRequested() {
        appLibrary?.close(); openPopup?.dismiss()
        ui.onLibraryOpened(HomeStateMachine.LibraryReturn.FOOTER)
        val dialog = AppLibraryDialog(
            this, cfg.animations, cfg.reducedMotion, cfg.appLibrarySelection, cfg.libraryOkOpens,
            adapter::containsPackage, { reloadApps(false) }
        ) {
            appLibrary = null; openPopup = null
            val ret = ui.onLibraryClosed()
            if (ret == HomeStateMachine.LibraryReturn.TOP_BAR) { btnLibraryTop.requestFocus(); return@AppLibraryDialog }
            if (ret == HomeStateMachine.LibraryReturn.VPN_PILL && btnVpn.visibility == View.VISIBLE) { btnVpn.requestFocus(); return@AppLibraryDialog }
            grid.post { if (ui.isLibraryFocusPending && appLibrary == null && hasWindowFocus() && !isFinishing) focusLibrary() }
        }
        appLibrary = dialog; openPopup = dialog.popup; dialog.show()
    }

    override fun onTileFocused(position: Int, card: View) {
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
                cfg.animations, cfg.reducedMotion, advancedEffects, ui.isResumed, ui.lastFocusedKey, ::applyAppHeaderAccent
            )
        } else {
            heroShelf.showGlowOnly(position, adapter, cfg.animations, cfg.reducedMotion)
            val pad = Math.round(6f * density)
            revealRect.set(0, -pad * 2, item.width, item.height + pad)
            grid.requestChildRectangleOnScreen(item, revealRect, cfg.reducedMotion)
        }
    }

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

    private fun bumpTileEdge(position: Int, dirX: Int, dirY: Int) {
        adapter.bumpTile(position, dirX, dirY)
        focusHighlight.bump(dirX, dirY)
    }

    override fun onTileVerticalKey(position: Int, keyCode: Int): Boolean {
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
        grid.playSoundEffect(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) SoundEffectConstants.NAVIGATION_UP else SoundEffectConstants.NAVIGATION_DOWN)
        return true
    }

    override fun onLibraryFocused() {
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

    override fun onLibraryUp() {
        if (adapter.appCount() == 0) { topBarController.firstTopButton().requestFocus(); return }
        val lastRow = ((adapter.appCount() - 1) / ui.columns) * ui.columns
        focusTile(minOf(lastRow + ui.lastFocused % ui.columns, adapter.appCount() - 1))
    }

    // ---- Helpers ----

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
            onTileFocused(pos, card)
        }
    }

    private fun applyAppHeaderAccent(color: Int) {
        if (color != 0) applyDynamicHeaderColor(ColorEngine.tuneAccentForHeader(color), cfg.animations && !cfg.reducedMotion)
    }

    private fun applyDynamicHeaderColor(accent: Int, animate: Boolean) {
        headerTint.apply(accent, animate && ui.isResumed)
        GlassSurface.updateAccent(accent)
    }

    private fun refreshPoetry() {
        PoetryCatalog.nextLine(this) { line ->
            if (!isDestroyed) poetryView?.let { Motion.revealVerse(it, line, cfg.animations && ui.isResumed, cfg.reducedMotion) }
        }
    }

    private fun refreshPillsAfterNextDraw() {
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                handler.post { if (!isDestroyed) { updateWifiLabel(); inputController.updateInputsButton() } }
                return true
            }
        })
        root.invalidate()
    }

    private fun updateWifiLabel() {
        if (!ui.canApplyLiveUi() || isDestroyed) return
        val req = ++ui.networkRequest; val app = applicationContext
        networkLoader.executeLatest {
            val status = NetworkStatus.read(app)
            handler.post { if (ui.canApplyLiveUi() && !isDestroyed && req == ui.networkRequest) topBarController.applyNetworkStatus(status) }
        }
    }

    private fun moveDateBelowClock() {
        val column = findViewById<View>(R.id.date).parent as View
        val clockRow = findViewById<View>(R.id.clock).parent as View
        val clockColumn = clockRow.parent as LinearLayout
        (column.parent as ViewGroup).removeView(column)
        findViewById<View>(R.id.clockDivider).visibility = View.GONE
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Math.round(4 * density)
            if (resources.getBoolean(R.bool.rtl_menu_bar)) {
                gravity = Gravity.RIGHT
                (clockRow.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.RIGHT
            }
        }
        clockColumn.addView(column, clockColumn.indexOfChild(clockRow) + 1, lp)
    }

    private fun openLiveTvAfterBoot(): Boolean {
        val app = if (cfg.openOnStartChoice) getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE).getString(OpenOnStart.KEY, "").orEmpty() else ""
        if (!cfg.bootToLiveTv && app.isEmpty()) return false
        val boot = OpenOnStart.boot(this)
        val prefs = getSharedPreferences(OpenOnStart.BOOT_PREFS, MODE_PRIVATE)
        val target = if (cfg.bootToLiveTv) cfg.liveTvPackage else app
        if (!OpenOnStart.due(boot, prefs.getInt(OpenOnStart.BOOT_KEY, -1), target, packageName)) return false
        prefs.edit().putInt(OpenOnStart.BOOT_KEY, boot).apply()
        val launch = (if (cfg.bootToLiveTv) inputController.liveTvIntent() else OpenOnStart.intent(packageManager, app)) ?: return false
        open(launch); return true
    }

    private fun scrollAndFocus(position: Int, onArrived: () -> Unit) {
        if (!cfg.animations) { grid.scrollToPosition(position); grid.post(onArrived); return }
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

    private fun focusLibrary() {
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
            if (appLibrary != null || !hasWindowFocus()) return@scrollAndFocus
            val footer = grid.findViewHolderForAdapterPosition(adapter.appCount())
            if (footer != null && adapter.isLibraryAt(adapter.appCount())
                && footer.itemView.findViewById<View>(R.id.btnLibrary).requestFocus()
            ) ui.clearLibraryFocusPending()
        }
    }

    private fun cancelPendingFocusScroll() {
        pendingFocusScroll?.let { grid.removeOnScrollListener(it); pendingFocusScroll = null; grid.stopScroll() }
    }

    private fun focusTile(position: Int) {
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

    private fun glassPopup(panel: View, width: Int): PopupWindow {
        GlassSurface.apply(panel, false); FocusMotion.install(panel)
        return PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true; animationStyle = 0; elevation = 0f
            setOnDismissListener { if (openPopup === this) openPopup = null; AppAdapter.recordModalDismiss() }
            openPopup = this
        }
    }

    private fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) {
        popup.showAsDropDown(anchor, 0, (10 * density).toInt(), gravity)
        Motion.revealPopup(panel, -8 * density, 0f, cfg.reducedMotion)
    }

    private fun addSeparator(rows: LinearLayout) {
        val m = (6 * density).toInt(); val h = (12 * density).toInt()
        rows.addView(View(this).apply { setBackgroundColor(0x1FFFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, density.toInt()).apply { setMargins(h, m, h, m) })
    }

    private fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) {
        val row = layoutInflater.inflate(R.layout.item_input, rows, false).apply {
            findViewById<ImageView>(R.id.icon).setImageResource(iconRes)
            findViewById<TextView>(R.id.title).text = title
            val status = findViewById<TextView>(R.id.status)
            val dot = findViewById<View>(R.id.dot)
            when (state) {
                TvInputManager.INPUT_STATE_CONNECTED -> { status.setText(R.string.connected); dot.visibility = View.VISIBLE }
                TvInputManager.INPUT_STATE_DISCONNECTED -> { status.setText(R.string.not_connected); dot.visibility = View.GONE }
                else -> { status.visibility = View.GONE; dot.visibility = View.GONE }
            }
            setOnClickListener { popup.dismiss(); action.run() }
        }
        rows.addView(row)
    }

    private fun mountSafeModeBanner() {
        val pill = TextView(this).apply {
            setText(R.string.safe_mode_banner)
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setBackgroundColor(0xD9B45309.toInt())
            val px = (16 * density).toInt(); val py = (8 * density).toInt()
            setPadding(px, py, px, py)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true
            setOnClickListener {
                val reason = SafeModeGuard.lastCrashSummary(this@MainActivity).ifEmpty { "Unknown" }
                GlassDialogBuilder(this@MainActivity)
                    .setTitle(R.string.safe_mode_dialog_title)
                    .setMessage(getString(R.string.safe_mode_dialog_msg, reason))
                    .setPositiveButton(R.string.safe_mode_reset_action) { _, _ ->
                        SafeModeGuard.resetRiskyConfigAndExit(this@MainActivity, Config.SETTINGS_NAME, Config.FILE_NAME)
                        Config.invalidateCache()
                        recreate()
                    }
                    .setNeutralButton(R.string.safe_mode_retry_action) { _, _ ->
                        SafeModeGuard.exitSafeMode(this@MainActivity)
                        Config.invalidateCache()
                        recreate()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        root.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = (14 * density).toInt()
        })
    }

    private fun open(i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { startActivity(i) }
        catch (_: ActivityNotFoundException) { Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show() }
        catch (_: SecurityException) { Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show() }
    }

    companion object {
        private val DEPTH_PROP = object : FloatPropertyCompat<MainActivity>("desktopDepth") {
            override fun getValue(a: MainActivity) = a.depthProgress
            override fun setValue(a: MainActivity, value: Float) = a.applyDepthPushback(value)
        }
        private const val LAUNCHER_SETTINGS_REQUEST = 42
        private const val STATE_LAST_FOCUSED = "aura.last_focused"
        private const val STATE_LAST_FOCUSED_KEY = "aura.last_focused_key"
        const val ACTION_LAUNCHER_SETTINGS = "com.gathin.tvhome.action.LAUNCHER_SETTINGS"
        const val ACTION_VIEW_INPUTS = "com.android.tv.action.VIEW_INPUTS"
        private const val MINUTE_MS = 60_000L
    }
}
