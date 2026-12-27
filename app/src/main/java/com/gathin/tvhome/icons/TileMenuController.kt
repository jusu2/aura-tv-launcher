package com.gathin.tvhome.icons

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.HomeKeyService
import com.gathin.tvhome.R
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.MemoryCleaner
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.GlassOverlays
import com.gathin.tvhome.glass.GlassPopupMenu
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.TileRimDrawable
import com.gathin.tvhome.library.AppArtworkLoader
import com.gathin.tvhome.library.AppCatalog
import com.gathin.tvhome.library.AppOrganization
import com.gathin.tvhome.library.AppPinLock
import com.gathin.tvhome.library.LibraryApps
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import java.util.Locale

/**
 * Owns the Settings dropdown, Top gear dropdown, Tile long-press menu, and frosted-glass
 * App Customization editor dialog with centralized artwork preview and D-pad confirm handling.
 */
internal class TileMenuController(
    private val activity: Activity,
    private val adapter: AppAdapter,
    private val host: Host,
    cfg: Config,
    private val density: Float,
    private val showInputsMenuRow: Boolean
) {
    interface Host {
        fun root(): ViewGroup
        fun settingsAnchor(): View
        fun currentNetworkLabel(): CharSequence?
        fun glassPopup(panel: View, width: Int): PopupWindow
        fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int)
        fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable)
        fun openLauncherSettings()
        fun open(intent: Intent)
        fun showInputs()
        fun showModuleCards()
        fun hasModuleCards(): Boolean
        fun toggleReorder()
        fun startDockEdit()
        fun startDockEditFor(key: String, inDock: Boolean)
        fun beginReorderAndPickUp(key: String): Boolean
        fun reloadApps(animate: Boolean)
        fun openNetworkPill()
    }

    private val columns = cfg.columns
    private val dockRow = cfg.dockRow
    private val appLibraryEnabled = cfg.appLibrary
    private val launcherSettingsButton = cfg.launcherSettingsButton
    private val reducedMotion = cfg.reducedMotion
    private var activeEditIcon: ImageView? = null
    private var activeEditKey: String? = null

    fun onTileArtworkLoaded(key: String?, artwork: Drawable?) {
        if (key != null && key == activeEditKey) activeEditIcon?.setImageDrawable(artwork)
    }

    fun showTopMenu() {
        val anchor = host.settingsAnchor()
        val (panel, rows, popup) = createMenuPopup((220 * density).toInt())
        if (showInputsMenuRow) {
            host.addInputRow(rows, popup, R.drawable.ic_input, activity.getString(R.string.inputs), -1) { host.root().post(host::showInputs) }
        }
        host.addInputRow(rows, popup, R.drawable.ic_wifi, activity.getString(R.string.quick_network), -1, host::openNetworkPill)
        val network = host.currentNetworkLabel()
        if (!TextUtils.isEmpty(network)) {
            rows.getChildAt(rows.childCount - 1).findViewById<TextView>(R.id.status).apply { text = network; visibility = View.VISIBLE }
        }
        host.addInputRow(rows, popup, R.drawable.ic_swap_vert, activity.getString(R.string.reorder), -1, host::toggleReorder)
        if (launcherSettingsButton) {
            host.addInputRow(rows, popup, R.drawable.ic_home_settings_pill, activity.getString(R.string.launcher_settings), -1, host::openLauncherSettings)
        } else {
            host.addInputRow(rows, popup, R.drawable.ic_settings, activity.getString(R.string.settings), -1) {
                host.open(SystemSettings.intent(activity, Settings.ACTION_SETTINGS))
            }
        }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf((220 * density).toInt(), minOf(panel.measuredWidth, (360 * density).toInt()))
        host.dropIn(popup, panel, anchor, if (activity.resources.getBoolean(R.bool.rtl_menu_bar)) Gravity.START else Gravity.END)
        rows.getChildAt(0).requestFocus()
    }

    fun showSettingsMenu() {
        val anchor = host.settingsAnchor()
        val (panel, rows, popup) = createMenuPopup((224 * density).toInt())
        if (!launcherSettingsButton) {
            addMenuRow(rows, popup, R.string.launcher_settings, R.drawable.ic_home_settings_pill, host::openLauncherSettings)
            addMenuRow(rows, popup, R.string.settings, R.drawable.ic_settings) { host.open(SystemSettings.intent(activity, Settings.ACTION_SETTINGS)) }
        }
        SystemSettings.vendorIntent(activity)?.let {
            addMenuRow(rows, popup, R.string.native_settings, R.drawable.ic_settings) { SystemSettings.vendorIntent(activity)?.let(host::open) }
        }
        if (host.hasModuleCards()) addMenuRow(rows, popup, R.string.module_cards, R.drawable.ic_apps_pill, host::showModuleCards)
        if (dockRow) addMenuRow(rows, popup, R.string.dock_edit, R.drawable.ic_drawer_layout, host::startDockEdit)
        addMenuRow(rows, popup, R.string.reorder, R.drawable.ic_swap_vert, host::toggleReorder)
        addMenuRow(rows, popup, R.string.memory_boost_title, R.drawable.ic_drawer_motion) { MemoryCleaner.runInteractive(activity) }
        if (HomeKeyService.canOpenPowerMenu()) {
            rows.addView(View(activity).apply {
                setBackgroundColor(activity.getColor(R.color.glass_divider))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, density.toInt())).apply {
                    setMargins((12 * density).toInt(), (4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt())
                }
            })
            addMenuRow(rows, popup, R.string.power_menu, R.drawable.ic_drawer_system, HomeKeyService::openPowerMenu)
        }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf((224 * density).toInt(), panel.measuredWidth)
        host.dropIn(popup, panel, anchor, if (activity.resources.getBoolean(R.bool.rtl_menu_bar)) Gravity.START else Gravity.END)
        rows.getChildAt(0).requestFocus()
    }

    fun showTileMenu(position: Int, card: View) {
        val key = adapter.keyAt(position) ?: return
        val pkg = adapter.packageAt(position) ?: return
        if (pkg == activity.packageName) return
        val (panel, rows, popup) = createMenuPopup((200 * density).toInt())
        if (dockRow && position < adapter.movableCount()) {
            val inDock = position < columns
            addMenuRow(rows, popup, if (inDock) R.string.tile_replace_in_dock else R.string.tile_add_to_dock) {
                host.startDockEditFor(key, inDock)
            }
        }
        if (position < adapter.movableCount()) {
            addMenuRow(rows, popup, R.string.tile_move) {
                if (host.beginReorderAndPickUp(key)) GlassHud.show(activity, R.string.reorder_hint, long = true)
            }
        }
        addMenuRow(rows, popup, R.string.edit_app) { showAppEditDialog(position, pkg, adapter.labelAt(position)) }
        if (appLibraryEnabled) {
            addMenuRow(rows, popup, R.string.library_remove_shortcut) {
                if (LibraryApps.save(activity, pkg, false)) host.reloadApps(false)
                else GlassHud.show(activity, R.string.library_save_failed, long = true)
            }
        }
        SystemSettings.appInfo(activity, pkg)?.let { info ->
            addMenuRow(rows, popup, R.string.library_app_info) { host.open(info) }
        }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf((200 * density).toInt(), panel.measuredWidth)
        val at = IntArray(2).also(card::getLocationInWindow)
        val gap = (10 * density).toInt(); val height = panel.measuredHeight
        if (at[1] + card.height + gap + height <= host.root().height) host.dropIn(popup, panel, card, Gravity.START)
        else {
            popup.showAtLocation(host.root(), Gravity.NO_GRAVITY, at[0], maxOf(0, at[1] - gap - height))
            Motion.revealPopup(panel, 8 * density, height.toFloat(), reducedMotion)
        }
        rows.getChildAt(0).requestFocus()
    }

    private fun createMenuPopup(width: Int): Triple<View, LinearLayout, PopupWindow> {
        val panel = activity.layoutInflater.inflate(R.layout.popup_inputs, host.root(), false)
        return Triple(panel, panel.findViewById(R.id.rows), host.glassPopup(panel, width))
    }

    private fun addMenuRow(rows: LinearLayout, popup: PopupWindow, titleRes: Int, iconRes: Int = 0, action: () -> Unit) {
        GlassPopupMenu.addRow(
            activity = activity,
            rows = rows,
            iconRes = iconRes,
            title = activity.getString(titleRes),
            tintIcon = iconRes != 0,
            reducedMotion = reducedMotion
        ) {
            popup.dismiss()
            action()
        }
    }

    private fun showAppEditDialog(position: Int, pkg: String, currentLabel: String?) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_app_edit, null)
        val container = view.findViewById<View>(R.id.dialogContainer).apply {
            GlassSurface.apply(this, false); FocusMotion.install(this); setOnClickListener {}
        }
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
            setContentView(view); setCancelable(true)
        }
        val previewCard = view.findViewById<View>(R.id.previewCard)
        val previewBanner = view.findViewById<ImageView>(R.id.previewBanner)
        val previewIcon = view.findViewById<ImageView>(R.id.previewIcon)
        val radiusDp = adapter.currentCardCornerRadiusDp()
        previewCard.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, minOf(radiusDp * density, v.height * 0.5f))
            }
        }
        previewCard.clipToOutline = true
        val previewRim = TileRimDrawable(density, radiusDp).also {
            it.setFocusAmount(1f)
            previewCard.foreground = it
        }
        activeEditIcon = previewIcon; activeEditKey = adapter.keyAt(position)

        val appTitle = view.findViewById<TextView>(R.id.appTitle).apply { text = currentLabel }
        view.findViewById<TextView>(R.id.appPackage).text = pkg
        val valEditName = view.findViewById<TextView>(R.id.valEditName)
        val valAccent = view.findViewById<TextView>(R.id.valAccent)
        val valAccentSwatch = view.findViewById<View>(R.id.valAccentSwatch)
        val valGroup = view.findViewById<TextView>(R.id.valGroup)
        val valLock = view.findViewById<TextView>(R.id.valLock)
        val mgr = AppCustomizationManager.getInstance(activity)

        var previewRawBanner: Drawable? = null
        var previewRawIcon: Drawable? = adapter.artworkAt(position)
        var autoAccent = adapter.ambientColorAt(position)

        fun updateAccentSwatch(accent: Int) {
            if (accent == 0) {
                valAccentSwatch.visibility = View.GONE
            } else {
                valAccentSwatch.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                    setStroke(maxOf(1, density.toInt()), 0x66FFFFFF)
                }
                valAccentSwatch.visibility = View.VISIBLE
            }
        }

        fun refreshLivePreview() {
            val customAccent = mgr.getCustomAccent(pkg)
            val effAccent = if (customAccent != 0) customAccent else autoAccent
            previewRim.alpha = 255
            previewRim.setAccentTint(effAccent)
            updateAccentSwatch(customAccent)
            val banner = previewRawBanner
            if (banner != null) {
                previewCard.background = null
                previewBanner.setImageDrawable(banner); previewBanner.visibility = View.VISIBLE
                previewIcon.visibility = View.GONE
            } else {
                previewBanner.setImageDrawable(null); previewBanner.visibility = View.GONE
                val plate = ColorEngine.buildTileBackdrop(
                    previewRawIcon, if (effAccent != 0) effAccent else ColorEngine.DEFAULT_BANNER_FALLBACK, 0.62f
                )
                previewCard.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, plate)
                previewIcon.setImageDrawable(previewRawIcon); previewIcon.visibility = View.VISIBLE
            }
        }

        AppExecutors.decode().execute {
            val ri = AppCatalog.query(activity).byPackage[pkg]?.resolveInfo
            val loaded = AppArtworkLoader.loadTileArtwork(
                context = activity,
                pm = activity.packageManager,
                pkg = pkg,
                resolveInfo = ri,
                bannerMaxW = 320,
                bannerMaxH = 180,
                iconMax = 144
            )
            AppExecutors.main().post {
                if (!dialog.isShowing) return@post
                previewRawBanner = loaded.banner
                if (loaded.icon != null) previewRawIcon = loaded.icon
                if (loaded.accent != 0) autoAccent = loaded.accent
                refreshLivePreview()
            }
        }

        valEditName.text = mgr.get(pkg)?.label ?: activity.getString(R.string.reset_default)
        valAccent.text = accentName(mgr.getCustomAccent(pkg))
        valGroup.text = groupDisplayName(mgr.getGroup(pkg))
        valLock.text = activity.getString(if (AppPinLock.isAppLocked(activity, pkg)) R.string.pin_status_locked else R.string.pin_status_unlocked)
        refreshLivePreview()

        val rowEditName = view.findViewById<View>(R.id.rowEditName)
        rowEditName.setOnClickListener {
            showCustomNameDialog(pkg, currentLabel) { newName ->
                valEditName.text = newName ?: activity.getString(R.string.reset_default)
                appTitle.text = newName ?: currentLabel
                refreshLivePreview()
            }
        }
        val rowAccent = view.findViewById<View>(R.id.rowAccent)
        rowAccent.setOnClickListener {
            val labels = ACCENT_RES.map(activity::getString).toTypedArray()
            val curIdx = ACCENTS.indexOf(mgr.getCustomAccent(pkg)).coerceAtLeast(0)
            showDropdownMenu(rowAccent, labels, curIdx, ACCENTS) { chosen ->
                val accent = ACCENTS[chosen]
                if (!mgr.setCustomAccent(pkg, accent)) { customizationSaveFailed(); return@showDropdownMenu }
                valAccent.text = accentName(accent)
                refreshLivePreview()
                host.reloadApps(false)
                GlassHud.show(activity, accentName(accent))
            }
        }
        val rowGroup = view.findViewById<View>(R.id.rowGroup)
        rowGroup.setOnClickListener {
            val customs = mgr.customGroups()
            val keys = ArrayList<String>().apply {
                add(""); add(AppOrganization.GROUP_MEDIA); add(AppOrganization.GROUP_GAMES); add(AppOrganization.GROUP_TOOLS)
                addAll(customs); add("__NEW__")
            }
            val labels = keys.map { k ->
                if (k == "__NEW__") activity.getString(R.string.app_group_new) else groupDisplayName(k.ifEmpty { null })
            }.toTypedArray()
            val cur = mgr.getGroup(pkg).orEmpty()
            val curIdx = keys.indexOf(cur).coerceAtLeast(0)
            showDropdownMenu(rowGroup, labels, curIdx) { chosen ->
                val k = keys[chosen]
                if (k == "__NEW__") {
                    showCustomGroupDialog(pkg) { newGrp ->
                        valGroup.text = groupDisplayName(newGrp)
                    }
                } else {
                    if (!mgr.setGroup(pkg, k.ifEmpty { null })) { customizationSaveFailed(); return@showDropdownMenu }
                    valGroup.text = groupDisplayName(k.ifEmpty { null })
                }
            }
        }
        view.findViewById<View>(R.id.rowLock).setOnClickListener {
            AppPinLock.toggleAppLock(activity, pkg) { locked ->
                valLock.text = activity.getString(if (locked) R.string.pin_status_locked else R.string.pin_status_unlocked)
                GlassHud.show(activity, if (locked) R.string.pin_app_locked_toast else R.string.pin_app_unlocked_toast)
            }
        }
        view.findViewById<View>(R.id.rowHide).setOnClickListener {
            if (!mgr.setHidden(pkg, true)) { customizationSaveFailed(); return@setOnClickListener }
            dialog.dismiss(); host.reloadApps(false)
            GlassHud.show(activity, R.string.app_hidden_toast)
        }
        view.findViewById<View>(R.id.rowReset).setOnClickListener {
            if (!mgr.reset(pkg)) { customizationSaveFailed(); return@setOnClickListener }
            dialog.dismiss(); host.reloadApps(false)
            GlassHud.show(activity, R.string.reset_customization)
        }
        view.setOnClickListener { dialog.dismiss() }
        GlassOverlays.configureModalDialog(dialog) {
            if (activeEditIcon === previewIcon) { activeEditIcon = null; activeEditKey = null }
        }
        container.let { rowEditName.requestFocus() }
        dialog.show()
    }

    private fun groupDisplayName(group: String?): String = when (group) {
        null, "" -> activity.getString(R.string.app_group_auto)
        AppOrganization.GROUP_MEDIA -> activity.getString(R.string.app_group_media)
        AppOrganization.GROUP_GAMES -> activity.getString(R.string.app_group_games)
        AppOrganization.GROUP_TOOLS -> activity.getString(R.string.app_group_tools)
        else -> group
    }

    private fun showCustomGroupDialog(pkg: String, onChanged: (String?) -> Unit) {
        val input = EditText(activity).apply {
            setSingleLine(true); setHint(R.string.app_group_custom_hint)
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.app_group_new).setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val g = input.text.toString().trim().take(24)
                if (g.isNotEmpty() && AppCustomizationManager.getInstance(activity).setGroup(pkg, g)) {
                    onChanged(g)
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun accentName(accent: Int): String {
        val idx = ACCENTS.indexOf(accent)
        return if (idx >= 0) activity.getString(ACCENT_RES[idx]) else "#${Integer.toHexString(accent).uppercase(Locale.ROOT)}"
    }

    private fun showDropdownMenu(
        anchor: View,
        options: Array<String>,
        currentIndex: Int,
        swatchColors: IntArray? = null,
        onSelected: (Int) -> Unit
    ) {
        val w = maxOf(anchor.width, (260 * density).toInt())
        val (panel, rows, popup) = createMenuPopup(w)
        options.forEachIndexed { idx, opt ->
            val row = activity.layoutInflater.inflate(R.layout.item_input, rows, false).apply {
                findViewById<View>(R.id.icon).visibility = View.GONE
                val swatch = swatchColors?.getOrNull(idx) ?: 0
                findViewById<View>(R.id.dot).apply {
                    if (swatch != 0) {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(swatch)
                            setStroke(maxOf(1, density.toInt()), 0x66FFFFFF)
                        }
                        visibility = View.VISIBLE
                    } else {
                        visibility = View.GONE
                    }
                }
                findViewById<TextView>(R.id.status).apply {
                    if (idx == currentIndex) { text = "✓"; setTextColor(0xFF4DAE6D.toInt()); visibility = View.VISIBLE }
                    else visibility = View.GONE
                }
                findViewById<TextView>(R.id.title).text = opt
            }
            MotionFeedback.bindMenuRowKeys(row, rows, reducedMotion) { popup.dismiss(); onSelected(idx) }
            rows.addView(row)
        }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf(w, panel.measuredWidth)
        host.dropIn(popup, panel, anchor, Gravity.START)
        (rows.getChildAt(currentIndex) ?: rows.getChildAt(0))?.requestFocus()
    }

    private fun showCustomNameDialog(pkg: String, currentLabel: String?, onChanged: (String?) -> Unit) {
        val input = EditText(activity).apply {
            setSingleLine(true); setHint(R.string.custom_label_hint); setText(currentLabel)
            currentLabel?.let { setSelection(it.length) }
        }
        fun save(value: String?) {
            if (!AppCustomizationManager.getInstance(activity).setLabel(pkg, value)) { customizationSaveFailed(); return }
            host.reloadApps(false)
            onChanged(value?.takeIf { it.isNotEmpty() })
            GlassHud.show(activity, R.string.app_saved_toast)
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.edit_app_name).setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ -> save(input.text.toString().trim()) }
            .setNeutralButton(R.string.reset_default) { _, _ -> save(null) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun customizationSaveFailed() =
        GlassHud.show(activity, R.string.customization_save_failed, long = true)

    companion object {
        private val ACCENTS = intArrayOf(0, 0xFFFFFFFF.toInt(), 0xFF00E5FF.toInt(), 0xFFFFD700.toInt(), 0xFFFF2D55.toInt(), 0xFFAF52DE.toInt(), 0xFF30D158.toInt())
        private val ACCENT_RES = intArrayOf(
            R.string.accent_auto, R.string.accent_white, R.string.accent_cyan, R.string.accent_gold,
            R.string.accent_red, R.string.accent_purple, R.string.accent_emerald
        )
    }
}
