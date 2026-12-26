package com.gathin.tvhome.settings

import android.content.Intent
import android.provider.Settings
import android.view.View
import android.widget.TextView
import com.gathin.tvhome.DefaultHome
import com.gathin.tvhome.HomeKeyService
import com.gathin.tvhome.HomeSettingsActivity
import com.gathin.tvhome.OpenOnStart
import com.gathin.tvhome.R
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.MemoryCleaner
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.library.AppPinLock

/**
 * Owns the System settings drawer subpage: default home role/accessibility status, hidden apps manager,
 * app PIN lock configuration, honest memory cleaner, Open-on-Start picker, and reset-to-theme action.
 */
internal class SystemSettingsPage(
    private val host: SettingsPageHost,
    private val onResetToThemeDefaults: () -> Unit
) {
    private var bound = false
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
    private var cachedHiddenAppCount = -1

    fun bind(page: View, summarySystem: TextView, hasOnTvChoices: Boolean): View {
        bound = true
        page.findViewById<View>(R.id.backSystem).setOnClickListener { host.navigateBack() }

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
        defaultHomeChoice.setOnClickListener { host.openIntent(Intent(host.activity, HomeSettingsActivity::class.java)) }
        homeHelperChoice.setOnClickListener { host.openIntent(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        page.findViewById<View>(R.id.hiddenAppsChoice).setOnClickListener { openHiddenAppsDialogAsync() }
        page.findViewById<View>(R.id.appLockChoice).setOnClickListener {
            AppPinLock.showConfigurePin(host.activity) { host.refreshAll(false) }
        }
        page.findViewById<View>(R.id.memoryBoostChoice).setOnClickListener {
            MemoryCleaner.runInteractive(host.activity) { res ->
                host.activity.postIfAlive {
                    memoryBoostBadge?.text = host.activity.getString(R.string.memory_boost_badge_fmt, res.after.kernelAvailMb)
                }
            }
        }

        if (host.initialConfig.openOnStartChoice) {
            openOnStartChoice.visibility = View.VISIBLE
            openOnStartChoice.setOnClickListener { openStartAppPickerAsync() }
        }
        followThemeChoice.setOnClickListener { onResetToThemeDefaults() }
        page.findViewById<View>(R.id.tvSettingsChoice).setOnClickListener {
            host.openIntent(SystemSettings.intent(host.activity, Settings.ACTION_SETTINGS))
        }

        refresh(hasOnTvChoices)
        refreshHomeStatus(summarySystem)
        applyHiddenAppsCountBadge()
        return defaultHomeChoice
    }

    fun refresh(hasOnTvChoices: Boolean) {
        if (!bound) return
        openOnStartValue.text = openOnStartLabel()
        appLockBadge?.text = if (!AppPinLock.hasPin(host.activity)) host.activity.getString(R.string.off)
        else {
            val n = AppCustomizationManager.getInstance(host.activity).lockedCount()
            if (n > 0) host.activity.getString(R.string.app_lock_count_fmt, n) else host.activity.getString(R.string.on)
        }
        val usingDefaults = !hasOnTvChoices
        followThemeChoice.isSelected = usingDefaults
        followThemeBadge.setText(if (usingDefaults) R.string.drawer_follow_theme_active else R.string.drawer_follow_theme_custom)
    }

    fun refreshHomeStatus(summarySystem: TextView) {
        val ctx = host.activity
        HomeKeyService.refreshHomeChoice()
        val resolved = DefaultHome.resolvedPackage(ctx)
        val direct = ctx.packageName == resolved
        val selected = direct || DefaultHome.holdsRole(ctx)
        val helper = HomeKeyService.redirectsHome(resolved)

        val (statusRes, badgeRes, colorRes) = when {
            direct -> Triple(R.string.home_status_direct, R.string.drawer_home_badge_ready, R.color.glass_success)
            selected && helper -> Triple(R.string.home_status_assisted, R.string.drawer_home_badge_assisted, R.color.glass_success)
            selected -> Triple(R.string.home_status_needs_helper, R.string.drawer_home_badge_action, R.color.drawer_status_warn)
            else -> Triple(R.string.home_status_not_selected, R.string.drawer_home_badge_off, R.color.drawer_status_warn)
        }
        val color = ctx.getColor(colorRes)
        summarySystem.text = ctx.getString(R.string.drawer_bullet_fmt, ctx.getString(badgeRes))
        summarySystem.setTextColor(color)

        if (bound) {
            defaultHomeStatus.setText(statusRes)
            defaultHomeBadge.setText(badgeRes)
            defaultHomeBadge.setTextColor(color)
            homeHelperChoice.visibility = if (selected && !direct) View.VISIBLE else View.GONE
        }
    }

    fun refreshMemoryBadgeAsync() {
        val app = host.activity.applicationContext
        AppExecutors.io().execute {
            val snap = MemoryCleaner.snapshot(app)
            host.activity.postIfAlive {
                if (bound) memoryBoostBadge?.text = host.activity.getString(R.string.memory_boost_badge_fmt, snap.kernelAvailMb)
            }
        }
    }

    fun refreshHiddenAppsCountAsync() {
        val app = host.activity.applicationContext
        AppExecutors.io().execute {
            val count = AppCustomizationManager.getInstance(app).hiddenPackages?.size ?: 0
            host.activity.postIfAlive { cachedHiddenAppCount = count; applyHiddenAppsCountBadge() }
        }
    }

    private fun applyHiddenAppsCountBadge() {
        val badge = hiddenAppsBadge ?: return
        if (!bound || cachedHiddenAppCount < 0) return
        badge.text = if (cachedHiddenAppCount == 0) host.activity.getString(R.string.drawer_hidden_apps_count_none)
        else host.activity.getString(R.string.drawer_hidden_apps_count_fmt, cachedHiddenAppCount)
    }

    private fun openStartAppPickerAsync() {
        val app = host.activity.applicationContext
        host.ioLane.executeLatest {
            val pm = app.packageManager
            val tv = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            val seen = HashSet<String>()
            val apps = pm.queryIntentActivities(tv, 0).mapNotNull { r ->
                val pkg = r.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == app.packageName || !seen.add(pkg)) null else r.loadLabel(pm).toString() to pkg
            }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
            host.activity.postIfAlive { showOpenOnStartPicker(apps) }
        }
    }

    private fun showOpenOnStartPicker(apps: List<Pair<String, String>>) {
        val labels = Array(apps.size + 1) { if (it == 0) host.activity.getString(R.string.off) else apps[it - 1].first }
        val current = host.choices.getString(OpenOnStart.KEY, "")
        val checked = apps.indexOfFirst { it.second == current }.let { if (it >= 0) it + 1 else 0 }
        host.showSingleChoice(R.string.open_on_start_label, labels, checked) { which ->
            if (which == 0) host.choices.edit().remove(OpenOnStart.KEY).apply()
            else {
                OpenOnStart.skipThisBoot(host.activity)
                host.choices.edit().putString(OpenOnStart.KEY, apps[which - 1].second).apply()
            }
            host.refreshAll(true)
        }
    }

    private fun openOnStartLabel(): String {
        val pkg = host.choices.getString(OpenOnStart.KEY, "").orEmpty()
        if (pkg.isEmpty()) return host.activity.getString(R.string.off)
        val pm = host.activity.packageManager
        return runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }

    private fun openHiddenAppsDialogAsync() {
        val app = host.activity.applicationContext
        host.ioLane.executeLatest {
            val mgr = AppCustomizationManager.getInstance(app)
            val hidden = mgr.hiddenPackages
            if (hidden.isNullOrEmpty()) {
                host.activity.postIfAlive { host.toast(R.string.no_hidden_apps) }
                return@executeLatest
            }
            val pkgs = ArrayList(hidden)
            val pm = app.packageManager
            val labels = Array(pkgs.size) { i ->
                val p = pkgs[i]
                runCatching { "${pm.getApplicationLabel(pm.getApplicationInfo(p, 0))} ($p)" }.getOrDefault(p)
            }
            host.activity.postIfAlive {
                GlassDialogBuilder(host.activity)
                    .setTitle(R.string.hidden_apps_title)
                    .setItems(labels) { _, which ->
                        val targetPkg = pkgs.getOrNull(which) ?: return@setItems
                        if (!mgr.setHidden(targetPkg, false)) {
                            host.toast(R.string.customization_save_failed, long = true); return@setItems
                        }
                        host.notifyChanged(false); refreshHiddenAppsCountAsync()
                        host.toast("${host.activity.getString(R.string.unhide_action)}: ${labels[which]}")
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }
}
