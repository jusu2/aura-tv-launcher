package com.gathin.tvhome

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.MemoryCleaner
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.library.AppPinLock
import com.gathin.tvhome.transfer.LanTransferDialog
import java.io.File
import java.util.Locale

/**
 * Floating right-side liquid-glass Settings drawer (Scheme A).
 * Keeps the left 60% of the TV desktop visible for zero-recreate real-time preview of Dock glass,
 * tile corner radius, and wallpaper changes, with lazy ViewStub subpages and inline D-pad steppers.
 */
class LauncherSettingsActivity : Activity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LauncherLocale.wrap(base))
    }

    private lateinit var choices: SharedPreferences
    private lateinit var initialConfig: Config
    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: View
    private lateinit var drawerTitle: TextView
    private lateinit var drawerFooterHint: TextView
    private lateinit var navigator: SettingsDrawerNavigator
    private lateinit var summaryAppearance: TextView
    private lateinit var summaryWallpaper: TextView
    private lateinit var summaryMotion: TextView
    private lateinit var summarySystem: TextView

    // Lazy subpage 1: Appearance
    private var appearanceBound = false
    private val columnChoices = arrayOfNulls<TextView>(4)
    private val rowChoices = arrayOfNulls<TextView>(4)
    private val iconStyleChoices = arrayOfNulls<TextView>(4)
    private lateinit var dockTransparencyValue: TextView
    private lateinit var dockTransparencyTrack: InlineStepperTrackView
    private lateinit var cardCornerRadiusValue: TextView
    private lateinit var cardCornerRadiusTrack: InlineStepperTrackView
    private lateinit var cardSpacingValue: TextView
    private lateinit var cardSpacingTrack: InlineStepperTrackView

    // Lazy subpage 2: Wallpaper
    private var wallpaperBound = false
    private var wallpaperPreviewImage: ImageView? = null
    private lateinit var wallpaperPreviewTitle: TextView
    private lateinit var wallpaperSourceValue: TextView
    private lateinit var wallpaperIntervalValue: TextView
    private lateinit var wallpaperControlsRow: View
    private lateinit var wallpaperNextAction: View
    private var localVideoController: LocalVideoSettingsController? = null
    private var wallpaperPickGeneration = 0
    private var providerDiscoveryGeneration = 0

    // Lazy subpage 3: Motion
    private var motionBound = false
    private lateinit var animationsSwitch: GlassSwitchView
    private lateinit var advancedSwitch: GlassSwitchView
    private lateinit var advancedChoice: View
    private lateinit var cardFocusScaleValue: TextView
    private lateinit var cardFocusScaleTrack: InlineStepperTrackView

    // Lazy subpage 4: System
    private var systemBound = false
    private lateinit var defaultHomeStatus: TextView
    private lateinit var defaultHomeBadge: TextView
    private lateinit var homeHelperChoice: View
    private var hiddenAppsBadge: TextView? = null
    private var appLockBadge: TextView? = null
    private var memoryBoostBadge: TextView? = null
    private lateinit var openOnStartChoice: View
    private lateinit var openOnStartValue: TextView
    private lateinit var followThemeChoice: View
    private lateinit var followThemeBadge: TextView

    private val ioLane = LatestTaskExecutor.on(AppExecutors.io())
    private var columns = 0
    private var rowsBelowDock = 0
    private var dockOpacity = 0
    private var animations = false
    private var advancedEffects = false
    private var reducedMotion = false
    private var rtlMenuBar = false
    private var cardCornerRadius = 0
    private var cardSpacing = 0
    private var cardFocusScale = 1f
    private var iconStyle = Config.DEFAULT_ICON_STYLE
    private var cachedHiddenAppCount = -1
    private var closing = false

    private val backdropObserver = Runnable { postIfAlive { refreshWallpaperPreview() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_launcher_settings)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)

        choices = getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE)
        initialConfig = Config.cached(this) ?: Config.fastForColdStart(this)
        applyConfigFields(initialConfig)
        reducedMotion = initialConfig.reducedMotion
        rtlMenuBar = resources.getBoolean(R.bool.rtl_menu_bar)
        if (rtlMenuBar) findViewById<View>(android.R.id.content).layoutDirection = View.LAYOUT_DIRECTION_RTL

        drawerScrim = findViewById(R.id.drawerScrim)
        drawerPanel = findViewById(R.id.settingsSurface)
        drawerTitle = findViewById(R.id.drawerTitle)
        drawerFooterHint = findViewById(R.id.drawerFooterHint)
        findViewById<TextView>(R.id.drawerSubtitle)?.text = runCatching {
            val v = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            if (v.isNotEmpty()) "Aura TV · v$v" else getString(R.string.drawer_subtitle_version)
        }.getOrElse { getString(R.string.drawer_subtitle_version) }

        GlassSurface.apply(drawerPanel, false)
        FocusMotion.install(drawerPanel)
        drawerScrim.setOnClickListener { closeDrawerSmoothly() }

        navigator = SettingsDrawerNavigator(resources.displayMetrics.density).apply {
            setMotion(animations, reducedMotion)
        }
        bindRootAndLazyPages(initialConfig)
        refresh(false)

        Motion.revealDrawer(drawerScrim, drawerPanel, animations, reducedMotion, rtlMenuBar)
        findViewById<View>(if (initialConfig.launcherSettingsButton) R.id.reorderChoice else R.id.navAppearance)
            ?.requestFocus()
    }

    private fun applyConfigFields(c: Config) {
        columns = c.columns
        rowsBelowDock = c.rowsBelowDock
        dockOpacity = c.dockOpacity
        animations = c.animations
        advancedEffects = c.animations && c.advancedEffects
        cardCornerRadius = c.cardCornerRadius
        cardSpacing = c.cardSpacing
        cardFocusScale = c.cardFocusScale
        iconStyle = c.iconStyle
    }

    private fun bindRootAndLazyPages(config: Config) {
        summaryAppearance = findViewById(R.id.summaryAppearance)
        summaryWallpaper = findViewById(R.id.summaryWallpaper)
        summaryMotion = findViewById(R.id.summaryMotion)
        summarySystem = findViewById(R.id.summarySystem)

        findViewById<View>(R.id.reorderChoice).apply {
            visibility = if (config.launcherSettingsButton) View.VISIBLE else View.GONE
            setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_REORDER, true))
                closeDrawerSmoothly()
            }
        }

        val navAppearance = findViewById<View>(R.id.navAppearance)
        val navWallpaper = findViewById<View>(R.id.navWallpaper)
        val navMotion = findViewById<View>(R.id.navMotion)
        val navSystem = findViewById<View>(R.id.navSystem)

        navigator.registerPage(SettingsDrawerNavigator.Page.ROOT, findViewById(R.id.pageRoot), navAppearance, null)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.APPEARANCE, findViewById(R.id.stubAppearance), navAppearance, ::bindAppearancePage)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.WALLPAPER, findViewById(R.id.stubWallpaper), navWallpaper, ::bindWallpaperPage)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.MOTION, findViewById(R.id.stubMotion), navMotion, ::bindMotionPage)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.SYSTEM, findViewById(R.id.stubSystem), navSystem, ::bindSystemPage)

        navAppearance.setOnClickListener { openSubpage(SettingsDrawerNavigator.Page.APPEARANCE, R.string.drawer_cat_appearance) }
        navWallpaper.setOnClickListener {
            openSubpage(SettingsDrawerNavigator.Page.WALLPAPER, R.string.drawer_cat_wallpaper)
            refreshWallpaperPreview()
        }
        navMotion.setOnClickListener { openSubpage(SettingsDrawerNavigator.Page.MOTION, R.string.drawer_cat_motion) }
        navSystem.setOnClickListener {
            openSubpage(SettingsDrawerNavigator.Page.SYSTEM, R.string.drawer_cat_system)
            refreshHomeStatus()
            refreshHiddenAppsCountAsync()
            refreshMemoryBadgeAsync()
        }
    }

    private fun openSubpage(page: SettingsDrawerNavigator.Page, titleRes: Int) {
        drawerTitle.setText(titleRes)
        navigator.navigateTo(page)
    }

    private fun handleNavigateBack(): Boolean {
        if (!navigator.navigateBack()) return false
        drawerTitle.setText(R.string.launcher_settings)
        drawerFooterHint.setText(R.string.drawer_footer_hint)
        return true
    }

    private fun bindAppearancePage(page: View): View {
        appearanceBound = true
        page.findViewById<View>(R.id.backAppearance).setOnClickListener { handleNavigateBack() }

        bindChoiceButtons(page, intArrayOf(R.id.columns4, R.id.columns5, R.id.columns6, R.id.columns7),
            columnChoices, 4, "columns", { columns }) { columns = it }
        bindChoiceButtons(page, intArrayOf(R.id.rows0, R.id.rows1, R.id.rows2, R.id.rows3),
            rowChoices, 0, Config.ROWS_BELOW_DOCK_KEY, { rowsBelowDock }) { rowsBelowDock = it }
        intArrayOf(R.id.iconStyleGlass, R.id.iconStylePlate, R.id.iconStyleBanner, R.id.iconStyleMinimal).forEachIndexed { i, id ->
            val styleVal = ICON_STYLE_VALUES[i]
            iconStyleChoices[i] = page.findViewById<TextView>(id).apply {
                setOnClickListener {
                    if (iconStyle != styleVal) {
                        iconStyle = styleVal
                        choices.edit().putInt(Config.KEY_ICON_STYLE, styleVal).apply()
                        changed(true); refresh(true)
                    }
                }
            }
        }
        if (resources.getBoolean(R.bool.rtl_app_grid)) {
            reverseRow(columnChoices); reverseRow(rowChoices); reverseRow(iconStyleChoices)
        }

        dockTransparencyValue = page.findViewById(R.id.dockTransparencyValue)
        dockTransparencyTrack = page.findViewById(R.id.dockTransparencyTrack)
        val dockRow = page.findViewById<View>(R.id.dockTransparencyChoice)
        val applyDockTransparency = { t: Int ->
            val opacity = 100 - t
            if (dockOpacity != opacity) {
                dockOpacity = opacity
                choices.edit().putInt(Config.DOCK_OPACITY_KEY, opacity).apply()
                changed(true); refresh(true)
            }
        }
        bindInlineStepper(dockRow, dockTransparencyTrack, { 100 - dockOpacity }, 5, 0, 100, applyDockTransparency) {
            SliderDialogHelper.show(
                this, getString(R.string.dock_transparency_title), 100 - dockOpacity, 1,
                { p -> getString(R.string.dock_transparency_value, p) },
                intArrayOf(0, 25, 50, 75, 100), arrayOf("0%", "25%", "50%", "75%", "100%"), applyDockTransparency
            )
        }

        cardCornerRadiusValue = page.findViewById(R.id.cardCornerRadiusValue)
        cardCornerRadiusTrack = page.findViewById(R.id.cardCornerRadiusTrack)
        bindInlineStepper(page.findViewById(R.id.cardCornerRadiusChoice), cardCornerRadiusTrack,
            { cardCornerRadius }, 5, 0, 100, { v ->
                if (cardCornerRadius != v) {
                    cardCornerRadius = v
                    choices.edit().putInt(Config.KEY_CARD_RADIUS, v).apply()
                    changed(true); refresh(true)
                }
            }, ::showCardCornerRadiusPicker)

        cardSpacingValue = page.findViewById(R.id.cardSpacingValue)
        cardSpacingTrack = page.findViewById(R.id.cardSpacingTrack)
        bindInlineStepper(page.findViewById(R.id.cardSpacingChoice), cardSpacingTrack,
            { cardSpacing }, 5, 0, 100, { v ->
                if (cardSpacing != v) {
                    cardSpacing = v
                    choices.edit().putInt(Config.KEY_CARD_SPACING, v).apply()
                    changed(false); refresh(true)
                }
            }, ::showCardSpacingPicker)

        refreshAppearance(false)
        return iconStyleChoices[0] ?: dockRow
    }

    private fun bindChoiceButtons(
        page: View, ids: IntArray, target: Array<TextView?>, base: Int,
        prefKey: String, getter: () -> Int, setter: (Int) -> Unit
    ) {
        ids.forEachIndexed { i, id ->
            val value = i + base
            target[i] = page.findViewById<TextView>(id).apply {
                setOnClickListener {
                    if (getter() == value) return@setOnClickListener
                    setter(value)
                    choices.edit().putInt(prefKey, value).apply()
                    changed(false); refresh(true)
                }
            }
        }
    }

    private fun bindWallpaperPage(page: View): View {
        wallpaperBound = true
        page.findViewById<View>(R.id.backWallpaper).setOnClickListener { handleNavigateBack() }

        val previewRadius = 14f * resources.displayMetrics.density
        page.findViewById<View>(R.id.wallpaperPreviewCard).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, previewRadius)
                }
            }
            clipToOutline = true
        }

        wallpaperPreviewImage = page.findViewById(R.id.wallpaperPreviewImage)
        wallpaperPreviewTitle = page.findViewById(R.id.wallpaperPreviewTitle)
        wallpaperSourceValue = page.findViewById(R.id.wallpaperSourceValue)
        wallpaperIntervalValue = page.findViewById(R.id.wallpaperIntervalValue)
        wallpaperControlsRow = page.findViewById(R.id.wallpaperControlsRow)
        wallpaperNextAction = page.findViewById(R.id.wallpaperNextAction)

        val wallpaperChoice = page.findViewById<View>(R.id.wallpaperChoice)
        wallpaperChoice.setOnClickListener { showWallpaperPicker() }
        page.findViewById<View>(R.id.wallpaperIntervalChoice).setOnClickListener { showIntervalPicker() }
        wallpaperNextAction.setOnClickListener {
            UniversalWallpaperEngine.broadcastRotateNext(this)
            toast(R.string.wallpaper_applied)
        }

        localVideoController = LocalVideoSettingsController(
            this, choices, page.findViewById(R.id.localVideoSummary), ::activateLocalSourceNow
        )
        page.findViewById<View>(R.id.localVideoChoice).setOnClickListener { localVideoController?.openManager() }
        page.findViewById<View>(R.id.lanTransferChoice).setOnClickListener {
            LanTransferDialog.show(
                activity = this,
                onWallpaperReceived = { file -> activateLocalSourceNow(file.name) },
                onConfigReceived = {
                    Config.invalidateCache()
                    changed(true)
                    refresh(true)
                }
            )
        }

        refreshWallpaper()
        refreshWallpaperPreview()
        return wallpaperChoice
    }

    private fun bindMotionPage(page: View): View {
        motionBound = true
        page.findViewById<View>(R.id.backMotion).setOnClickListener { handleNavigateBack() }

        animationsSwitch = page.findViewById(R.id.animationsSwitch)
        advancedSwitch = page.findViewById(R.id.advancedSwitch)
        advancedChoice = page.findViewById(R.id.advancedChoice)

        val animationsChoice = page.findViewById<View>(R.id.animationsChoice)
        animationsChoice.setOnClickListener {
            animations = !animations
            if (!animations) advancedEffects = false
            choices.edit().putBoolean("animations", animations).putBoolean("advanced_effects", advancedEffects).apply()
            navigator.setMotion(animations, reducedMotion)
            changed(false); refresh(true)
        }

        advancedChoice.setOnClickListener {
            if (advancedEffects) setAdvanced(false)
            else GlassDialogBuilder(this)
                .setTitle(R.string.advanced_effects)
                .setMessage(R.string.advanced_effects_warning)
                .setPositiveButton(R.string.enable) { _, _ -> setAdvanced(true) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        cardFocusScaleValue = page.findViewById(R.id.cardFocusScaleValue)
        cardFocusScaleTrack = page.findViewById(R.id.cardFocusScaleTrack)
        bindInlineStepper(page.findViewById(R.id.cardFocusScaleChoice), cardFocusScaleTrack,
            ::focusScaleProgress, 4, 0, 100, { progress ->
                val nextScale = 1.0f + (progress / 100f) * 0.25f
                if (kotlin.math.abs(cardFocusScale - nextScale) >= 0.001f) {
                    cardFocusScale = nextScale
                    choices.edit().putFloat(Config.KEY_CARD_FOCUS_SCALE, cardFocusScale).apply()
                    changed(false); refresh(true)
                }
            }, ::showCardFocusScalePicker)

        refreshMotion(false)
        return animationsChoice
    }

    private fun bindSystemPage(page: View): View {
        systemBound = true
        page.findViewById<View>(R.id.backSystem).setOnClickListener { handleNavigateBack() }

        defaultHomeStatus = page.findViewById(R.id.defaultHomeStatus)
        defaultHomeBadge = page.findViewById(R.id.defaultHomeBadge)
        homeHelperChoice = page.findViewById(R.id.homeHelperChoice)
        hiddenAppsBadge = page.findViewById(R.id.hiddenAppsBadge)
        appLockBadge = page.findViewById(R.id.appLockBadge)
        memoryBoostBadge = page.findViewById(R.id.memoryBoostBadge)
        openOnStartChoice = page.findViewById(R.id.openOnStartChoice)
        openOnStartValue = page.findViewById(R.id.openOnStartValue)
        followThemeChoice = page.findViewById(R.id.followThemeChoice)
        followThemeBadge = page.findViewById(R.id.followThemeBadge)

        val defaultHomeChoice = page.findViewById<View>(R.id.defaultHomeChoice)
        defaultHomeChoice.setOnClickListener { open(Intent(this, HomeSettingsActivity::class.java)) }
        homeHelperChoice.setOnClickListener { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        page.findViewById<View>(R.id.hiddenAppsChoice).setOnClickListener { openHiddenAppsDialogAsync() }
        page.findViewById<View>(R.id.appLockChoice).setOnClickListener {
            AppPinLock.showConfigurePin(this) { refreshSystem() }
        }
        page.findViewById<View>(R.id.memoryBoostChoice).setOnClickListener {
            MemoryCleaner.runInteractive(this) { res ->
                postIfAlive {
                    memoryBoostBadge?.text = getString(R.string.memory_boost_badge_fmt, res.after.kernelAvailMb)
                }
            }
        }

        if (initialConfig.openOnStartChoice) {
            openOnStartChoice.visibility = View.VISIBLE
            openOnStartChoice.setOnClickListener { openStartAppPickerAsync() }
        }
        followThemeChoice.setOnClickListener { resetToThemeDefaults() }
        page.findViewById<View>(R.id.tvSettingsChoice).setOnClickListener {
            open(SystemSettings.intent(this, Settings.ACTION_SETTINGS))
        }

        refreshSystem()
        refreshHomeStatus()
        applyHiddenAppsCountBadge()
        return defaultHomeChoice
    }

    private fun bindInlineStepper(
        row: View, track: InlineStepperTrackView, getter: () -> Int,
        step: Int, min: Int, max: Int, setter: (Int) -> Unit, openPresetDialog: () -> Unit
    ) {
        row.setOnClickListener { openPresetDialog() }
        row.setOnFocusChangeListener { _, hasFocus ->
            track.setActiveFocus(hasFocus)
            drawerFooterHint.setText(if (hasFocus) R.string.drawer_stepper_hint else R.string.drawer_footer_hint)
        }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
            val increase = if (rtlMenuBar) keyCode == KeyEvent.KEYCODE_DPAD_LEFT else keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            val current = getter()
            val next = InlineStepperTrackView.stepValue(current, if (increase) step else -step, min, max)
            if (next != current) {
                row.playSoundEffect(if (increase) SoundEffectConstants.NAVIGATION_RIGHT else SoundEffectConstants.NAVIGATION_LEFT)
                setter(next)
            } else if (animations && !reducedMotion) {
                Motion.edgeBump(row, if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1, 0, reducedMotion)
            }
            true
        }
    }

    private fun focusScaleProgress(): Int = Math.round((cardFocusScale - 1.0f) / 0.25f * 100f).coerceIn(0, 100)

    private fun refreshWallpaperPreview() {
        if (!wallpaperBound) return
        val image = wallpaperPreviewImage ?: return
        val backdrop = GlassSurface.currentBackdrop()
        if (backdrop != null && !backdrop.isRecycled) image.setImageBitmap(backdrop) else image.setImageDrawable(null)
    }

    private fun resetToThemeDefaults() {
        if (!hasOnTvChoices()) return
        wallpaperPickGeneration++
        choices.edit().apply { RESET_KEYS.forEach(::remove) }.apply()
        Config.invalidateCache()
        val app = applicationContext
        ioLane.executeLatest {
            val current = Config.load(app)
            postIfAlive {
                initialConfig = current
                applyConfigFields(current)
                navigator.setMotion(animations, reducedMotion)
                changed(true); refresh(true); refreshWallpaperPreview()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        SettingsLiveBridge.setOverlayOpen(true)
        GlassSurface.setBackdropObserver(backdropObserver)
    }

    override fun onResume() {
        super.onResume()
        SettingsLiveBridge.setOverlayOpen(true)
        refreshHomeStatus()
        refreshWallpaperPreview()
    }

    override fun onStop() {
        GlassSurface.setBackdropObserver(null)
        wallpaperPreviewImage?.setImageDrawable(null)
        SettingsLiveBridge.setOverlayOpen(false)
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleNavigateBack()) closeDrawerSmoothly()
    }

    private fun closeDrawerSmoothly() {
        if (closing) return
        closing = true
        SettingsLiveBridge.setOverlayOpen(false)
        Motion.dismissDrawer(drawerScrim, drawerPanel, animations, reducedMotion, rtlMenuBar) {
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }
    }

    private fun refreshHomeStatus() {
        HomeKeyService.refreshHomeChoice()
        val resolved = DefaultHome.resolvedPackage(this)
        val direct = packageName == resolved
        val selected = direct || DefaultHome.holdsRole(this)
        val helper = HomeKeyService.redirectsHome(resolved)

        val (statusRes, badgeRes, colorRes) = when {
            direct -> Triple(R.string.home_status_direct, R.string.drawer_home_badge_ready, R.color.glass_success)
            selected && helper -> Triple(R.string.home_status_assisted, R.string.drawer_home_badge_assisted, R.color.glass_success)
            selected -> Triple(R.string.home_status_needs_helper, R.string.drawer_home_badge_action, R.color.drawer_status_warn)
            else -> Triple(R.string.home_status_not_selected, R.string.drawer_home_badge_off, R.color.drawer_status_warn)
        }
        val color = getColor(colorRes)
        summarySystem.text = getString(R.string.drawer_bullet_fmt, getString(badgeRes))
        summarySystem.setTextColor(color)

        if (systemBound) {
            defaultHomeStatus.setText(statusRes)
            defaultHomeBadge.setText(badgeRes)
            defaultHomeBadge.setTextColor(color)
            homeHelperChoice.visibility = if (selected && !direct) View.VISIBLE else View.GONE
        }
    }

    private fun reverseRow(views: Array<TextView?>) {
        val row = views[0]?.parent as? ViewGroup ?: return
        row.removeAllViews()
        for (i in views.indices.reversed()) views[i]?.let(row::addView)
    }

    private fun showWallpaperPicker() {
        val request = ++providerDiscoveryGeneration
        ioLane.executeLatest {
            val plugins = PluginWallpaperManager.discoverProviders(applicationContext)
            postIfAlive { if (hasWindowFocus() && request == providerDiscoveryGeneration) showWallpaperPicker(plugins) }
        }
    }

    private fun showWallpaperPicker(plugins: List<PluginWallpaperManager.ProviderInfo>) {
        val labels = ArrayList<String>()
        val keys = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(key: String, label: String, action: () -> Unit) { keys.add(key); labels.add(label); actions.add(action) }

        add(UniversalWallpaperEngine.SOURCE_NONE, getString(R.string.wallpaper_none)) {
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_NONE, choiceValue = "none")
        }
        add(UniversalWallpaperEngine.SOURCE_CAROUSEL, getString(R.string.wallpaper_carousel)) {
            requestWallpaperPermissions()
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_CAROUSEL, broadcast = false)
        }
        add(UniversalWallpaperEngine.SOURCE_BING_4K, getString(R.string.wallpaper_bing_daily_full)) {
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_BING_4K)
        }
        for (p in plugins) {
            val flat = p.toComponentName().flattenToString()
            add("plugin:$flat", getString(R.string.wallpaper_plugin_label_fmt, p.label)) {
                choices.edit().putString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, flat).apply()
                selectWallpaperSource(UniversalWallpaperEngine.SOURCE_PLUGIN)
            }
        }
        add(UniversalWallpaperEngine.SOURCE_LOCAL, getString(R.string.wallpaper_local_folder)) {
            requestWallpaperPermissions()
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_LOCAL)
        }
        add(UniversalWallpaperEngine.SOURCE_CUSTOM_URL, getString(R.string.wallpaper_custom_url), ::showCustomUrlDialog)

        val currentSource = UniversalWallpaperEngine.readSource(choices, initialConfig)
        val currentComp = choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
        val checked = keys.indexOfFirst { k ->
            k == currentSource || (currentSource == UniversalWallpaperEngine.SOURCE_PLUGIN && k == "plugin:$currentComp")
        }.coerceAtLeast(0)

        showSingleChoice(R.string.wallpaper_source_label, labels.toTypedArray(), checked) { which ->
            actions.getOrNull(which)?.invoke()
        }
    }

    private fun selectWallpaperSource(source: String, choiceValue: String? = null, broadcast: Boolean = true) {
        wallpaperPickGeneration++
        UniversalWallpaperEngine.writeSource(choices, source)
        choices.edit().apply {
            if (choiceValue != null) putString(Config.WALLPAPER_CHOICE_KEY, choiceValue) else remove(Config.WALLPAPER_CHOICE_KEY)
        }.apply()
        changed(true)
        if (broadcast) UniversalWallpaperEngine.broadcastRotateNext(this)
        refresh(true)
    }

    private fun requestWallpaperPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 104)
    }

    private fun showIntervalPicker() {
        val minutes = intArrayOf(5, 15, 30, 60, 1440, 0)
        val labels = arrayOf(
            getString(R.string.interval_5_min), getString(R.string.interval_15_min),
            getString(R.string.interval_30_min), getString(R.string.interval_1_hour),
            getString(R.string.interval_24_hour), getString(R.string.interval_on_completion)
        )
        val current = UniversalWallpaperEngine.readRotationIntervalMinutes(choices, initialConfig)
        val checked = minutes.indexOf(current).let { if (it >= 0) it else 2 }
        showSingleChoice(R.string.wallpaper_rotation_label, labels, checked) { which ->
            minutes.getOrNull(which)?.let {
                UniversalWallpaperEngine.writeRotationIntervalMinutes(choices, it)
                changed(true); refresh(true)
            }
        }
    }

    private fun showCustomUrlDialog() {
        val input = EditText(this).apply {
            setSingleLine(true)
            setHint(R.string.wallpaper_custom_url_hint)
            setText(choices.getString("custom_wallpaper_feed_url", ""))
        }
        GlassDialogBuilder(this)
            .setTitle(R.string.wallpaper_custom_url)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) fetchAndApplyFeed(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun fetchAndApplyFeed(url: String) {
        val request = ++wallpaperPickGeneration
        toast(R.string.fetching_wallpaper)
        fun applyCustom(toastMsg: String) = postIfAlive {
            if (request != wallpaperPickGeneration) return@postIfAlive
            choices.edit()
                .putString(UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE, UniversalWallpaperEngine.SOURCE_CUSTOM_URL)
                .putString("custom_wallpaper_feed_url", url)
                .remove(Config.WALLPAPER_CHOICE_KEY).apply()
            changed(true); toast(toastMsg); refresh(true)
        }
        UniversalWallpaperFeedEngine.fetch(this, url, object : UniversalWallpaperFeedEngine.FetchCallback {
            override fun onSuccess(downloadedFile: File, title: String) = applyCustom(getString(R.string.wallpaper_applied))
            override fun onStreamUrlAvailable(streamUrl: String, title: String, isVideo: Boolean) = applyCustom(title)
            override fun onError(e: Exception) = postIfAlive {
                if (request == wallpaperPickGeneration) toast(R.string.fetching_failed)
            }
        })
    }

    private fun openStartAppPickerAsync() {
        val app = applicationContext
        ioLane.executeLatest {
            val pm = app.packageManager
            val tv = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            val seen = HashSet<String>()
            val apps = pm.queryIntentActivities(tv, 0).mapNotNull { r ->
                val pkg = r.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == app.packageName || !seen.add(pkg)) null else r.loadLabel(pm).toString() to pkg
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
            postIfAlive { showOpenOnStartPicker(apps) }
        }
    }

    private fun showOpenOnStartPicker(apps: List<Pair<String, String>>) {
        val labels = Array(apps.size + 1) { if (it == 0) getString(R.string.off) else apps[it - 1].first }
        val current = choices.getString(OpenOnStart.KEY, "")
        val checked = apps.indexOfFirst { it.second == current }.let { if (it >= 0) it + 1 else 0 }
        showSingleChoice(R.string.open_on_start_label, labels, checked) { which ->
            if (which == 0) choices.edit().remove(OpenOnStart.KEY).apply()
            else {
                OpenOnStart.skipThisBoot(this)
                choices.edit().putString(OpenOnStart.KEY, apps[which - 1].second).apply()
            }
            refresh(true)
        }
    }

    private fun openOnStartLabel(): String {
        val pkg = choices.getString(OpenOnStart.KEY, "").orEmpty()
        if (pkg.isEmpty()) return getString(R.string.off)
        return runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
            .getOrDefault(pkg)
    }

    private fun changed(notifyLivePreview: Boolean) {
        setResult(RESULT_OK)
        Config.invalidateCache()
        choices.edit().putLong(Config.SETTINGS_REVISION_KEY, choices.getLong(Config.SETTINGS_REVISION_KEY, 0) + 1).apply()
        if (notifyLivePreview) SettingsLiveBridge.notifyChanged()
    }

    private fun setAdvanced(enabled: Boolean) {
        advancedEffects = enabled
        choices.edit().putBoolean("advanced_effects", enabled).apply()
        changed(false); refresh(true)
    }

    private fun refresh(animateControls: Boolean) {
        val anim = animateControls && animations && !reducedMotion
        val transparency = 100 - dockOpacity
        val radiusDp = Config.cardCornerRadiusDp(cardCornerRadius)
        summaryAppearance.text = getString(R.string.drawer_cat_appearance_summary, columns, transparency, radiusDp)
        summaryWallpaper.text = resolveWallpaperSourceLabel(UniversalWallpaperEngine.readSource(choices, initialConfig))
        summaryMotion.text = getString(R.string.drawer_cat_motion_summary, getString(if (animations) R.string.on else R.string.off), cardFocusScale)

        if (appearanceBound) refreshAppearance(anim)
        if (wallpaperBound) refreshWallpaper()
        if (motionBound) refreshMotion(anim)
        if (systemBound) refreshSystem()
    }

    private fun refreshAppearance(anim: Boolean) {
        columnChoices.forEachIndexed { i, v -> v?.isSelected = columns == i + 4 }
        rowChoices.forEachIndexed { i, v -> v?.isSelected = rowsBelowDock == i }
        iconStyleChoices.forEachIndexed { i, v -> v?.isSelected = iconStyle == ICON_STYLE_VALUES[i] }

        val transparency = 100 - dockOpacity
        dockTransparencyValue.text = getString(R.string.drawer_percent_fmt, transparency)
        dockTransparencyTrack.setProgressFraction(transparency / 100f, anim)

        cardCornerRadiusValue.text = getString(R.string.drawer_dp_fmt, Config.cardCornerRadiusDp(cardCornerRadius))
        cardCornerRadiusTrack.setProgressFraction(cardCornerRadius / 100f, anim)

        cardSpacingValue.text = getString(R.string.drawer_dp_fmt, Math.round(cardSpacing * 0.4f))
        cardSpacingTrack.setProgressFraction(cardSpacing / 100f, anim)
    }

    private fun refreshWallpaper() {
        val source = UniversalWallpaperEngine.readSource(choices, initialConfig)
        val vis = if (source == UniversalWallpaperEngine.SOURCE_NONE) View.GONE else View.VISIBLE
        wallpaperControlsRow.visibility = vis
        wallpaperNextAction.visibility = vis

        val sourceLabel = resolveWallpaperSourceLabel(source)
        wallpaperSourceValue.text = sourceLabel
        wallpaperPreviewTitle.text = sourceLabel

        val intervalMin = UniversalWallpaperEngine.readRotationIntervalMinutes(choices, initialConfig)
        wallpaperIntervalValue.text = when {
            intervalMin == 0 -> getString(R.string.interval_on_completion)
            intervalMin >= 60 -> getString(R.string.interval_hours_fmt, intervalMin / 60)
            else -> getString(R.string.interval_minutes_fmt, intervalMin)
        }
        localVideoController?.refreshSummary()
    }

    private fun refreshMotion(anim: Boolean) {
        animationsSwitch.setChecked(animations, anim)
        advancedSwitch.setChecked(advancedEffects, anim)
        advancedSwitch.isEnabled = animations
        advancedChoice.isEnabled = animations
        advancedChoice.alpha = if (animations) 1f else 0.48f

        cardFocusScaleValue.text = String.format(Locale.US, "%.2fx", cardFocusScale)
        cardFocusScaleTrack.setProgressFraction(focusScaleProgress() / 100f, anim)
    }

    private fun refreshSystem() {
        openOnStartValue.text = openOnStartLabel()
        appLockBadge?.text = if (!AppPinLock.hasPin(this)) getString(R.string.off)
        else {
            val n = AppCustomizationManager.getInstance(this).lockedCount()
            if (n > 0) getString(R.string.app_lock_count_fmt, n) else getString(R.string.on)
        }
        val usingDefaults = !hasOnTvChoices()
        followThemeChoice.isSelected = usingDefaults
        followThemeBadge.setText(if (usingDefaults) R.string.drawer_follow_theme_active else R.string.drawer_follow_theme_custom)
    }

    private fun resolveWallpaperSourceLabel(source: String): String = when (source) {
        UniversalWallpaperEngine.SOURCE_CAROUSEL -> getString(R.string.wallpaper_carousel)
        UniversalWallpaperEngine.SOURCE_BING_4K -> getString(R.string.wallpaper_bing_daily_full)
        UniversalWallpaperEngine.SOURCE_LOCAL -> getString(R.string.wallpaper_local_folder)
        UniversalWallpaperEngine.SOURCE_CUSTOM_URL -> getString(R.string.wallpaper_custom_url)
        UniversalWallpaperEngine.SOURCE_PLUGIN -> {
            val comp = choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
                .takeIf { it.isNotEmpty() }?.let(ComponentName::unflattenFromString)
            if (comp != null) {
                val label = runCatching { packageManager.getServiceInfo(comp, 0).loadLabel(packageManager).toString() }
                    .getOrDefault(comp.packageName)
                getString(R.string.wallpaper_plugin_label_fmt, label)
            } else getString(R.string.wallpaper_plugin_default_label)
        }
        else -> getString(R.string.wallpaper_none)
    }

    private fun activateLocalSourceNow(pinnedFileName: String? = null) {
        selectWallpaperSource(UniversalWallpaperEngine.SOURCE_LOCAL, choiceValue = pinnedFileName)
        toast(R.string.wallpaper_applied)
    }

    private fun refreshMemoryBadgeAsync() {
        val app = applicationContext
        AppExecutors.io().execute {
            val snap = MemoryCleaner.snapshot(app)
            postIfAlive {
                if (systemBound) memoryBoostBadge?.text = getString(R.string.memory_boost_badge_fmt, snap.kernelAvailMb)
            }
        }
    }

    private fun refreshHiddenAppsCountAsync() {
        val app = applicationContext
        AppExecutors.io().execute {
            val count = AppCustomizationManager.getInstance(app).hiddenPackages?.size ?: 0
            postIfAlive { cachedHiddenAppCount = count; applyHiddenAppsCountBadge() }
        }
    }

    private fun applyHiddenAppsCountBadge() {
        val badge = hiddenAppsBadge ?: return
        if (!systemBound || cachedHiddenAppCount < 0) return
        badge.text = if (cachedHiddenAppCount == 0) getString(R.string.drawer_hidden_apps_count_none)
        else getString(R.string.drawer_hidden_apps_count_fmt, cachedHiddenAppCount)
    }

    private fun openHiddenAppsDialogAsync() {
        val app = applicationContext
        ioLane.executeLatest {
            val mgr = AppCustomizationManager.getInstance(app)
            val hidden = mgr.hiddenPackages
            if (hidden.isNullOrEmpty()) {
                postIfAlive { toast(R.string.no_hidden_apps) }
                return@executeLatest
            }
            val pkgs = ArrayList(hidden)
            val pm = app.packageManager
            val labels = Array(pkgs.size) { i ->
                val p = pkgs[i]
                runCatching { "${pm.getApplicationLabel(pm.getApplicationInfo(p, 0))} ($p)" }.getOrDefault(p)
            }
            postIfAlive {
                GlassDialogBuilder(this)
                    .setTitle(R.string.hidden_apps_title)
                    .setItems(labels) { _, which ->
                        val targetPkg = pkgs.getOrNull(which) ?: return@setItems
                        if (!mgr.setHidden(targetPkg, false)) {
                            toast(R.string.customization_save_failed, long = true); return@setItems
                        }
                        changed(false); refreshHiddenAppsCountAsync()
                        toast("${getString(R.string.unhide_action)}: ${labels[which]}")
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun showCardCornerRadiusPicker() = SliderDialogHelper.showDpOrScale(
        this, getString(R.string.card_corner_radius_slider_title), cardCornerRadius,
        getString(R.string.slider_prefix_radius), Config.CARD_RADIUS_SCALE, "dp",
        intArrayOf(0, 20, 36, 50, 88),
        arrayOf(getString(R.string.preset_radius_0), getString(R.string.preset_radius_20),
            getString(R.string.preset_radius_35), getString(R.string.preset_radius_50), getString(R.string.preset_radius_80))
    ) { progress ->
        cardCornerRadius = progress
        choices.edit().putInt(Config.KEY_CARD_RADIUS, progress).apply()
        changed(true); refresh(true)
    }

    private fun showCardSpacingPicker() = SliderDialogHelper.showDpOrScale(
        this, getString(R.string.card_spacing_slider_title), cardSpacing,
        getString(R.string.slider_prefix_spacing), 0.4f, "dp",
        intArrayOf(0, 25, 35, 50, 70),
        arrayOf(getString(R.string.preset_spacing_0), getString(R.string.preset_spacing_25),
            getString(R.string.preset_spacing_35), getString(R.string.preset_spacing_50), getString(R.string.preset_spacing_70))
    ) { progress ->
        cardSpacing = progress
        choices.edit().putInt(Config.KEY_CARD_SPACING, progress).apply()
        changed(false); refresh(true)
    }

    private fun showCardFocusScalePicker() = SliderDialogHelper.showDpOrScale(
        this, getString(R.string.card_focus_scale_slider_title), focusScaleProgress(),
        getString(R.string.slider_prefix_scale), -1f, "",
        intArrayOf(0, 20, 32, 48, 80),
        arrayOf("0 (1.0x)", "20 (1.05x)", "32 (1.08x)", "48 (1.12x)", "80 (1.20x)")
    ) { progress ->
        cardFocusScale = 1.0f + (progress / 100f) * 0.25f
        choices.edit().putFloat(Config.KEY_CARD_FOCUS_SCALE, cardFocusScale).apply()
        changed(false); refresh(true)
    }

    private fun showSingleChoice(titleRes: Int, labels: Array<String>, checked: Int, onPick: (Int) -> Unit) {
        GlassDialogBuilder(this)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels, checked) { d, which -> d.dismiss(); onPick(which) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun hasOnTvChoices(): Boolean = CHOICE_KEYS.any(choices::contains)

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Deterministically release translucent 1080p SwapChain VRAM when user leaves via Home/app switch.
        if (!closing && !isFinishing) finish()
    }

    override fun onDestroy() {
        GlassSurface.setBackdropObserver(null)
        wallpaperPreviewImage?.setImageDrawable(null)
        SettingsLiveBridge.setOverlayOpen(false)
        if (::drawerPanel.isInitialized) GlassSurface.detach(drawerPanel)
        if (::navigator.isInitialized) navigator.clear()
        providerDiscoveryGeneration++
        ioLane.shutdownNow()
        localVideoController?.close()
        super.onDestroy()
    }

    private fun open(intent: Intent) {
        try { startActivity(intent) }
        catch (_: ActivityNotFoundException) { toast(R.string.not_available, long = true) }
        catch (_: SecurityException) { toast(R.string.not_available, long = true) }
    }

    private fun toast(resId: Int, long: Boolean = false) = toast(getString(resId), long)
    private fun toast(msg: String, long: Boolean = false) =
        Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_REORDER = "com.gathin.tvhome.extra.REORDER_FROM_SETTINGS"
        private val ICON_STYLE_VALUES = intArrayOf(
            AppCustomizationManager.STYLE_LIQUID_GLASS,
            AppCustomizationManager.STYLE_BRAND_PLATE,
            AppCustomizationManager.STYLE_BANNER_16_9,
            AppCustomizationManager.STYLE_MINIMAL_ICON
        )
        private val CHOICE_KEYS = arrayOf(
            "columns", Config.ROWS_BELOW_DOCK_KEY, "animations", "advanced_effects",
            Config.WALLPAPER_CHOICE_KEY, Config.DOCK_OPACITY_KEY, UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE,
            Config.KEY_CARD_RADIUS, Config.KEY_CARD_SPACING, Config.KEY_CARD_FOCUS_SCALE, OpenOnStart.KEY
        )
        private val RESET_KEYS = CHOICE_KEYS + UniversalWallpaperEngine.KEY_ROTATION_INTERVAL
    }
}

/**
 * Owns the local dynamic video wallpaper manager UI flows inside LauncherSettingsActivity,
 * keeping all disk inspection, cache checks, and deletions off the main thread.
 */
internal class LocalVideoSettingsController(
    private val activity: Activity,
    private val choices: SharedPreferences,
    private val summaryView: TextView?,
    private val activateLocalSourceNow: (String?) -> Unit
) {
    private val ioLane = LatestTaskExecutor.on(AppExecutors.io())
    private var downloadActive = false
    private var downloadStatus: String? = null

    fun refreshSummary() {
        val view = summaryView ?: return
        if (downloadActive && downloadStatus != null) { view.text = downloadStatus; return }
        val app = activity.applicationContext
        ioLane.executeLatest {
            val stats = LocalVideoWallpaperManager.inspect(app)
            activity.postIfAlive {
                if (downloadActive) return@postIfAlive
                val freeGb = stats.usableSpaceBytes / (1024.0 * 1024.0 * 1024.0)
                view.text = if (stats.managedCount == 0) {
                    activity.getString(R.string.local_video_row_empty, freeGb)
                } else {
                    activity.getString(R.string.local_video_row_state, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0), freeGb)
                }
            }
        }
    }

    fun openManager() {
        if (downloadActive) {
            Toast.makeText(activity, R.string.local_video_busy, Toast.LENGTH_SHORT).show(); return
        }
        val app = activity.applicationContext
        ioLane.executeLatest {
            val stats = LocalVideoWallpaperManager.inspect(app)
            val plugins = PluginWallpaperManager.discoverProviders(app)
            activity.postIfAlive { if (activity.hasWindowFocus()) showMenu(stats, plugins) }
        }
    }

    fun close() = ioLane.shutdownNow()

    private fun showMenu(stats: LocalVideoWallpaperManager.StorageStats, plugins: List<PluginWallpaperManager.ProviderInfo>) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: String, action: () -> Unit) { labels.add(label); actions.add(action) }

        add(activity.getString(R.string.local_video_starter_pack), ::startStarterPackDownload)
        add(activity.getString(R.string.local_video_browse_presets), ::openPresetPickerAsync)
        if (plugins.isNotEmpty()) {
            val preferred = choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
                .takeIf { it.isNotEmpty() }?.let(ComponentName::unflattenFromString) ?: plugins[0].toComponentName()
            add(activity.getString(R.string.local_video_cache_plugin)) { startPluginVideoCache(preferred) }
        }
        if (stats.managedCount > 0) {
            add(activity.getString(R.string.local_video_use_now)) { activateLocalSourceNow(null) }
            add(activity.getString(R.string.local_video_manage_cached, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0))) {
                openCachedVideosAsync(stats)
            }
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.local_video_manager_title)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openPresetPickerAsync() {
        val app = activity.applicationContext
        val presets = LocalVideoWallpaperManager.PRESETS
        ioLane.executeLatest {
            val cached = BooleanArray(presets.size) { LocalVideoWallpaperManager.isCached(app, presets[it].url) }
            activity.postIfAlive {
                val labels = Array(presets.size) { i ->
                    val p = presets[i]
                    activity.getString(
                        if (cached[i]) R.string.local_video_preset_cached else R.string.local_video_preset_remote,
                        activity.getString(p.titleRes), p.approxMb
                    )
                }
                GlassDialogBuilder(activity)
                    .setTitle(R.string.local_video_browse_presets)
                    .setItems(labels) { _, which ->
                        val picked = presets.getOrNull(which) ?: return@setItems
                        if (cached[which]) activateLocalSourceNow(LocalVideoWallpaperManager.cachedFileName(picked.url))
                        else startSingleVideoDownload(picked.url, activity.getString(picked.titleRes))
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun openCachedVideosAsync(stats: LocalVideoWallpaperManager.StorageStats) {
        val app = activity.applicationContext
        val files = stats.managedFiles
        ioLane.executeLatest {
            val titles = files.map { LocalVideoWallpaperManager.titleFor(app, it) }
            val labels = files.mapIndexed { i, f ->
                app.getString(R.string.local_video_cached_item, titles[i], f.length() / (1024.0 * 1024.0))
            } + app.getString(R.string.local_video_clear_all)
            activity.postIfAlive {
                GlassDialogBuilder(activity)
                    .setTitle(activity.getString(R.string.local_video_manage_cached, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0)))
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which == files.size) {
                            AppExecutors.io().execute {
                                val cleared = LocalVideoWallpaperManager.clearManagedCache(app)
                                activity.postIfAlive {
                                    Toast.makeText(activity, activity.getString(R.string.local_video_cleared, cleared), Toast.LENGTH_SHORT).show()
                                    refreshSummary()
                                }
                            }
                        } else if (which in files.indices) {
                            val target = files[which]; val title = titles[which]
                            AppExecutors.io().execute {
                                if (LocalVideoWallpaperManager.deleteManagedVideo(app, target)) {
                                    activity.postIfAlive {
                                        Toast.makeText(activity, activity.getString(R.string.local_video_deleted, title), Toast.LENGTH_SHORT).show()
                                        refreshSummary()
                                    }
                                }
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun startStarterPackDownload() {
        val pack = LocalVideoWallpaperManager.PRESETS.subList(0, 3)
        val titles = pack.map { activity.getString(it.titleRes) }
        beginDownload(activity.getString(R.string.local_video_row_pack_progress, 1, pack.size, titles[0], 0), titles[0])
        LocalVideoWallpaperManager.downloadStarterPack(activity, pack, titles, object : LocalVideoWallpaperManager.PackCallback {
            override fun onProgress(index: Int, total: Int, title: String, percent: Int) {
                if (activity.isFinishing || activity.isDestroyed) return
                downloadStatus = activity.getString(R.string.local_video_row_pack_progress, index, total, title, percent)
                summaryView?.text = downloadStatus
            }
            override fun onComplete(downloadedCount: Int, skippedCount: Int, errorMessage: String?) {
                downloadActive = false; downloadStatus = null
                if (activity.isFinishing || activity.isDestroyed) return
                when {
                    downloadedCount > 0 || skippedCount > 0 ->
                        Toast.makeText(activity, activity.getString(R.string.local_video_pack_done, downloadedCount, skippedCount), Toast.LENGTH_LONG).show()
                    errorMessage != null -> Toast.makeText(activity, errorMessage, Toast.LENGTH_LONG).show()
                }
                refreshSummary()
            }
        })
    }

    private fun startSingleVideoDownload(url: String, title: String) {
        beginDownload(activity.getString(R.string.local_video_row_progress, title, 0), title)
        LocalVideoWallpaperManager.downloadVideo(activity, url, title, createCallback())
    }

    private fun startPluginVideoCache(component: ComponentName) {
        val label = activity.getString(R.string.wallpaper_aerial_views)
        beginDownload(activity.getString(R.string.local_video_row_progress, label, 0), label)
        LocalVideoWallpaperManager.cacheFromPlugin(activity, component, createCallback())
    }

    private fun beginDownload(initialStatus: String, toastLabel: String) {
        downloadActive = true; downloadStatus = initialStatus
        refreshSummary()
        Toast.makeText(activity, activity.getString(R.string.local_video_download_started, toastLabel), Toast.LENGTH_SHORT).show()
    }

    private fun createCallback() = object : LocalVideoWallpaperManager.DownloadCallback {
        override fun onProgress(itemTitle: String, percent: Int) {
            if (activity.isFinishing || activity.isDestroyed) return
            downloadStatus = activity.getString(R.string.local_video_row_progress, itemTitle, percent)
            summaryView?.text = downloadStatus
        }
        override fun onSuccess(file: File, itemTitle: String) {
            finishDownload(activity.getString(R.string.local_video_download_done, itemTitle), Toast.LENGTH_SHORT)
            if (!activity.isFinishing && !activity.isDestroyed) activateLocalSourceNow(file.name)
        }
        override fun onError(message: String) = finishDownload(message, Toast.LENGTH_LONG)
    }

    private fun finishDownload(message: String, length: Int) {
        downloadActive = false; downloadStatus = null
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(activity, message, length).show()
        refreshSummary()
    }
}
