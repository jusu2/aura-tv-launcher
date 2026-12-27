package com.gathin.tvhome

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.DesktopBridge
import com.gathin.tvhome.core.LauncherPrefs
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.platform.AppLaunchRouter
import com.gathin.tvhome.settings.AppearanceMotionPages
import com.gathin.tvhome.settings.SettingsDrawerNavigator
import com.gathin.tvhome.settings.SettingsPageHost
import com.gathin.tvhome.settings.SystemSettingsPage
import com.gathin.tvhome.settings.WallpaperSettingsPage
import com.gathin.tvhome.wallpaper.WallpaperState

/**
 * Floating right-side liquid-glass Settings drawer coordinator.
 * Keeps the left 60% of the TV desktop visible for zero-recreate live preview while delegating
 * lazy ViewStub subpages to [AppearanceMotionPages], [WallpaperSettingsPage], and [SystemSettingsPage].
 */
class LauncherSettingsActivity : Activity() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LauncherLocale.wrap(base))
    }

    private lateinit var choices: SharedPreferences
    private lateinit var initialConfig: Config
    private val ioLane = LatestTaskExecutor.on(AppExecutors.io())
    private var reducedMotion: Boolean = false
    private var rtlMenuBar: Boolean = false

    private lateinit var drawerScrim: View
    private lateinit var drawerPanel: View
    private lateinit var drawerTitle: TextView
    private lateinit var drawerFooterHint: TextView
    private lateinit var navigator: SettingsDrawerNavigator
    private lateinit var summaryAppearance: TextView
    private lateinit var summaryWallpaper: TextView
    private lateinit var summaryMotion: TextView
    private lateinit var summarySystem: TextView

    private lateinit var appearanceMotion: AppearanceMotionPages
    private lateinit var wallpaperPage: WallpaperSettingsPage
    private lateinit var systemPage: SystemSettingsPage
    private var closing = false
    private var overlayAcquired = false

    private val wallpaperObserver = object : DesktopBridge.WallpaperObserver {
        override fun onWallpaperStateChanged(state: WallpaperState) =
            postIfAlive { wallpaperPage.onWallpaperStateChanged(state) }
        override fun onBackdropUpdated() =
            postIfAlive { wallpaperPage.refreshPreview() }
    }

    private val pageHost = object : SettingsPageHost {
        override val activity: Activity get() = this@LauncherSettingsActivity
        override val choices: SharedPreferences get() = this@LauncherSettingsActivity.choices
        override val initialConfig: Config get() = this@LauncherSettingsActivity.initialConfig
        override val ioLane: LatestTaskExecutor get() = this@LauncherSettingsActivity.ioLane
        override val animations: Boolean get() = appearanceMotion.animations
        override val reducedMotion: Boolean get() = this@LauncherSettingsActivity.reducedMotion
        override val rtlMenuBar: Boolean get() = this@LauncherSettingsActivity.rtlMenuBar
        override fun navigateBack(): Boolean = this@LauncherSettingsActivity.navigateBack()
        override fun setFooterHint(resId: Int) = drawerFooterHint.setText(resId)
        override fun notifyChanged(livePreview: Boolean) = this@LauncherSettingsActivity.notifyChanged(livePreview)
        override fun refreshAll(animateControls: Boolean) = this@LauncherSettingsActivity.refreshAll(animateControls)
        override fun showSingleChoice(titleRes: Int, labels: Array<String>, checked: Int, onPick: (Int) -> Unit) =
            this@LauncherSettingsActivity.showSingleChoice(titleRes, labels, checked, onPick)
        override fun openIntent(intent: Intent) = this@LauncherSettingsActivity.openIntent(intent)
        override fun toast(resId: Int, long: Boolean) = this@LauncherSettingsActivity.toast(resId, long)
        override fun toast(msg: String, long: Boolean) = this@LauncherSettingsActivity.toast(msg, long)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Motion.syncDisplayRefreshRate(this)
        setContentView(R.layout.activity_launcher_settings)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)

        choices = LauncherPrefs.settings(this)
        initialConfig = Config.cached(this) ?: Config.fastForColdStart(this)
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

        navigator = SettingsDrawerNavigator(resources.displayMetrics.density)
        appearanceMotion = AppearanceMotionPages(pageHost) { anim, reduced -> navigator.setMotion(anim, reduced) }
            .also { it.applyConfig(initialConfig) }
        wallpaperPage = WallpaperSettingsPage(pageHost)
        systemPage = SystemSettingsPage(pageHost, ::resetToThemeDefaults)
        navigator.setMotion(appearanceMotion.animations, reducedMotion)

        bindRootAndLazyPages(initialConfig)
        refreshAll(false)

        Motion.revealDrawer(drawerScrim, drawerPanel, appearanceMotion.animations, reducedMotion, rtlMenuBar)
        findViewById<View>(if (initialConfig.launcherSettingsButton) R.id.reorderChoice else R.id.navAppearance)
            ?.requestFocus()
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
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.APPEARANCE, findViewById(R.id.stubAppearance), navAppearance, appearanceMotion::bindAppearance)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.WALLPAPER, findViewById(R.id.stubWallpaper), navWallpaper, wallpaperPage::bind)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.MOTION, findViewById(R.id.stubMotion), navMotion, appearanceMotion::bindMotion)
        navigator.registerLazyPage(SettingsDrawerNavigator.Page.SYSTEM, findViewById(R.id.stubSystem), navSystem) { page ->
            systemPage.bind(page, summarySystem, hasOnTvChoices())
        }

        navAppearance.setOnClickListener { openSubpage(SettingsDrawerNavigator.Page.APPEARANCE, R.string.drawer_cat_appearance) }
        navWallpaper.setOnClickListener {
            openSubpage(SettingsDrawerNavigator.Page.WALLPAPER, R.string.drawer_cat_wallpaper)
            wallpaperPage.refreshPreview()
        }
        navMotion.setOnClickListener { openSubpage(SettingsDrawerNavigator.Page.MOTION, R.string.drawer_cat_motion) }
        navSystem.setOnClickListener {
            openSubpage(SettingsDrawerNavigator.Page.SYSTEM, R.string.drawer_cat_system)
            systemPage.refreshHomeStatus(summarySystem)
            systemPage.refreshHiddenAppsCountAsync()
            systemPage.refreshMemoryBadgeAsync()
        }
    }

    private fun openSubpage(page: SettingsDrawerNavigator.Page, titleRes: Int) {
        drawerTitle.setText(titleRes)
        navigator.navigateTo(page)
    }

    private fun navigateBack(): Boolean {
        if (!navigator.navigateBack()) return false
        drawerTitle.setText(R.string.launcher_settings)
        drawerFooterHint.setText(R.string.drawer_footer_hint)
        return true
    }

    private fun notifyChanged(livePreview: Boolean) {
        setResult(RESULT_OK)
        Config.invalidateCache()
        LauncherPrefs.bumpSettingsRevision(this)
        if (livePreview) DesktopBridge.notifySettingsChanged()
    }

    private fun refreshAll(animateControls: Boolean) {
        val anim = animateControls && appearanceMotion.animations && !reducedMotion
        summaryAppearance.text = appearanceMotion.appearanceSummary()
        summaryWallpaper.text = wallpaperPage.summaryText()
        summaryMotion.text = appearanceMotion.motionSummary()

        appearanceMotion.refresh(anim)
        wallpaperPage.refresh()
        systemPage.refresh(hasOnTvChoices())
    }

    private fun showSingleChoice(titleRes: Int, labels: Array<String>, checked: Int, onPick: (Int) -> Unit) {
        GlassDialogBuilder(this)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels, checked) { d, which -> d.dismiss(); onPick(which) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun resetToThemeDefaults() {
        if (!hasOnTvChoices()) return
        wallpaperPage.invalidatePendingPicks()
        choices.edit().apply { AppearanceMotionPages.RESET_KEYS.forEach(::remove) }.apply()
        Config.invalidateCache()
        val app = applicationContext
        ioLane.executeLatest {
            val current = Config.load(app)
            postIfAlive {
                initialConfig = current
                appearanceMotion.applyConfig(current)
                navigator.setMotion(appearanceMotion.animations, reducedMotion)
                notifyChanged(true); refreshAll(true); wallpaperPage.refreshPreview()
            }
        }
    }

    private fun hasOnTvChoices(): Boolean = AppearanceMotionPages.CHOICE_KEYS.any(choices::contains)

    private fun acquireDrawerDepth() {
        if (!overlayAcquired) {
            overlayAcquired = true
            DesktopBridge.acquireOverlay()
        }
    }

    private fun releaseDrawerDepth() {
        if (overlayAcquired) {
            overlayAcquired = false
            DesktopBridge.releaseOverlay()
        }
    }

    override fun onStart() {
        super.onStart()
        acquireDrawerDepth()
        DesktopBridge.addWallpaperObserver(wallpaperObserver)
    }

    override fun onResume() {
        super.onResume()
        acquireDrawerDepth()
        systemPage.refreshHomeStatus(summarySystem)
        wallpaperPage.refreshPreview()
    }

    override fun onStop() {
        DesktopBridge.removeWallpaperObserver(wallpaperObserver)
        wallpaperPage.clearPreview()
        releaseDrawerDepth()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!navigateBack()) closeDrawerSmoothly()
    }

    private fun closeDrawerSmoothly() {
        if (closing) return
        closing = true
        releaseDrawerDepth()
        Motion.dismissDrawer(drawerScrim, drawerPanel, appearanceMotion.animations, reducedMotion, rtlMenuBar) {
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Deterministically release translucent 1080p SwapChain VRAM when user leaves via Home/app switch.
        if (!closing && !isFinishing) finish()
    }

    override fun onDestroy() {
        DesktopBridge.removeWallpaperObserver(wallpaperObserver)
        if (::wallpaperPage.isInitialized) wallpaperPage.close()
        releaseDrawerDepth()
        if (::drawerPanel.isInitialized) GlassSurface.detach(drawerPanel)
        if (::navigator.isInitialized) navigator.clear()
        ioLane.shutdownNow()
        super.onDestroy()
    }

    private fun openIntent(intent: Intent) {
        AppLaunchRouter.openIntent(this, intent, longError = true)
    }

    private fun toast(resId: Int, long: Boolean = false) = GlassHud.show(this, resId, long)
    private fun toast(msg: String, long: Boolean = false) = GlassHud.show(this, msg, long)

    companion object {
        const val EXTRA_REORDER = "com.gathin.tvhome.extra.REORDER_FROM_SETTINGS"
    }
}
