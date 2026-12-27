package com.gathin.tvhome.home

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.gathin.tvhome.Config
import com.gathin.tvhome.PoetryCatalog
import com.gathin.tvhome.R
import com.gathin.tvhome.SculptedClock
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.WallpaperTone
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.platform.SystemStatsMonitor

/**
 * Owns Home screen header & top action bar wiring: architectural clock, greeting, poetry reveal,
 * hardware telemetry line, dynamic accent tinting, and RTL-aware top pill D-pad boundaries.
 */
internal class HomeHeaderBinder(
    private val activity: Activity,
    private val handler: Handler,
    private val ui: HomeStateMachine,
    private val cfgProvider: () -> Config,
    private val density: Float,
    private val host: Host
) {
    internal interface Host {
        fun openExternal(intent: Intent)
        fun showInputs()
        fun openLauncherSettings()
        fun showSettingsMenu()
        fun showTopMenu()
        fun toggleReorder()
        fun openLibrary(returnTarget: HomeStateMachine.LibraryReturn)
        fun focusFirstRowTile()
    }

    lateinit var topBarController: TopBarController
        private set
    lateinit var btnInputs: View
        private set
    lateinit var btnSettings: View
        private set
    lateinit var btnReorder: View
        private set
    lateinit var btnLibraryTop: View
        private set
    lateinit var btnVpn: TextView
        private set

    private lateinit var btnWifi: TextView
    private lateinit var headerTint: HeaderTintController
    private lateinit var statsMonitor: SystemStatsMonitor
    private var poetryView: TextView? = null
    private var stats: TextView? = null

    fun bind() {
        val cfg = cfgProvider()
        val greeting = activity.findViewById<TextView>(R.id.greeting)
        val poetry = activity.findViewById<TextView>(R.id.poetry).also { poetryView = it }
        val clockView = activity.findViewById<SculptedClock>(R.id.clock).apply {
            setMotionEnabled(cfg.animations && !cfg.reducedMotion)
            setTinted(!cfg.headerWhite)
        }
        val clockBlock = activity.findViewById<View>(R.id.leftBlock)
        val clockDivider = activity.findViewById<View>(R.id.clockDivider)
        val dateView = activity.findViewById<TextView>(R.id.date)
        val lunarDate = activity.findViewById<TextView>(R.id.lunarDate)
        val ampmView = activity.findViewById<TextView>(R.id.ampm)
        stats = activity.findViewById(R.id.stats)

        val (gCol, pCol, lCol) = intArrayOf(greeting.currentTextColor, poetry.currentTextColor, lunarDate.currentTextColor)
        val ampmCol = ampmView?.currentTextColor ?: 0xA8FFFFFF.toInt()
        val statsCol = stats?.currentTextColor ?: 0x8AFFFFFF.toInt()
        if (!cfg.showGreeting) greeting.visibility = View.GONE
        if (cfg.headerWhite) {
            dateView.setTextColor(Color.WHITE); clockDivider.setBackgroundColor(Color.WHITE); poetry.setTextColor(Color.WHITE)
            ampmView?.setTextColor(Color.WHITE)
        }
        if (cfg.lunarDate) lunarDate.visibility = View.VISIBLE
        if (cfg.dateBelowClock) moveDateBelowClock()

        headerTint = HeaderTintController(
            clockView, greeting, poetry, clockDivider, dateView, lunarDate,
            cfg.headerWhite, cfg.lunarDate, gCol, pCol, lCol,
            activity.findViewById(R.id.headerScrim),
            ampmView, stats, ampmCol, statsCol
        )
        statsMonitor = SystemStatsMonitor(activity) { line ->
            if (cfgProvider().showStats && stats != null && !line.contentEquals(stats!!.text)) stats!!.text = line
        }

        btnInputs = activity.findViewById(R.id.btnInputs)
        btnWifi = activity.findViewById(R.id.btnWifi)
        btnVpn = activity.findViewById(R.id.btnVpn)
        btnSettings = activity.findViewById(R.id.btnSettings)
        btnReorder = activity.findViewById(R.id.btnReorder)
        btnLibraryTop = activity.findViewById(R.id.btnLibraryTop)
        val topButtons = activity.findViewById<LinearLayout>(R.id.topButtons)

        topBarController = TopBarController(
            activity, handler, object : TopBarController.Host {
                override fun open(intent: Intent) = host.openExternal(intent)
                override fun openLibraryFromVpnPill() = host.openLibrary(HomeStateMachine.LibraryReturn.VPN_PILL)
            }, cfg, density, clockBlock, greeting, lunarDate,
            btnInputs, btnWifi, btnVpn, btnSettings, topButtons, headerTint
        )

        btnInputs.setOnClickListener { host.showInputs() }
        btnWifi.setOnClickListener { topBarController.openNetworkPill() }
        btnVpn.setOnClickListener { topBarController.openVpnPill() }
        btnWifi.setOnLongClickListener { host.openExternal(SystemSettings.intent(activity, Settings.ACTION_WIFI_SETTINGS)); true }

        val settingsText = btnSettings as TextView
        if (cfg.launcherSettingsButton) {
            settingsText.setText(R.string.launcher_settings)
            settingsText.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_home_settings_pill, 0, 0, 0)
        }
        btnSettings.setOnClickListener { if (cfgProvider().launcherSettingsButton) host.openLauncherSettings() else host.showSettingsMenu() }
        btnSettings.setOnLongClickListener { host.showSettingsMenu(); true }
        btnReorder.setOnClickListener { host.toggleReorder() }
        btnReorder.visibility = if (cfg.reorderButton) View.VISIBLE else View.GONE
        if (!cfg.showNetworkPill) btnWifi.visibility = View.GONE
        btnLibraryTop.setOnClickListener { host.openLibrary(HomeStateMachine.LibraryReturn.TOP_BAR) }
        btnLibraryTop.visibility = if (cfg.libraryButton && cfg.appLibrary) View.VISIBLE else View.GONE

        if (cfg.topMenu) {
            btnInputs.visibility = View.GONE; btnWifi.visibility = View.GONE
            settingsText.setText(R.string.settings)
            settingsText.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_settings, 0, 0, 0)
            if (!cfg.iconOnlyButtons) topBarController.makeIconOnly(settingsText)
            btnSettings.setOnClickListener { host.showTopMenu() }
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

        val rtlMenuBar = activity.resources.getBoolean(R.bool.rtl_menu_bar)
        val pillKeys = View.OnKeyListener { v, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            val cur = cfgProvider()
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (cur.animations) Motion.edgeBump(v, 0, -1, cur.reducedMotion)
                return@OnKeyListener true
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                host.focusFirstRowTile(); return@OnKeyListener true
            }
            val first = if (btnInputs.visibility == View.VISIBLE) R.id.btnInputs else topBarController.firstTopButton().id
            val left = if (rtlMenuBar) R.id.btnSettings else first
            val right = if (rtlMenuBar) first else R.id.btnSettings
            val hitLeft = code == KeyEvent.KEYCODE_DPAD_LEFT && v.id == left
            val hitRight = code == KeyEvent.KEYCODE_DPAD_RIGHT && v.id == right
            if (hitLeft || hitRight) {
                if (cur.animations) Motion.edgeBump(v, if (hitLeft) -1 else 1, 0, cur.reducedMotion)
                return@OnKeyListener true
            }
            false
        }
        listOf(btnInputs, btnWifi, btnVpn, btnSettings, btnReorder, btnLibraryTop).forEach { it.setOnKeyListener(pillKeys) }
        topBarController.addTopBarAppsAsync(cfg.topBarApps, cfg.launchActions, pillKeys)
        FocusMotion.install(activity.window.decorView)
    }

    fun applyWallpaperTone(tone: WallpaperTone, animate: Boolean) {
        if (!::headerTint.isInitialized) return
        headerTint.applyTone(tone, animate && (ui.isResumed || SettingsLiveBridge.isOverlayOpen()))
        GlassSurface.updateAccent(tone.accent)
    }

    fun applyAppHeaderAccent(color: Int) {
        val cfg = cfgProvider()
        if (color != 0) applyDynamicHeaderColor(ColorEngine.tuneAccentForHeader(color), cfg.animations && !cfg.reducedMotion)
    }

    fun applyDynamicHeaderColor(accent: Int, animate: Boolean) {
        if (!::headerTint.isInitialized) return
        headerTint.apply(accent, animate && ui.isResumed)
        GlassSurface.updateAccent(accent)
    }

    fun onResume() {
        topBarController.updateGreeting()
        PoetryCatalog.nextLine(activity) { line ->
            val cfg = cfgProvider()
            if (!activity.isDestroyed) poetryView?.let { Motion.revealVerse(it, line, cfg.animations && ui.isResumed, cfg.reducedMotion) }
        }
        if (cfgProvider().showStats) { stats?.visibility = View.VISIBLE; statsMonitor.start() }
    }

    fun onPause() {
        headerTint.finishAnimation()
        poetryView?.apply { animate().cancel(); alpha = 1f; translationY = 0f }
        statsMonitor.stop()
        if (!cfgProvider().showStats) stats?.visibility = View.GONE
    }

    fun onStop() = topBarController.onStop()

    fun onDestroy() {
        if (::statsMonitor.isInitialized) statsMonitor.stop()
        if (::headerTint.isInitialized) headerTint.finishAnimation()
    }

    fun updateClockVisibility() { if (::topBarController.isInitialized) topBarController.updateClockVisibility() }
    fun updateGreeting() = topBarController.updateGreeting()
    fun applyNetworkStatus(status: NetworkStatus) = topBarController.applyNetworkStatus(status)
    fun hasWifiNoInternetTint(): Boolean = ::topBarController.isInitialized && topBarController.hasWifiNoInternetTint()

    private fun moveDateBelowClock() {
        val column = activity.findViewById<View>(R.id.date).parent as View
        val clockRow = activity.findViewById<View>(R.id.clock).parent as View
        val clockColumn = clockRow.parent as LinearLayout
        (column.parent as ViewGroup).removeView(column)
        activity.findViewById<View>(R.id.clockDivider).visibility = View.GONE
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Math.round(4 * density)
            if (activity.resources.getBoolean(R.bool.rtl_menu_bar)) {
                gravity = Gravity.RIGHT
                (clockRow.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.RIGHT
            }
        }
        clockColumn.addView(column, clockColumn.indexOfChild(clockRow) + 1, lp)
    }
}
