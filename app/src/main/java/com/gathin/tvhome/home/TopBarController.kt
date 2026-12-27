package com.gathin.tvhome.home

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.gathin.tvhome.Config
import com.gathin.tvhome.Lunar
import com.gathin.tvhome.R
import com.gathin.tvhome.SculptedClock
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.glass.ClockToneTokens
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.HeaderDefaults
import com.gathin.tvhome.glass.HeaderToneTokens
import com.gathin.tvhome.glass.applyTextShadow
import com.gathin.tvhome.library.AppArtworkLoader
import com.gathin.tvhome.library.AppCatalog
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import com.gathin.tvhome.platform.AppLaunchRouter
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.platform.VpnBadge
import java.util.Calendar
import java.util.Locale

/** Pure consumer for top-bar typography, clock digits, divider, and header scrim powered by [HeaderToneTokens]. */
internal class HeaderTintController(
    private val clockView: SculptedClock?,
    private val greeting: TextView?,
    private val poetry: TextView?,
    private val clockDivider: View?,
    private val dateView: TextView?,
    private val lunarDate: TextView?,
    private val lunar: Boolean,
    val defaults: HeaderDefaults,
    private val headerScrim: View? = null,
    private val ampmView: TextView? = null,
    private val statsView: TextView? = null
) {
    private var dynamicAccentColor = 0
    private var darkInkMode = false
    private var sG = 0; private var sP = 0; private var sDiv = 0; private var sDate = 0; private var sLunar = 0
    private var sAmPm = 0; private var sStats = 0
    private var tG = defaults.greeting; private var tP = defaults.poetry
    private var tDiv = 0; private var tDate = 0; private var tLunar = defaults.lunar
    private var tAmPm = defaults.ampm; private var tStats = defaults.stats
    private var animator: ValueAnimator? = null

    fun restingGreetingColor(): Int = if (dynamicAccentColor != 0 || darkInkMode) tG else defaults.greeting
    fun isAnimating(): Boolean = animator?.isRunning == true

    fun applyTokens(clockTokens: ClockToneTokens, tokens: HeaderToneTokens, accent: Int, animate: Boolean) {
        clockView?.applyToneTokens(clockTokens)
        if (animate && accent != 0 && accent == dynamicAccentColor && tokens.darkInk == darkInkMode) return
        animator?.cancel()

        tG = tokens.greeting
        tP = tokens.poetry
        tDiv = tokens.divider
        tDate = tokens.date
        tLunar = tokens.lunar
        tAmPm = tokens.ampm
        tStats = tokens.stats

        val d = greeting?.resources?.displayMetrics?.density ?: 1f
        greeting?.applyTextShadow(tokens.shadow, d)
        poetry?.applyTextShadow(tokens.shadow, d)
        dateView?.applyTextShadow(tokens.shadow, d)
        lunarDate?.applyTextShadow(tokens.shadow, d)
        ampmView?.applyTextShadow(tokens.ampmShadow, d)
        statsView?.applyTextShadow(tokens.statsShadow, d)
        animateScrimAlpha(tokens.scrimAlpha, animate)

        if (tokens.applyCalendarAlways || !animate || (dynamicAccentColor == 0 && !darkInkMode)) {
            dynamicAccentColor = accent; darkInkMode = tokens.darkInk
            applyColors(tG, tP, tDiv, tDate, tLunar, tAmPm, tStats, applyCalAlways = tokens.applyCalendarAlways)
            return
        }
        sG = greeting?.currentTextColor ?: tG
        sP = poetry?.currentTextColor ?: tP
        sDiv = (clockDivider?.background as? ColorDrawable)?.color ?: tDiv
        sDate = dateView?.currentTextColor ?: tDate
        sLunar = lunarDate?.currentTextColor ?: tLunar
        sAmPm = ampmView?.currentTextColor ?: tAmPm
        sStats = statsView?.currentTextColor ?: tStats
        dynamicAccentColor = accent; darkInkMode = tokens.darkInk
        val anim = MotionTransitions.animateColor(animator, Motion.HEADER_TINT_MS) { f ->
            applyColors(
                ColorEngine.lerpArgb(sG, tG, f), ColorEngine.lerpArgb(sP, tP, f),
                ColorEngine.lerpArgb(sDiv, tDiv, f), ColorEngine.lerpArgb(sDate, tDate, f),
                ColorEngine.lerpArgb(sLunar, tLunar, f), ColorEngine.lerpArgb(sAmPm, tAmPm, f),
                ColorEngine.lerpArgb(sStats, tStats, f), applyCalAlways = false
            )
        }
        animator = anim
    }

    private fun animateScrimAlpha(targetAlpha: Float, animate: Boolean) {
        val scrim = headerScrim ?: return
        scrim.animate().cancel()
        if (!animate) scrim.alpha = targetAlpha
        else scrim.animate().alpha(targetAlpha).setDuration(Motion.HEADER_TINT_MS.toLong()).setInterpolator(Motion.DECEL_SOFT).start()
    }

    private fun applyColors(g: Int, p: Int, div: Int, date: Int, l: Int, ampm: Int, st: Int, applyCalAlways: Boolean) {
        greeting?.let { if (it.currentTextColor != g) it.setTextColor(g) }
        poetry?.let { if (it.currentTextColor != p) it.setTextColor(p) }
        clockDivider?.setBackgroundColor(div)
        dateView?.let { if (it.currentTextColor != date) it.setTextColor(date) }
        ampmView?.let { if (it.currentTextColor != ampm) it.setTextColor(ampm) }
        statsView?.let { if (it.currentTextColor != st) it.setTextColor(st) }
        if (applyCalAlways || lunar) lunarDate?.let { if (it.currentTextColor != l) it.setTextColor(l) }
    }

    fun finishAnimation() {
        animator?.let { if (it.isStarted) it.end() }
        animator = null
    }
}

/** Owns the top status bar: localized greeting, calendars, clock validity polling, Wi-Fi/VPN pills, and top-bar apps. */
internal class TopBarController(
    private val activity: Activity,
    private val handler: Handler,
    private val host: Host,
    cfg: Config,
    private val density: Float,
    private val clockBlock: View,
    private val greeting: TextView,
    private val lunarDate: TextView,
    private val btnInputs: View,
    private val btnWifi: TextView,
    private val btnVpn: TextView,
    private val btnSettings: View,
    private val topButtons: ViewGroup,
    private val headerTint: HeaderTintController?
) {
    interface Host {
        fun open(intent: Intent)
        fun openLibraryFromVpnPill()
    }

    private data class ResolvedTopApp(val pkg: String, val logo: Drawable, val label: CharSequence)

    private val lunar = cfg.lunarDate
    private val animations = cfg.animations
    private val reducedMotion = cfg.reducedMotion
    private val lunarOffset = Lunar.offsetFor(cfg.lunarUtcOffset, Locale.getDefault())
    private val greetingName = cfg.greetingName
    private val vpnApp = cfg.vpnApp
    private val vpnPill = cfg.vpnPill && !cfg.topMenu
    private val appLibraryEnabled = cfg.appLibrary
    private val wifiIconOnly = cfg.iconOnlyButtons && cfg.wifiLabelWidth <= 0
    private val wifiPlainTint: ColorStateList? = if (cfg.wifiStatusColor) btnWifi.compoundDrawableTintList else null
    private val wifiOnlineTint: ColorStateList? = if (cfg.wifiStatusColor) activity.getColorStateList(R.color.pill_icon_online) else null
    private val wifiNoInternetTint: ColorStateList? =
        if (cfg.wifiStatusColor && cfg.wifiStatusWarnings) activity.getColorStateList(R.color.pill_icon_no_internet) else null
    private val wifiOfflineTint: ColorStateList? =
        if (cfg.wifiStatusColor && cfg.wifiStatusWarnings) activity.getColorStateList(R.color.pill_icon_offline) else null

    private var wifiIcon = 0
    private var vpnPillState = VpnBadge.PILL_HIDDEN
    private val topAppButtons = ArrayList<View>()
    private val clockCheck = Runnable { updateClockVisibility() }

    fun hasWifiNoInternetTint(): Boolean = wifiNoInternetTint != null
    fun currentNetworkLabel(): CharSequence? = if (wifiIconOnly) btnWifi.contentDescription else btnWifi.text
    fun onStop() = handler.removeCallbacks(clockCheck)

    fun updateClockVisibility() {
        val valid = System.currentTimeMillis() >= TIME_VALID_AFTER_MS
        clockBlock.visibility = if (valid) View.VISIBLE else View.INVISIBLE
        handler.removeCallbacks(clockCheck)
        if (valid) updateGreeting() else handler.postDelayed(clockCheck, 1_000L)
    }

    fun updateGreeting() {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val res = greetingResourceFor(hour, activity.resources.configuration.locales[0])
        greeting.text = if (greetingName.isEmpty()) activity.getString(res)
        else activity.getString(R.string.greeting_with_name, activity.getString(res), greetingName)
        if (headerTint != null && !headerTint.isAnimating()) greeting.setTextColor(headerTint.restingGreetingColor())
        if (lunar) lunarDate.text = Lunar.today(activity.resources, lunarOffset)
    }

    fun firstTopButton(): View {
        for (i in 0 until topButtons.childCount) {
            val button = topButtons.getChildAt(i)
            if (button !== btnInputs && button.visibility == View.VISIBLE) return button
        }
        return btnSettings
    }

    fun addTopBarAppsAsync(packages: List<String>?, launchActions: Map<String, String>, pillKeys: View.OnKeyListener) {
        if (packages.isNullOrEmpty()) return
        val app = activity.applicationContext
        val size = Math.round(22 * density)
        AppExecutors.io().execute {
            val pm = app.packageManager
            val resolved = packages.mapNotNull { pkg ->
                AppLaunchRouter.resolvePackageIntent(app, pkg, launchActions = launchActions) ?: return@mapNotNull null
                val logo = AppArtworkLoader.loadCappedAppIcon(app, pm, null, pkg, maxOf(size * 2, 64)) ?: return@mapNotNull null
                ResolvedTopApp(pkg, logo, AppCatalog.displayLabel(app, pkg))
            }
            if (resolved.isEmpty()) return@execute
            activity.postIfAlive {
                val rtlMenu = activity.resources.getBoolean(R.bool.rtl_menu_bar)
                for (item in resolved) {
                    val button = (activity.layoutInflater.inflate(R.layout.top_app_button, topButtons, false) as TextView).apply {
                        id = View.generateViewId()
                        item.logo.setBounds(0, 0, size, size)
                        setCompoundDrawablesRelative(item.logo, null, null, null)
                        compoundDrawableTintList = null
                        contentDescription = item.label
                        setOnClickListener {
                            AppLaunchRouter.openPackage(
                                context = activity,
                                pkg = item.pkg,
                                label = item.label.toString(),
                                anchor = this,
                                launchActions = launchActions,
                                animations = animations,
                                reducedMotion = reducedMotion
                            )
                        }
                        setOnKeyListener(pillKeys)
                    }
                    topButtons.addView(button, maxOf(0, topButtons.indexOfChild(if (rtlMenu) btnVpn else btnWifi)))
                    topAppButtons.add(button)
                }
            }
        }
    }

    fun makeIconOnly(pill: TextView) {
        pill.contentDescription = pill.text
        pill.text = null
        pill.maxWidth = Int.MAX_VALUE
        val pad = Math.round(9 * density)
        pill.setPaddingRelative(pad, 0, pad, 0)
        pill.compoundDrawablePadding = 0
        pill.layoutParams.width = Math.round(40 * density)
    }

    fun applyNetworkStatus(status: NetworkStatus) {
        val vpn = status.vpn; val online = status.online; val validated = status.validated
        var text = when {
            !online -> activity.getString(R.string.offline)
            status.ethernet -> activity.getString(R.string.ethernet)
            status.ssid != null -> status.ssid
            else -> activity.getString(R.string.wifi)
        }
        val icon = if (status.ethernet && online) R.drawable.ic_ethernet else R.drawable.ic_wifi
        val vpnDown = !vpn && online && vpnApp.isNotEmpty()
        if (vpnPill) updateVpnPill(vpn)
        if ((vpn || vpnDown) && !vpnPill) {
            val badge = activity.getString(if (vpn) R.string.vpn else R.string.vpn_off)
            val span = VpnBadge(if (vpn) activity.getDrawable(R.drawable.ic_lock) else null, density)
            val paint = btnWifi.paint
            val compound = btnWifi.compoundDrawablesRelative
            val iconRoom = if (compound[0] != null) compound[0].intrinsicWidth + btnWifi.compoundDrawablePadding else 0
            val room = btnWifi.maxWidth - btnWifi.paddingStart - btnWifi.paddingEnd - iconRoom -
                span.getSize(paint, badge, 0, badge.length, null) - paint.measureText(" ") - 2 * density
            val name = TextUtils.ellipsize(text, paint, maxOf(0f, room), TextUtils.TruncateAt.END).toString()
            text = if ((name.length < text.length && name.length < 5) || icon == R.drawable.ic_ethernet) "" else name
            val label = SpannableString("$text $badge").apply {
                setSpan(span, text.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (!TextUtils.equals(btnWifi.text, label)) btnWifi.text = label
        } else if (!TextUtils.equals(btnWifi.text, text)) btnWifi.text = text

        if (wifiIconOnly) { btnWifi.contentDescription = btnWifi.text; btnWifi.text = null }
        if (icon != wifiIcon) { wifiIcon = icon; btnWifi.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0) }
        val tint = when {
            wifiNoInternetTint != null -> if (!online) wifiOfflineTint else if (validated) wifiOnlineTint else wifiNoInternetTint
            online -> wifiOnlineTint
            else -> wifiPlainTint
        }
        if (wifiOnlineTint != null && btnWifi.compoundDrawableTintList !== tint) btnWifi.compoundDrawableTintList = tint
    }

    fun openNetworkPill() {
        val i = if (vpnPill) null else vpnAppIntent()
        host.open(i ?: SystemSettings.intent(activity, Settings.ACTION_WIFI_SETTINGS))
    }

    fun openVpnPill() {
        val i = vpnAppIntent()
        if (i != null || !appLibraryEnabled) host.open(i ?: SystemSettings.intent(activity, Settings.ACTION_VPN_SETTINGS))
        else host.openLibraryFromVpnPill()
    }

    private fun vpnAppIntent(): Intent? {
        if (vpnApp.isEmpty()) return null
        val pm = activity.packageManager
        return pm.getLeanbackLaunchIntentForPackage(vpnApp) ?: pm.getLaunchIntentForPackage(vpnApp)
    }

    private fun updateVpnPill(vpn: Boolean) {
        val state = VpnBadge.pillState(vpn, vpnAppIntent() != null)
        if (state == VpnBadge.PILL_HIDDEN) {
            if (btnVpn.visibility == View.GONE) return
            val focused = btnVpn.hasFocus()
            btnVpn.visibility = View.GONE
            if (focused) (if (btnWifi.visibility == View.VISIBLE) btnWifi else firstTopButton()).requestFocus()
            return
        }
        if (state != vpnPillState) {
            vpnPillState = state
            val up = state == VpnBadge.PILL_UP
            val ink = ColorStateList.valueOf(if (up) VpnBadge.INK else VpnBadge.INK_OFF)
            btnVpn.setText(if (up) R.string.vpn else R.string.vpn_off)
            btnVpn.setTextColor(ink)
            btnVpn.background = VpnBadge.pillBackground(up, density)
            btnVpn.setCompoundDrawablesRelativeWithIntrinsicBounds(if (up) R.drawable.ic_lock else 0, 0, 0, 0)
            btnVpn.compoundDrawableTintList = ink
        }
        btnVpn.visibility = View.VISIBLE
    }

    companion object {
        private const val TIME_VALID_AFTER_MS = 1_735_689_600_000L

        fun greetingResourceFor(hour: Int, locale: Locale?): Int {
            val lang = locale?.language.orEmpty()
            val country = locale?.country.orEmpty()
            return when {
                lang == "in" || lang == "id" -> when {
                    hour < 10 -> R.string.good_morning; hour < 15 -> R.string.good_afternoon
                    hour < 18 -> R.string.good_evening; else -> R.string.good_night
                }
                (lang == "es" && country == "ES") || lang == "ca" -> when {
                    hour < 6 -> R.string.good_night; hour < 12 -> R.string.good_morning
                    hour < 21 -> R.string.good_afternoon; else -> R.string.good_night
                }
                lang == "da" -> when {
                    hour < 5 -> R.string.good_night; hour < 11 -> R.string.good_morning
                    hour < 12 -> R.string.good_forenoon; hour < 18 -> R.string.good_afternoon
                    hour < 22 -> R.string.good_evening; else -> R.string.good_night
                }
                lang == "zh" -> when {
                    hour < 5 -> R.string.good_night; hour < 11 -> R.string.good_morning
                    hour < 14 -> R.string.good_noon; hour < 18 -> R.string.good_afternoon
                    hour < 23 -> R.string.good_evening; else -> R.string.good_night
                }
                else -> when {
                    hour < 5 -> R.string.good_night; hour < 12 -> R.string.good_morning
                    hour < 17 -> R.string.good_afternoon; hour < 22 -> R.string.good_evening
                    else -> R.string.good_night
                }
            }
        }
    }
}
