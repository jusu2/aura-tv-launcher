package com.gathin.tvhome.home

import com.gathin.tvhome.DockSlots
import com.gathin.tvhome.platform.AppLaunchRouter
import com.gathin.tvhome.platform.VpnBadge
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.postIfAlive
import java.util.Calendar
import java.util.Locale
import java.util.function.IntConsumer

import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.LastOpened
import com.gathin.tvhome.Lunar
import com.gathin.tvhome.Order
import com.gathin.tvhome.R
import com.gathin.tvhome.SculptedClock
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.WallpaperTone
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionTransitions
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.wallpaper.BackdropController

/** Coordinates top-bar typography, clock digits, divider, and header scrim with luminance-adaptive Linear-RGB blending. */
class HeaderTintController(
    private val clockView: SculptedClock?,
    private val greeting: TextView?,
    private val poetry: TextView?,
    private val clockDivider: View?,
    private val dateView: TextView?,
    private val lunarDate: TextView?,
    private val headerWhite: Boolean,
    private val lunar: Boolean,
    private val greetingOriginalColor: Int,
    private val poetryOriginalColor: Int,
    private val lunarOriginalColor: Int,
    private val headerScrim: View? = null,
    private val ampmView: TextView? = null,
    private val statsView: TextView? = null,
    private val ampmOriginalColor: Int = 0xA8FFFFFF.toInt(),
    private val statsOriginalColor: Int = 0x8AFFFFFF.toInt()
) {
    private var dynamicAccentColor = 0
    private var darkInkMode = false
    private var sG = 0; private var sP = 0; private var sDiv = 0; private var sDate = 0; private var sLunar = 0
    private var sAmPm = 0; private var sStats = 0
    private var tG = 0; private var tP = 0; private var tDiv = 0; private var tDate = 0; private var tLunar = 0
    private var tAmPm = ampmOriginalColor; private var tStats = statsOriginalColor
    private var animator: ValueAnimator? = null

    fun restingGreetingColor(): Int = if (dynamicAccentColor != 0 || darkInkMode) tG else greetingOriginalColor
    fun isAnimating(): Boolean = animator?.isRunning == true

    fun apply(accent: Int, animate: Boolean) = applyTone(WallpaperTone(accent, 0f, 0f), animate)

    internal fun applyTone(tone: WallpaperTone, animate: Boolean) {
        val accent = tone.accent
        val useDarkInk = tone.isBrightTop
        clockView?.setWallpaperTone(accent, useDarkInk)
        if (animate && accent != 0 && accent == dynamicAccentColor && useDarkInk == darkInkMode) return
        animator?.cancel()

        val d = greeting?.resources?.displayMetrics?.density ?: 1f
        if (useDarkInk) {
            // Bright daylight / sunlit / snow wallpaper -> deep editorial harmonic ink (>10:1 contrast) + remove heavy dark top scrim.
            val ink = ColorEngine.deepHarmonicInk(accent)
            tG = ColorEngine.withAlpha(ink, 0xEA)
            tP = ColorEngine.withAlpha(ink, 0xDC)
            tDiv = ColorEngine.withAlpha(ink, 0x4C)
            tDate = ColorEngine.withAlpha(ink, 0xEE)
            tLunar = ColorEngine.withAlpha(ink, 0xC0)
            tAmPm = ColorEngine.withAlpha(ink, 0xCC)
            tStats = ColorEngine.withAlpha(ink, 0xB8)
            updateShadows(d, brightScene = true, strongDarkShadow = false)
            animateScrimAlpha(0.04f, animate)
        } else if (accent == 0) {
            dynamicAccentColor = 0; darkInkMode = false
            tG = greetingOriginalColor; tP = poetryOriginalColor
            tDiv = if (headerWhite) Color.WHITE else 0x38FFFFFF
            tDate = if (headerWhite) Color.WHITE else 0xB8FFFFFF.toInt()
            tLunar = lunarOriginalColor
            tAmPm = if (headerWhite) Color.WHITE else ampmOriginalColor
            tStats = statsOriginalColor
            updateShadows(d, brightScene = false, strongDarkShadow = tone.isMixedBrightTop)
            animateScrimAlpha(if (tone.isMixedBrightTop) 0.78f else 0.82f, animate)
            applyColors(tG, tP, tDiv, tDate, tLunar, tAmPm, tStats, applyCalAlways = true)
            return
        } else {
            // Dark / twilight / mixed-bright wallpaper -> luminous porcelain typography harmonized visibly with wallpaper palette.
            val mixed = tone.isMixedBrightTop
            val tintHi = ColorEngine.luminousHarmonicTint(accent, if (mixed) 0.18f else 0.30f)
            val tintMid = ColorEngine.luminousHarmonicTint(accent, if (mixed) 0.22f else 0.38f)
            val tintDiv = ColorEngine.luminousHarmonicTint(accent, 0.48f)
            tG = if (headerWhite) Color.WHITE else ColorEngine.withAlpha(tintMid, 0xF2)
            tP = if (headerWhite) Color.WHITE else ColorEngine.withAlpha(tintHi, if (mixed) 0xEB else 0xDC)
            tDiv = if (headerWhite) Color.WHITE else ColorEngine.withAlpha(tintDiv, 0x62)
            tDate = if (headerWhite) Color.WHITE else ColorEngine.withAlpha(tintHi, 0xF2)
            tLunar = ColorEngine.withAlpha(tintMid, 0xBE)
            tAmPm = if (headerWhite) Color.WHITE else ColorEngine.withAlpha(tintMid, 0xC4)
            tStats = ColorEngine.withAlpha(tintHi, 0xA8)
            updateShadows(d, brightScene = false, strongDarkShadow = mixed)
            animateScrimAlpha(if (mixed) 0.88f else 0.76f, animate)
        }

        if (!animate || (dynamicAccentColor == 0 && !darkInkMode)) {
            dynamicAccentColor = accent; darkInkMode = useDarkInk
            applyColors(tG, tP, tDiv, tDate, tLunar, tAmPm, tStats, applyCalAlways = false)
            return
        }
        sG = greeting?.currentTextColor ?: tG
        sP = poetry?.currentTextColor ?: tP
        sDiv = (clockDivider?.background as? ColorDrawable)?.color ?: tDiv
        sDate = dateView?.currentTextColor ?: tDate
        sLunar = lunarDate?.currentTextColor ?: tLunar
        sAmPm = ampmView?.currentTextColor ?: tAmPm
        sStats = statsView?.currentTextColor ?: tStats
        dynamicAccentColor = accent; darkInkMode = useDarkInk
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

    private fun updateShadows(d: Float, brightScene: Boolean, strongDarkShadow: Boolean) {
        val shadowCol = when {
            brightScene -> 0xA8FFFFFF.toInt()
            strongDarkShadow -> 0xB4000000.toInt()
            else -> 0x82000000.toInt()
        }
        val radius = when {
            brightScene -> 6f * d
            strongDarkShadow -> 7f * d
            else -> 5f * d
        }
        greeting?.setShadowLayer(radius, 0f, 1f * d, shadowCol)
        poetry?.setShadowLayer(radius, 0f, 1f * d, shadowCol)
        dateView?.setShadowLayer(radius, 0f, 1f * d, shadowCol)
        lunarDate?.setShadowLayer(radius, 0f, 1f * d, shadowCol)
        ampmView?.setShadowLayer(radius * 0.85f, 0f, 1f * d, shadowCol)
        statsView?.setShadowLayer(radius * 0.80f, 0f, 1f * d, shadowCol)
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
                runCatching {
                    val info = pm.getApplicationInfo(pkg, 0)
                    ResolvedTopApp(pkg, info.loadIcon(pm), info.loadLabel(pm))
                }.getOrNull()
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

/** Owns tile reorder mode and dock-slot editing state machines with async Order persistence. */
internal class ReorderController(
    private val activity: Activity,
    private val adapter: AppAdapter,
    private val host: Host,
    cfg: Config,
    private val rtlAppGrid: Boolean
) {
    interface Host {
        fun focusedTilePosition(): Int
        fun currentFocus(): View?
        fun isGridFocused(): Boolean
        fun lastFocused(): Int
        fun focusTile(position: Int)
        fun refocusAfterLayout(position: Int)
        fun keepScroll(change: Runnable)
        fun dimOthers()
        fun onLibraryRequested()
        fun setReorderVisuals(active: Boolean)
    }

    private val columns = cfg.columns
    private val singleRow = cfg.singleRow
    private val dockApps = cfg.dockApps
    private val fillDockLeavesSlots = !cfg.fillDock

    private var reordering = false
    private var movingKey: String? = null
    private var orderAtStart: List<String>? = null
    private var dockInSession: MutableSet<String>? = null
    private var dockedAtStart = 0
    private var dockEditing = false
    private var dockEditSlot = -1
    private var dockEditAppKey: String? = null

    fun isReordering(): Boolean = reordering

    fun tileAlpha(pos: Int): Float = when {
        movingKey != null -> if (pos >= 0 && movingKey == adapter.keyAt(pos)) 1f else 0.45f
        dockEditSlot >= 0 && pos in 0 until columns && pos != dockEditSlot -> 0.45f
        else -> 1f
    }

    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!reordering) return false
        if (dockEditing) return dispatchDockEdit(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        val code = event.keyCode
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        if (movingKey != null) {
            return when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (down) moveBy(code); true
                }
                else -> if (ok || back) { if (!down) drop(); true } else false
            }
        }
        if (back) { if (!down) endReorder(); return true }
        val focus = host.currentFocus()
        if (ok && focus != null && focus.id == R.id.btnLibrary) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) { endReorder(); host.onLibraryRequested() }
            return true
        }
        val pos = host.focusedTilePosition()
        if (ok && host.isGridFocused()) { if (!down && pos >= 0) pickUp(pos); return true }
        return false
    }

    fun toggleReorder() {
        if (reordering) { endReorder(); return }
        if (!beginReorder()) return
        host.focusTile(host.lastFocused().coerceIn(0, adapter.movableCount() - 1))
        GlassHud.show(activity, R.string.reorder_hint, long = true)
    }

    fun beginReorder(): Boolean {
        if (adapter.movableCount() < 2) return false
        val session = HashSet<String>()
        dockedAtStart = adapter.dockFilled()
        for (i in 0 until minOf(dockedAtStart, adapter.movableCount())) adapter.keyAt(i)?.let(session::add)
        dockInSession = session
        adapter.setReordering(true)
        if (adapter.hasEmptySlots()) adapter.rebuildLayout()
        reordering = true
        orderAtStart = adapter.movableKeys()
        host.setReorderVisuals(true)
        return true
    }

    fun startDockEdit() {
        if (reordering) endReorder()
        if (!beginReorder()) return
        dockEditing = true; dockEditSlot = -1; host.focusTile(0)
        GlassHud.show(activity, R.string.dock_edit_hint, long = true)
    }

    fun startDockEditFor(key: String, inDock: Boolean) {
        if (reordering) endReorder()
        if (!beginReorder()) return
        dockEditing = true
        val pos = adapter.positionOf(key); val n = adapter.movableCount()
        when {
            pos < 0 -> endReorder()
            inDock -> {
                dockEditSlot = pos; host.dimOthers(); host.focusTile(minOf(columns, n - 1))
                GlassHud.show(activity, R.string.dock_edit_pick_app, long = true)
            }
            else -> {
                dockEditAppKey = key; host.focusTile(0)
                GlassHud.show(activity, R.string.dock_edit_pick_place, long = true)
            }
        }
    }

    fun pickUp(pos: Int) { if (pos < adapter.movableCount()) { movingKey = adapter.keyAt(pos); host.dimOthers() } }
    fun drop() { movingKey = null; host.dimOthers() }

    fun endReorder() {
        if (!reordering) return
        dockEditing = false; dockEditSlot = -1; dockEditAppKey = null
        drop(); reordering = false
        adapter.setReordering(false); host.setReorderVisuals(false)
        var keys = adapter.movableKeys()
        val before = orderAtStart; orderAtStart = null
        val session = dockInSession; dockInSession = null
        var docked = -1
        if (fillDockLeavesSlots) {
            docked = DockSlots.dockCount(keys, columns, session)
            keys = DockSlots.dockFirst(keys, columns, session)
        }
        if (keys != before || (fillDockLeavesSlots && docked != dockedAtStart)) {
            val order = Order(Order.dockKey(dockApps), keys, docked)
            adapter.setSavedOrder(Order.ranks(order, dockApps), Order.docked(order, dockApps))
            val file = Order.file(activity.applicationContext)
            AppExecutors.diskWrite().execute {
                if (!Order.save(file, order)) activity.postIfAlive {
                    GlassHud.show(activity, R.string.reorder_not_saved)
                }
            }
        }
        if (fillDockLeavesSlots) adapter.rebuildLayout()
    }

    private fun dispatchDockEdit(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val code = event.keyCode
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        if (back) {
            if (!down) {
                if (dockEditAppKey != null || dockEditSlot < 0) endReorder()
                else { val slot = dockEditSlot; dockEditSlot = -1; host.dimOthers(); host.focusTile(slot) }
            }
            return true
        }
        val pos = host.focusedTilePosition()
        if (ok && pos >= 0) {
            if (!down) {
                val n = adapter.movableCount()
                when {
                    dockEditAppKey != null -> if (pos < minOf(columns, n)) {
                        val from = adapter.positionOf(dockEditAppKey)
                        if (from >= 0) swapIntoDock(pos, from) else endReorder()
                    }
                    dockEditSlot < 0 -> if (pos < minOf(columns, n)) {
                        dockEditSlot = pos; host.dimOthers(); host.focusTile(minOf(columns, n - 1))
                        GlassHud.show(activity, R.string.dock_edit_pick_app, long = true)
                    }
                    pos < n -> swapIntoDock(dockEditSlot, pos)
                }
            }
            return true
        }
        return false
    }

    private fun swapIntoDock(slot: Int, pos: Int) {
        val slotKey = adapter.keyAt(slot)
        if (pos != slot) {
            host.keepScroll { adapter.move(pos, slot); adapter.move(adapter.positionOf(slotKey), pos) }
            adapter.keyAt(slot)?.let { dockInSession?.add(it) }
            if (pos >= columns && slotKey != null) dockInSession?.remove(slotKey)
        }
        endReorder(); host.refocusAfterLayout(slot)
    }

    private fun moveBy(keyCode: Int) {
        val key = movingKey ?: return
        val from = adapter.positionOf(key); val n = adapter.movableCount()
        if (from !in 0 until n) { drop(); return }
        if (singleRow && (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) return
        val to = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (rtlAppGrid) from + 1 else from - 1
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (rtlAppGrid) from - 1 else from + 1
            KeyEvent.KEYCODE_DPAD_UP -> from - columns
            else -> if (from + columns < n) from + columns else if (from / columns < (n - 1) / columns) n - 1 else from
        }
        if (to !in 0 until n || to == from) return
        host.keepScroll { adapter.move(from, to) }
        if (to < columns) dockInSession?.add(key) else dockInSession?.remove(key)
        host.refocusAfterLayout(to)
    }

    companion object { const val REORDER_ACCENT = 0xFF6EC1FF.toInt() }
}

/** Owns the top hero shelf (focused app title, "Last opened" subtitle, and canvas-drawn dock dots). */
internal class HeroShelfController(
    private val context: Context,
    private val hero: View,
    private val heroName: TextView,
    private val heroMeta: TextView,
    private val heroDots: LinearLayout,
    private val backdropController: BackdropController,
    cfg: Config,
    private val density: Float,
    private val heroDockGap: Float,
    private val pagedDock: Boolean,
    private val rtlAppGrid: Boolean
) {
    private val columns = cfg.columns
    private val cinematic = cfg.cinematicHome
    private val heroDotsShown = cfg.cinematicDots
    private val dotsView = DotsView(context, density)

    private var heroShown = false
    private var heroTargetKey: String? = null
    private var lastHeroPosition = -1
    private var heroDarkInk = false
    private var heroPrimaryColor = 0xFFFFFFFF.toInt()
    private var heroMetaColor = 0xB8FFFFFF.toInt()
    private var heroMetaStrongColor = 0xFFFFFFFF.toInt()
    private var heroColorAnim: ValueAnimator? = null

    init {
        hero.forceHasOverlappingRendering(false)
        if (cinematic) {
            heroName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            heroName.letterSpacing = -0.025f
            heroName.setShadowLayer(6f * density, 0f, 2f * density, 0x7A000000)
            heroMeta.setShadowLayer(4f * density, 0f, 1f * density, 0x70000000)
            heroMeta.visibility = View.INVISIBLE
            heroDots.removeAllViews()
            heroDots.addView(dotsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (6 * density).toInt()))
            heroDots.visibility = if (heroDotsShown) View.VISIBLE else View.GONE
        }
        if (!cfg.dockTitle) hero.visibility = View.GONE
    }

    fun applyWallpaperTone(tone: WallpaperTone, animate: Boolean) {
        val bright = tone.isBrightHero
        val nextPrimary: Int; val nextMeta: Int; val nextStrong: Int; val dotActive: Int; val dotIdle: Int
        if (bright) {
            val ink = ColorEngine.deepHarmonicInk(tone.accent)
            nextPrimary = ColorEngine.withAlpha(ink, 0xF5)
            nextMeta = ColorEngine.withAlpha(ink, 0xC6)
            nextStrong = ColorEngine.withAlpha(ink, 0xFA)
            dotActive = ColorEngine.withAlpha(ink, 0xE2)
            dotIdle = ColorEngine.withAlpha(ink, 0x4C)
            heroName.setShadowLayer(5.5f * density, 0f, 1f * density, 0x96FFFFFF.toInt())
            heroMeta.setShadowLayer(4f * density, 0f, 1f * density, 0x88FFFFFF.toInt())
        } else {
            val titleTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.16f)
            val metaTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.28f)
            val dotTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.36f)
            nextPrimary = ColorEngine.withAlpha(titleTint, 0xFF)
            nextMeta = ColorEngine.withAlpha(metaTint, 0xC8)
            nextStrong = ColorEngine.withAlpha(titleTint, 0xFF)
            dotActive = ColorEngine.withAlpha(dotTint, 0xF4)
            dotIdle = 0x4CFFFFFF
            heroName.setShadowLayer(6f * density, 0f, 2f * density, 0x88000000.toInt())
            heroMeta.setShadowLayer(4.5f * density, 0f, 1f * density, 0x7A000000)
        }
        heroDarkInk = bright
        heroMetaStrongColor = nextStrong
        dotsView.setPalette(dotIdle, dotActive)
        heroColorAnim?.cancel()
        if (!animate) {
            heroPrimaryColor = nextPrimary; heroMetaColor = nextMeta
            heroName.setTextColor(nextPrimary); heroMeta.setTextColor(nextMeta)
            recolorMetaSpan()
            return
        }
        val sP = heroName.currentTextColor; val sM = heroMeta.currentTextColor
        heroPrimaryColor = nextPrimary; heroMetaColor = nextMeta
        heroColorAnim = MotionTransitions.animateColor(heroColorAnim, Motion.HEADER_TINT_MS) { f ->
            heroName.setTextColor(ColorEngine.lerpArgb(sP, nextPrimary, f))
            heroMeta.setTextColor(ColorEngine.lerpArgb(sM, nextMeta, f))
        }
        recolorMetaSpan()
    }

    private fun recolorMetaSpan() {
        val current = heroMeta.text as? SpannableString ?: return
        val spans = current.getSpans(0, current.length, ForegroundColorSpan::class.java)
        for (span in spans) {
            val start = current.getSpanStart(span); val end = current.getSpanEnd(span)
            current.removeSpan(span)
            current.setSpan(ForegroundColorSpan(heroMetaStrongColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        heroMeta.text = current
    }

    fun measuredHeight(): Int = hero.measuredHeight
    fun resetOnReload() { heroShown = false; lastHeroPosition = -1; hero.alpha = 0f; dotsView.settle() }
    fun onPause() { MotionTransitions.cancel(hero); heroColorAnim?.cancel(); dotsView.settle() }

    fun showHero(
        position: Int, dockTopInRoot: Float, adapter: AppAdapter,
        animations: Boolean, reducedMotion: Boolean, advancedEffects: Boolean,
        homeResumed: Boolean, lastFocusedKey: String?, onAmbientHeaderAccent: IntConsumer?
    ) {
        val label = adapter.labelAt(position)
        val color = adapter.ambientColorAt(position)
        if (backdropController.isAmbientActive() && color != 0) {
            onAmbientHeaderAccent?.accept(color)
            applyWallpaperTone(WallpaperTone(ColorEngine.tuneAccentForHeader(color), 0f, 0f), animations && !reducedMotion)
        }
        val y = dockTopInRoot - heroDockGap - hero.height
        val changed = !label.contentEquals(heroName.text)
        val key = adapter.keyAt(position)
        val newTarget = heroTargetKey != key
        val prevPos = lastHeroPosition
        if (newTarget) { heroTargetKey = key; lastHeroPosition = position; MotionTransitions.cancel(hero) }
        backdropController.showForHero(position, adapter, heroShown, changed, newTarget, color, animations, reducedMotion, advancedEffects, homeResumed, lastFocusedKey)

        val anim = animations && !reducedMotion
        if (!anim) {
            MotionTransitions.cancel(hero)
            fillHero(position, label, adapter, false); hero.y = y; hero.translationX = 0f; hero.alpha = 1f; heroShown = true
            return
        }
        when {
            !heroShown -> {
                fillHero(position, label, adapter, false); hero.y = y; hero.translationX = 0f
                MotionTransitions.fadeTo(hero, 1f, Motion.HERO_REVEAL_MS, animate = true, reduced = false)
                heroShown = true
            }
            changed && newTarget -> {
                val rawDir = if (prevPos >= 0) (position - prevPos).compareTo(0) else 1
                val dir = if (rawDir == 0) 1 else if (rtlAppGrid) -rawDir else rawDir
                fillHero(position, label, adapter, true)
                hero.y = y
                MotionTransitions.glideIn(hero, dir * 10f * density, 0.65f, Motion.HERO_GLIDE_MS, animate = true, reduced = false)
            }
            else -> {
                hero.y = y
                if (newTarget) {
                    fillHero(position, label, adapter, true)
                    MotionTransitions.glideIn(hero, hero.translationX, hero.alpha, Motion.HERO_SETTLE_MS, animate = true, reduced = false)
                }
            }
        }
    }

    fun showGlowOnly(position: Int, adapter: AppAdapter, animations: Boolean, reducedMotion: Boolean) {
        heroTargetKey = null; lastHeroPosition = -1; heroShown = false
        MotionTransitions.fadeTo(hero, 0f, Motion.HERO_SETTLE_MS, animations && !reducedMotion, reducedMotion)
        backdropController.showGlowOnly(adapter.ambientColorAt(position), animations, reducedMotion)
    }

    fun hideHero(animations: Boolean, reducedMotion: Boolean) {
        heroTargetKey = null; lastHeroPosition = -1
        if (!heroShown) return
        heroShown = false
        MotionTransitions.fadeTo(hero, 0f, Motion.HERO_HIDE_MS, animations && !reducedMotion, reducedMotion)
        backdropController.hideBackdrop(animations, reducedMotion)
    }

    private fun fillHero(position: Int, label: String, adapter: AppAdapter, animateDots: Boolean) {
        heroName.text = label
        if (!cinematic) return
        val whenMs = LastOpened.get(context, adapter.packageAt(position))
        if (whenMs <= 0) heroMeta.visibility = View.INVISIBLE
        else {
            val rel = LastOpened.describe(context, whenMs)
            val text = context.getString(R.string.last_opened, rel)
            val line = SpannableString(text)
            val at = text.indexOf(rel)
            if (at >= 0) line.setSpan(ForegroundColorSpan(heroMetaStrongColor), at, at + rel.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            heroMeta.text = line; heroMeta.visibility = View.VISIBLE
        }
        if (heroDotsShown) {
            val rowStart = if (pagedDock) (position / columns) * columns else 0
            val count = if (!pagedDock || position < columns) minOf(adapter.dockFilled(), columns)
            else minOf(columns, maxOf(0, adapter.appCount() - rowStart))
            val active = if (pagedDock) position - rowStart else position
            heroDots.visibility = if (count > 1) View.VISIBLE else View.INVISIBLE
            dotsView.update(count, if (rtlAppGrid) count - 1 - active else active, animateDots)
        }
    }

    /** Fluid spring-morphed worm indicator pills synchronized with focus changes. */
    private class DotsView(context: Context, density: Float) : View(context) {
        private val dotSize = 5f * density
        private val activeWidth = 20f * density
        private val gap = 6f * density
        private val radius = dotSize * 0.5f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var count = 0
        private var activeIndex = 0
        private var pos = 0f
        private var idleColor = 0x48FFFFFF
        private var activeColor = 0xF2FFFFFF.toInt()
        private var spring: SpringAnimation? = null

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun setPalette(idle: Int, active: Int) {
            if (idleColor != idle || activeColor != active) {
                idleColor = idle; activeColor = active; invalidate()
            }
        }

        fun update(nextCount: Int, nextActive: Int, animate: Boolean) {
            val c = maxOf(0, nextCount)
            val a = nextActive.coerceIn(0, maxOf(0, c - 1))
            val resized = c != count
            if (!resized && a == activeIndex) return
            count = c; activeIndex = a
            if (resized) requestLayout()
            if (!animate || resized || !ValueAnimator.areAnimatorsEnabled()) {
                spring?.cancel(); pos = a.toFloat(); spring?.spring?.finalPosition = pos; invalidate()
            } else {
                val s = spring ?: SpringAnimation(this, POS_PROP).also { Motion.configureDockPage(it); spring = it }
                s.animateToFinalPosition(a.toFloat())
            }
        }

        fun settle() {
            spring?.cancel()
            pos = activeIndex.toFloat()
            invalidate()
        }

        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val w = if (count <= 0) 0 else Math.round(activeWidth + maxOf(0, count - 1) * (dotSize + gap))
            setMeasuredDimension(resolveSize(w, wSpec), resolveSize(Math.round(dotSize), hSpec))
        }

        override fun onDraw(canvas: Canvas) {
            if (count <= 1) return
            var x = 0f; val top = (height - dotSize) * 0.5f; val bottom = top + dotSize
            for (i in 0 until count) {
                val prox = maxOf(0f, 1f - kotlin.math.abs(pos - i))
                val w = dotSize + (activeWidth - dotSize) * prox
                paint.color = ColorEngine.lerpArgb(idleColor, activeColor, prox)
                rect.set(x, top, x + w, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)
                x += w + gap
            }
        }

        companion object {
            private val POS_PROP = object : FloatPropertyCompat<DotsView>("heroDotPos") {
                override fun getValue(v: DotsView) = v.pos
                override fun setValue(v: DotsView, value: Float) { v.pos = value; v.invalidate() }
            }
        }
    }
}

