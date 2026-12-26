package com.gathin.tvhome.icons

import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.ArtworkBudget
import com.gathin.tvhome.Config
import com.gathin.tvhome.HomeKeyService
import com.gathin.tvhome.R
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.TileRimDrawable
import com.gathin.tvhome.library.LibraryApps
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.LaunchMotion
import com.gathin.tvhome.motion.Motion
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.util.AtomicFile
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.MemoryCleaner
import com.gathin.tvhome.library.AppOrganization
import com.gathin.tvhome.library.AppPinLock
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale

/**
 * Per-app customization store (custom label, image/banner, display style, accent color, hide state).
 * O(1) in-memory lookups; AtomicFile writes serialized on diskWrite().
 */
class AppCustomizationManager private constructor(private val ctx: Context) {

    class Customization {
        var label: String? = null
        var imagePath: String? = null
        var displayStyle: Int = STYLE_DEFAULT
        var customAccent: Int = 0
        var iconScale: Int = ICON_SCALE_DEFAULT
        var hidden: Boolean = false
        var group: String? = null
        var locked: Boolean = false

        internal fun isEmpty(): Boolean =
            label == null && imagePath == null && displayStyle == STYLE_DEFAULT && customAccent == 0
                && iconScale == ICON_SCALE_DEFAULT && !hidden && group == null && !locked
    }

    private val lock = Any()
    private val data = HashMap<String, Customization>()
    private val drawableCache = object : LruCache<String, Drawable>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Drawable): Int =
            (value as? BitmapDrawable)?.bitmap?.byteCount ?: 1024
    }
    private var loaded = false
    private var drawableGeneration = 0
    private var persistGeneration = 0L

    private fun ensureLoaded() {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            data.clear()
            val file = AtomicFile(File(ctx.filesDir, FILE_NAME))
            if (!file.baseFile.exists() && !File("${file.baseFile.path}.bak").exists()) return
            try {
                val raw = file.openRead().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                data.putAll(parseJson(raw))
            } catch (e: Exception) { Log.e(TAG, "Could not read customizations", e) }
        }
    }

    private inline fun <T> query(block: () -> T): T { ensureLoaded(); return synchronized(lock, block) }

    private inline fun mutate(pkg: String, block: (Customization) -> Unit): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            val c = data.getOrPut(pkg) { Customization() }
            block(c)
            if (c.isEmpty()) data.remove(pkg)
            enqueueSaveLocked()
        }
    }

    fun get(pkg: String): Customization? = query { data[pkg] }
    fun getLabel(pkg: String, defaultLabel: String?): String? =
        query { data[pkg]?.label?.trim()?.takeIf { it.isNotEmpty() } ?: defaultLabel }
    fun setLabel(pkg: String, label: String?): Boolean =
        mutate(pkg) { it.label = label?.trim()?.takeIf { s -> s.isNotEmpty() } }
    fun getDisplayStyle(pkg: String): Int = query { data[pkg]?.displayStyle ?: STYLE_DEFAULT }
    fun setDisplayStyle(pkg: String, style: Int): Boolean = mutate(pkg) { it.displayStyle = style }
    fun getCustomAccent(pkg: String): Int = query { data[pkg]?.customAccent ?: 0 }
    fun setCustomAccent(pkg: String, accent: Int): Boolean = mutate(pkg) { it.customAccent = accent }
    fun getIconScale(pkg: String): Int = query { data[pkg]?.iconScale ?: ICON_SCALE_DEFAULT }
    fun setIconScale(pkg: String, scalePercent: Int): Boolean =
        mutate(pkg) { it.iconScale = scalePercent.coerceIn(70, 130) }
    fun isHidden(pkg: String): Boolean = query { data[pkg]?.hidden == true }
    fun setHidden(pkg: String, hidden: Boolean): Boolean = mutate(pkg) { it.hidden = hidden }
    fun getGroup(pkg: String): String? = query { data[pkg]?.group?.trim()?.takeIf { it.isNotEmpty() } }
    fun setGroup(pkg: String, group: String?): Boolean =
        mutate(pkg) { it.group = group?.trim()?.take(24)?.takeIf { s -> s.isNotEmpty() } }
    fun isLocked(pkg: String): Boolean = query { data[pkg]?.locked == true }
    fun setLocked(pkg: String, locked: Boolean): Boolean = mutate(pkg) { it.locked = locked }
    fun lockedCount(): Int = query { data.values.count { it.locked } }
    fun clearAllLocks(): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            var changed = false
            val it = data.entries.iterator()
            while (it.hasNext()) {
                val c = it.next().value
                if (c.locked) { c.locked = false; changed = true }
                if (c.isEmpty()) it.remove()
            }
            if (changed) enqueueSaveLocked() else true
        }
    }
    fun customGroups(): List<String> = query {
        data.values.mapNotNull { it.group?.trim()?.takeIf { g -> g.isNotEmpty() && g !in AppOrganization.BUILTIN_GROUPS } }
            .distinct().sorted()
    }

    val hiddenPackages: Set<String>
        get() = query { Collections.unmodifiableSet(data.filterValues { it.hidden }.keys.toHashSet()) }

    fun reset(pkg: String): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            data.remove(pkg); drawableGeneration++; drawableCache.remove(pkg); enqueueSaveLocked()
        }
    }

    fun clearImageCache() = synchronized(lock) { drawableGeneration++; drawableCache.evictAll() }

    fun getCustomDrawable(pkg: String, targetW: Int, targetH: Int): Drawable? {
        ensureLoaded()
        val (path, gen) = synchronized(lock) { data[pkg]?.imagePath to drawableGeneration }
        if (path == null) return null
        drawableCache.get(pkg)?.let { return it }
        val f = File(path)
        if (!f.isFile || !f.canRead() || f.length() == 0L) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            val reqW = if (targetW > 0) targetW else 320
            val reqH = if (targetH > 0) targetH else 180
            while ((opts.outWidth / sample > reqW * 1.5f && opts.outHeight / sample > reqH * 1.5f)
                || opts.outWidth / sample > 4096 || opts.outHeight / sample > 4096
                || (opts.outWidth / sample).toLong() * (opts.outHeight / sample) > 8_000_000L
            ) sample *= 2
            opts.inJustDecodeBounds = false; opts.inSampleSize = sample; opts.inPreferredConfig = Bitmap.Config.ARGB_8888
            val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
            BitmapDrawable(ctx.resources, bmp).also { d ->
                synchronized(lock) {
                    if (gen == drawableGeneration && data[pkg]?.imagePath == path) drawableCache.put(pkg, d)
                }
            }
        } catch (_: Throwable) { null }
    }

    private fun enqueueSaveLocked(): Boolean {
        val payload = try { serializeJson(data).toByteArray(StandardCharsets.UTF_8) }
        catch (e: Exception) { Log.e(TAG, "Could not encode customizations", e); return false }
        val gen = ++persistGeneration
        val target = File(ctx.filesDir, FILE_NAME)
        AppExecutors.diskWrite().execute {
            synchronized(lock) { if (gen != persistGeneration) return@execute }
            val file = AtomicFile(target)
            var out: FileOutputStream? = null
            try { out = file.startWrite(); out.write(payload); file.finishWrite(out) }
            catch (e: Exception) { out?.let(file::failWrite); Log.e(TAG, "Could not persist customizations", e) }
        }
        return true
    }

    companion object {
        private const val TAG = "AppCustomization"
        private const val FILE_NAME = "app_customizations.json"
        const val STYLE_DEFAULT = 0
        // Preserve exact historical IDs so existing saved per-app choices migrate seamlessly:
        // 1 = Brand Studio Plate (was Adaptive Icon), 2 = 16:9 Banner, 3 = Liquid Glass (was Glass Transparent), 4 = Minimal.
        const val STYLE_BRAND_PLATE = 1
        const val STYLE_BANNER_16_9 = 2
        const val STYLE_LIQUID_GLASS = 3
        const val STYLE_MINIMAL_ICON = 4
        const val STYLE_ADAPTIVE_ICON = STYLE_BRAND_PLATE
        const val STYLE_GLASS_TRANSPARENT = STYLE_LIQUID_GLASS
        const val ICON_SCALE_DEFAULT = 100

        @android.annotation.SuppressLint("StaticFieldLeak") // Always stores applicationContext
        @Volatile private var instance: AppCustomizationManager? = null

        fun getInstance(context: Context): AppCustomizationManager =
            instance ?: synchronized(this) {
                instance ?: AppCustomizationManager(context.applicationContext).also { instance = it }
            }

        fun preloadAsync(context: Context) {
            val app = context.applicationContext
            AppExecutors.io().execute { getInstance(app).ensureLoaded() }
        }

        @Throws(JSONException::class)
        fun serializeJson(entries: Map<String, Customization>): String {
            val root = JSONObject()
            for ((pkg, c) in entries) {
                if (c.isEmpty()) continue
                root.put(pkg, JSONObject().apply {
                    if (!c.label.isNullOrEmpty()) put("label", c.label)
                    if (!c.imagePath.isNullOrEmpty()) put("imagePath", c.imagePath)
                    if (c.displayStyle != STYLE_DEFAULT) put("displayStyle", c.displayStyle)
                    if (c.customAccent != 0) put("customAccent", c.customAccent)
                    if (c.iconScale != ICON_SCALE_DEFAULT) put("iconScale", c.iconScale)
                    if (c.hidden) put("hidden", true)
                    if (!c.group.isNullOrEmpty()) put("group", c.group)
                    if (c.locked) put("locked", true)
                })
            }
            return root.toString()
        }

        @Throws(JSONException::class)
        fun parseJson(raw: String?): Map<String, Customization> {
            val out = HashMap<String, Customization>()
            if (raw.isNullOrBlank()) return out
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val obj = root.optJSONObject(pkg) ?: continue
                val c = Customization().apply {
                    label = if (obj.has("label") && !obj.isNull("label")) obj.optString("label").takeUnless { it.isEmpty() || it == "null" } else null
                    imagePath = if (obj.has("imagePath") && !obj.isNull("imagePath")) obj.optString("imagePath").takeUnless { it.isEmpty() || it == "null" } else null
                    displayStyle = obj.optInt("displayStyle", STYLE_DEFAULT)
                    customAccent = obj.optInt("customAccent", 0)
                    iconScale = obj.optInt("iconScale", ICON_SCALE_DEFAULT).coerceIn(70, 130)
                    hidden = obj.optBoolean("hidden", false)
                    group = if (obj.has("group") && !obj.isNull("group")) obj.optString("group").takeUnless { it.isEmpty() || it == "null" } else null
                    locked = obj.optBoolean("locked", false)
                }
                if (!c.isEmpty()) out[pkg] = c
            }
            return out
        }
    }
}

/**
 * Owns the Settings dropdown, Top gear dropdown, Tile long-press menu, and frosted-glass
 * App Customization editor dialog with centralized D-pad confirm key handling.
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
    private val uniformTiles = cfg.uniformTiles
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
                if (host.beginReorderAndPickUp(key)) Toast.makeText(activity, R.string.reorder_hint, Toast.LENGTH_LONG).show()
            }
        }
        addMenuRow(rows, popup, R.string.edit_app) { showAppEditDialog(position, pkg, adapter.labelAt(position)) }
        if (appLibraryEnabled) {
            addMenuRow(rows, popup, R.string.library_remove_shortcut) {
                if (LibraryApps.save(activity, pkg, false)) host.reloadApps(false)
                else Toast.makeText(activity, R.string.library_save_failed, Toast.LENGTH_LONG).show()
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
        val row = activity.layoutInflater.inflate(R.layout.item_input, rows, false).apply {
            val iconView = findViewById<ImageView>(R.id.icon)
            if (iconRes != 0) {
                iconView.setImageResource(iconRes)
                iconView.imageTintList = android.content.res.ColorStateList.valueOf(activity.getColor(R.color.glass_text_rest))
                iconView.visibility = View.VISIBLE
            } else {
                iconView.visibility = View.GONE
            }
            findViewById<View>(R.id.dot).visibility = View.GONE
            findViewById<View>(R.id.status).visibility = View.GONE
            findViewById<TextView>(R.id.title).setText(titleRes)
        }
        bindConfirmKey(row) { popup.dismiss(); action() }
        rows.addView(row)
    }

    private fun showAppEditDialog(position: Int, pkg: String, currentLabel: String?) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_app_edit, null)
        val container = view.findViewById<View>(R.id.dialogContainer).apply {
            GlassSurface.apply(this, false); FocusMotion.install(this); setOnClickListener {}
        }
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
            setContentView(view); setCancelable(true)
            window?.apply {
                addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                setDimAmount(0.65f)
            }
        }
        val previewCard = view.findViewById<View>(R.id.previewCard)
        val previewBanner = view.findViewById<ImageView>(R.id.previewBanner)
        val previewIcon = view.findViewById<ImageView>(R.id.previewIcon)
        val previewRim = TileRimDrawable(density, adapter.currentCardCornerRadiusDp()).also {
            it.setFocusAmount(1f)
            previewCard.foreground = it
        }
        activeEditIcon = previewIcon; activeEditKey = adapter.keyAt(position)

        val appTitle = view.findViewById<TextView>(R.id.appTitle).apply { text = currentLabel }
        view.findViewById<TextView>(R.id.appPackage).text = pkg
        val valEditName = view.findViewById<TextView>(R.id.valEditName)
        val valStyle = view.findViewById<TextView>(R.id.valStyle)
        val valAccent = view.findViewById<TextView>(R.id.valAccent)
        val valAccentSwatch = view.findViewById<View>(R.id.valAccentSwatch)
        val valIconScale = view.findViewById<TextView>(R.id.valIconScale)
        val valGroup = view.findViewById<TextView>(R.id.valGroup)
        val valLock = view.findViewById<TextView>(R.id.valLock)
        val mgr = AppCustomizationManager.getInstance(activity)

        var previewRawBanner: Drawable? = null
        var previewCuratedIcon: Drawable? = adapter.artworkAt(position)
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
            val chosenStyle = mgr.getDisplayStyle(pkg)
            val effStyle = TileArtworkEngine.resolveStyle(adapter.currentGlobalIconStyle(), chosenStyle, uniformTiles)
            val customAccent = mgr.getCustomAccent(pkg)
            val effAccent = if (customAccent != 0) customAccent else autoAccent
            val iconScale = mgr.getIconScale(pkg)
            previewRim.alpha = if (effStyle == TileArtworkEngine.STYLE_MINIMAL_ICON) 110 else 255
            previewRim.setAccentTint(effAccent)
            updateAccentSwatch(customAccent)
            TileArtworkEngine.bindLivePreview(
                context = activity,
                cardContainer = previewCard,
                bannerView = previewBanner,
                iconView = previewIcon,
                effectiveStyle = effStyle,
                accentArgb = effAccent,
                iconScalePercent = iconScale,
                banner = previewRawBanner,
                curatedIcon = previewCuratedIcon,
                cornerRadiusDp = adapter.currentCardCornerRadiusDp()
            )
        }

        // Load high-res banner + curated squircle icon once so live style/accent/size toggles update instantly.
        AppExecutors.decode().execute {
            val pm = activity.packageManager
            val custom = mgr.getCustomDrawable(pkg, 320, 180)
            var loadedBanner: Drawable? = custom
            var loadedIcon: Drawable? = null
            runCatching {
                val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setPackage(pkg)
                val ri = pm.queryIntentActivities(launch, 0).firstOrNull()
                    ?: pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg), 0).firstOrNull()
                if (ri != null) {
                    if (loadedBanner == null) {
                        val ai = ri.activityInfo
                        val bId = if (ai.banner != 0) ai.banner else ai.applicationInfo.banner
                        val rawB = if (bId != 0) runCatching {
                            pm.getResourcesForApplication(ai.applicationInfo)
                                .getDrawableForDensity(bId, android.util.DisplayMetrics.DENSITY_XHIGH, null)
                        }.getOrNull() else ai.loadBanner(pm)
                        if (rawB != null && AppAdapter.isBannerShaped(rawB.intrinsicWidth, rawB.intrinsicHeight)) {
                            loadedBanner = ArtworkBudget.capBitmapDrawable(activity.resources, rawB, 320, 180)
                        }
                    }
                    val rawI = custom ?: TileArtworkEngine.loadHighResIcon(pm, ri, activity.resources.displayMetrics.densityDpi)
                    loadedIcon = TileArtworkEngine.shapeCuratedIcon(activity.resources, rawI, 128)
                }
            }
            val detectedAccent = ColorEngine.extractVividColor(loadedIcon ?: loadedBanner)
            AppExecutors.main().post {
                if (!dialog.isShowing) return@post
                previewRawBanner = loadedBanner
                if (loadedIcon != null) previewCuratedIcon = loadedIcon
                if (detectedAccent != 0 && detectedAccent != ColorEngine.DEFAULT_BANNER_FALLBACK) {
                    autoAccent = detectedAccent
                }
                refreshLivePreview()
            }
        }

        valEditName.text = mgr.get(pkg)?.label ?: activity.getString(R.string.reset_default)
        valStyle.text = styleName(mgr.getDisplayStyle(pkg))
        valAccent.text = accentName(mgr.getCustomAccent(pkg))
        valIconScale.text = iconScaleName(mgr.getIconScale(pkg))
        valGroup.text = groupDisplayName(mgr.getGroup(pkg))
        valLock.text = activity.getString(if (AppPinLock.isAppLocked(activity, pkg)) R.string.pin_status_locked else R.string.pin_status_unlocked)
        refreshLivePreview()

        val rowEditName = view.findViewById<View>(R.id.rowEditName)
        rowEditName.setOnClickListener {
            showCustomNameDialog(pkg, currentLabel) { newName ->
                valEditName.text = newName ?: activity.getString(R.string.reset_default)
                appTitle.text = newName ?: currentLabel
            }
        }
        val rowStyle = view.findViewById<View>(R.id.rowStyle)
        rowStyle.setOnClickListener {
            val styles = STYLE_RES.map(activity::getString).toTypedArray()
            val curIdx = STYLE_VALUES.indexOf(mgr.getDisplayStyle(pkg)).coerceAtLeast(0)
            showDropdownMenu(rowStyle, styles, curIdx) { chosen ->
                val styleVal = STYLE_VALUES[chosen]
                if (!mgr.setDisplayStyle(pkg, styleVal)) { customizationSaveFailed(); return@showDropdownMenu }
                valStyle.text = styleName(styleVal)
                refreshLivePreview()
                host.reloadApps(false)
                Toast.makeText(activity, styleName(styleVal), Toast.LENGTH_SHORT).show()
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
                Toast.makeText(activity, accentName(accent), Toast.LENGTH_SHORT).show()
            }
        }
        val rowIconScale = view.findViewById<View>(R.id.rowIconScale)
        rowIconScale.setOnClickListener {
            val labels = ICON_SCALE_RES.map(activity::getString).toTypedArray()
            val curIdx = ICON_SCALES.indexOf(mgr.getIconScale(pkg)).let { if (it >= 0) it else 1 }
            showDropdownMenu(rowIconScale, labels, curIdx) { chosen ->
                val scale = ICON_SCALES[chosen]
                if (!mgr.setIconScale(pkg, scale)) { customizationSaveFailed(); return@showDropdownMenu }
                valIconScale.text = iconScaleName(scale)
                refreshLivePreview()
                host.reloadApps(false)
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
                Toast.makeText(activity, if (locked) R.string.pin_app_locked_toast else R.string.pin_app_unlocked_toast, Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<View>(R.id.rowHide).setOnClickListener {
            if (!mgr.setHidden(pkg, true)) { customizationSaveFailed(); return@setOnClickListener }
            dialog.dismiss(); host.reloadApps(false)
            Toast.makeText(activity, R.string.app_hidden_toast, Toast.LENGTH_SHORT).show()
        }
        view.findViewById<View>(R.id.rowReset).setOnClickListener {
            if (!mgr.reset(pkg)) { customizationSaveFailed(); return@setOnClickListener }
            dialog.dismiss(); host.reloadApps(false)
            Toast.makeText(activity, R.string.reset_customization, Toast.LENGTH_SHORT).show()
        }
        view.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (activeEditIcon === previewIcon) { activeEditIcon = null; activeEditKey = null }
            AppAdapter.recordModalDismiss()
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

    private fun styleName(style: Int): String {
        val idx = STYLE_VALUES.indexOf(style)
        return activity.getString(if (idx >= 0) STYLE_RES[idx] else R.string.style_default)
    }

    private fun iconScaleName(scale: Int): String {
        val idx = ICON_SCALES.indexOf(scale)
        return if (idx >= 0) activity.getString(ICON_SCALE_RES[idx]) else "${scale}%"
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
            bindConfirmKey(row) { popup.dismiss(); onSelected(idx) }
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
            Toast.makeText(activity, R.string.app_saved_toast, Toast.LENGTH_SHORT).show()
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.edit_app_name).setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ -> save(input.text.toString().trim()) }
            .setNeutralButton(R.string.reset_default) { _, _ -> save(null) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun customizationSaveFailed() =
        Toast.makeText(activity, R.string.customization_save_failed, Toast.LENGTH_LONG).show()

    companion object {
        private val STYLE_VALUES = intArrayOf(
            AppCustomizationManager.STYLE_DEFAULT,
            AppCustomizationManager.STYLE_LIQUID_GLASS,
            AppCustomizationManager.STYLE_BRAND_PLATE,
            AppCustomizationManager.STYLE_BANNER_16_9,
            AppCustomizationManager.STYLE_MINIMAL_ICON
        )
        private val STYLE_RES = intArrayOf(
            R.string.style_default,
            R.string.style_liquid_glass,
            R.string.style_brand_plate,
            R.string.style_banner_16_9,
            R.string.style_minimal_icon
        )
        private val ICON_SCALES = intArrayOf(
            TileArtworkEngine.ICON_SCALE_COMPACT,
            TileArtworkEngine.ICON_SCALE_STANDARD,
            TileArtworkEngine.ICON_SCALE_BOLD
        )
        private val ICON_SCALE_RES = intArrayOf(
            R.string.icon_scale_compact,
            R.string.icon_scale_standard,
            R.string.icon_scale_bold
        )
        private val ACCENTS = intArrayOf(0, 0xFFFFFFFF.toInt(), 0xFF00E5FF.toInt(), 0xFFFFD700.toInt(), 0xFFFF2D55.toInt(), 0xFFAF52DE.toInt(), 0xFF30D158.toInt())
        private val ACCENT_RES = intArrayOf(
            R.string.accent_auto, R.string.accent_white, R.string.accent_cyan, R.string.accent_gold,
            R.string.accent_red, R.string.accent_purple, R.string.accent_emerald
        )

        /** Shared D-pad OK key guard so holding OK to open a menu never activates its first row on key-up. */
        fun bindConfirmKey(row: View, onActivate: Runnable) {
            row.setOnClickListener { onActivate.run() }
            var pressed = false
            row.setOnKeyListener { _, code, ev ->
                if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) return@setOnKeyListener false
                if (ev.action == KeyEvent.ACTION_DOWN) { if (ev.repeatCount == 0) pressed = true; return@setOnKeyListener true }
                val fire = pressed; pressed = false
                if (fire) onActivate.run()
                true
            }
        }
    }
}
