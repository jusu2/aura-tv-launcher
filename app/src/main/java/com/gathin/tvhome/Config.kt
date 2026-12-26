package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.WallpaperPolicy
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.settings.SettingsDiff
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.WallpaperMood
import com.gathin.tvhome.wallpaper.WallpaperRotation
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Environment
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.DeviceTier
import com.gathin.tvhome.core.SafeModeGuard
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Immutable launcher configuration merged from res/values/config.xml, optional external config.json
 * theme overlay, and on-TV SharedPreferences choices.
 */
internal data class Config(
    val dockApps: List<String> = emptyList(),
    val fillDock: Boolean = true,
    val hiddenApps: List<String> = emptyList(),
    val libraryApps: List<String> = emptyList(),
    val liveTvPackage: String = "",
    val liveTvAction: String = "",
    val liveTvInputId: String = "",
    val launchActions: Map<String, String> = emptyMap(),
    val appLabels: Map<String, String> = emptyMap(),
    val appBanners: Map<String, String> = emptyMap(),
    val sourcePanelService: String = "",
    val sourcePanelAction: String = "",
    val sourcePanelExtra: String = "",
    val coocaaSources: Boolean = false,
    val inputAction: String = "",
    val inputSources: List<String> = emptyList(),
    val inputUriScheme: String = "",
    val columns: Int = 4,
    val animations: Boolean = true,
    val advancedEffects: Boolean = false,
    val rowsBelowDock: Int = 0,
    val lunarDate: Boolean = false,
    val lunarUtcOffset: Int = -1,
    val dateBelowClock: Boolean = false,
    val vpnPill: Boolean = false,
    val locale: String = "",
    val greetingName: String = "",
    val moduleCards: Boolean = false,
    val reducedMotion: Boolean = false,
    val bootToLiveTv: Boolean = false,
    val openOnStartChoice: Boolean = false,
    val dockTitle: Boolean = true,
    val dockRow: Boolean = true,
    val topMenu: Boolean = false,
    val launcherSettingsButton: Boolean = false,
    val reorderButton: Boolean = false,
    val showNetworkPill: Boolean = true,
    val showInputsPill: Boolean = true,
    val iconOnlyButtons: Boolean = false,
    val iconOnlyInputs: Boolean = false,
    val libraryButton: Boolean = false,
    val showLibraryPill: Boolean = true,
    val wifiLabelWidth: Int = 0,
    val alwaysShowNames: Boolean = false,
    val wallpaperTrueColor: Boolean = false,
    val focusOvershoot: Boolean = true,
    val vpnApp: String = "",
    val showHomeSettingsShortcut: Boolean = false,
    val showStats: Boolean = false,
    val appLibrary: Boolean = true,
    val appLibrarySelection: Boolean = false,
    val libraryOkOpens: Boolean = false,
    val uniformTiles: Boolean = false,
    val backgroundColor: Int = 0xFF000000.toInt(),
    val skyIntensity: Int = 0,
    val settingsKeycodes: IntArray = IntArray(0),
    val inputKeycodes: IntArray = IntArray(0),
    val appKeys: List<String> = emptyList(),
    val keyFilter: Boolean = true,
    val gamepadPassthrough: Boolean = false,
    val consumeVolumeKeys: Boolean = false,
    val stockHomeRedirect: String = "",
    val powerOnHome: Boolean = false,
    val homeLongPressHome: Boolean = false,
    val powerOnHomeAlways: Boolean = false,
    val settingsKeyPanel: Boolean = false,
    val restoreKeyServices: Boolean = true,
    val wallpaperEnabled: Boolean = false,
    val wallpaper: File? = null,
    val wallpapers: List<File> = emptyList(),
    val wallpaperRotationMinutes: Int = 0,
    val wallpaperDim: Int = 0,
    val dockOpacity: Int = 100,
    val wallpaperOrder: String = WallpaperRotation.ORDER_SHUFFLE,
    val overlayApplied: Boolean = false,
    val cinematicHome: Boolean = false,
    val ambientGlow: Boolean = true,
    val appGlow: Boolean = false,
    val fadeRows: Boolean = false,
    val homeIdleClockMinutes: Int = 0,
    val dockGlass: Boolean = false,
    val dockEvenPadding: Boolean = false,
    val dockBand: Boolean = true,
    val cinematicDots: Boolean = true,
    val cinematicWhiteFocus: Boolean = false,
    val wifiStatusColor: Boolean = false,
    val cinematicArt: Int = 50,
    val cinematicScrim: Int = 100,
    val wallpaperMoods: Map<String, Set<String>> = emptyMap(),
    val glowStyle: String = GLOW_RADIAL,
    val glassStyle: String = GLASS_DEFAULT,
    val wallpaperCaptions: Boolean = false,
    val handleViewInputs: Boolean = false,
    val tileMenu: Boolean = true,
    val wifiStatusWarnings: Boolean = false,
    val topBarApps: List<String> = emptyList(),
    val showGreeting: Boolean = true,
    val headerWhite: Boolean = false,
    val clockWallpaper: Boolean = false,
    val clockWallpaperDim: Int = 0,
    val clockGlow: Boolean = true,
    val singleRow: Boolean = false,
    val dockBandAll: Boolean = false,
    val cardCornerRadius: Int = DEFAULT_CARD_RADIUS,
    val cardSpacing: Int = DEFAULT_CARD_SPACING,
    val cardFocusScale: Float = DEFAULT_CARD_FOCUS_SCALE,
    val iconStyle: Int = DEFAULT_ICON_STYLE,
    val wallpaperSource: String = UniversalWallpaperEngine.SOURCE_NONE
) {
    /** Clamps numeric bounds and normalizes dependent flags. */
    fun normalized(): Config = copy(
        columns = columns.coerceAtLeast(1),
        rowsBelowDock = rowsBelowDock.coerceAtLeast(0),
        skyIntensity = skyIntensity.coerceIn(0, 100),
        homeIdleClockMinutes = homeIdleClockMinutes.coerceAtLeast(0),
        glowStyle = glowStyle(glowStyle),
        glassStyle = glassStyle(glassStyle),
        clockWallpaperDim = clockWallpaperDim.coerceIn(0, 90),
        singleRow = singleRow && dockRow,
        wallpaperSource = wallpaperSource.ifEmpty { UniversalWallpaperEngine.SOURCE_NONE }
    )

    /** Structural comparison safe for IntArray fields (used by SettingsDiff). */
    fun structuralEquals(other: Config): Boolean =
        this == other.copy(settingsKeycodes = settingsKeycodes, inputKeycodes = inputKeycodes)
            && settingsKeycodes.contentEquals(other.settingsKeycodes)
            && inputKeycodes.contentEquals(other.inputKeycodes)

    companion object {
        private const val TAG = "TvHome.Config"
        const val FILE_NAME = "config.json"
        const val WALLPAPER_NAME = "wallpaper.jpg"
        const val SETTINGS_NAME = "launcher_settings"
        const val KEY_COLUMNS = "columns"
        const val KEY_ANIMATIONS = "animations"
        const val KEY_ADVANCED_EFFECTS = "advanced_effects"
        const val KEY_CUSTOM_WALLPAPER_FEED_URL = "custom_wallpaper_feed_url"
        const val KEY_SOUND_EFFECTS = "sound_effects"
        const val ROWS_BELOW_DOCK_KEY = "rows_below_dock"
        const val WALLPAPER_CHOICE_KEY = "wallpaper_choice"
        const val DOCK_OPACITY_KEY = "dock_opacity"
        const val SETTINGS_REVISION_KEY = "settings_revision"
        const val KEY_CARD_RADIUS = "card_corner_radius"
        const val KEY_CARD_SPACING = "card_spacing_dp"
        const val KEY_CARD_FOCUS_SCALE = "card_focus_scale"
        const val KEY_ICON_STYLE = "global_icon_style"
        const val DEFAULT_CARD_RADIUS = 44
        const val DEFAULT_CARD_SPACING = 35
        const val DEFAULT_CARD_FOCUS_SCALE = 1.08f
        const val DEFAULT_ICON_STYLE = AppCustomizationManager.STYLE_LIQUID_GLASS
        const val CARD_RADIUS_SCALE = 0.50f

        val SAFE_MODE_RESET_KEYS = arrayOf(
            UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE,
            WALLPAPER_CHOICE_KEY,
            KEY_CUSTOM_WALLPAPER_FEED_URL,
            KEY_ADVANCED_EFFECTS
        )

        /** Single source of truth: maps 0..100 slider preference linearly into 0..50 dp (squircle through full pill capsule). */
        fun cardCornerRadiusDp(sliderValue: Int): Int = Math.round(sliderValue.coerceIn(0, 100) * CARD_RADIUS_SCALE)
        const val GLOW_RADIAL = "radial"
        const val GLOW_HORIZON = "horizon"
        const val GLASS_DEFAULT = "glass"
        const val GLASS_RIM = "rim"
        const val GLASS_HALO = "halo"

        private const val THEME_REVISION_NAME = "theme_revision"
        private const val THEME_SIGNATURE_KEY = "theme_signature"
        private val THEME_RESET_KEYS = arrayOf(
            KEY_COLUMNS, KEY_ANIMATIONS, KEY_ADVANCED_EFFECTS, ROWS_BELOW_DOCK_KEY,
            WALLPAPER_CHOICE_KEY, DOCK_OPACITY_KEY,
            UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE, UniversalWallpaperEngine.KEY_ROTATION_INTERVAL
        )

        private data class Snapshot(
            val rev: Long,
            val locale: String,
            val checkedAtMs: Long,
            val key: String,
            val config: Config
        )
        private val themeSyncLock = Any()
        @Volatile private var cachedSnapshot: Snapshot? = null

        fun settingsChanged(seen: Long, current: Long): Boolean = seen != current
        fun invalidateCache() { cachedSnapshot = null }
        fun dir(ctx: Context): File? = ctx.getExternalFilesDir(null)
        fun chosenDockOpacity(chosen: Int, theme: Int): Int = if (chosen in 0..100) chosen else theme

        fun preloadAsync(ctx: Context, onLoaded: ((Config) -> Unit)? = null) {
            val app = ctx.applicationContext
            AppExecutors.io().execute {
                val loaded = runCatching { load(app) }.getOrNull()
                if (loaded != null && onLoaded != null) onLoaded(loaded)
            }
        }

        /** Lock-free cold-start fast path: uses cached snapshot or internal mirror without blocking on external FUSE/SDCardFS. */
        fun fastForColdStart(ctx: Context): Config {
            val snap = cachedSnapshot
            if (snap != null) {
                val rev = ctx.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE).getLong(SETTINGS_REVISION_KEY, -1L)
                val localeTag = ctx.resources.configuration.locales.toLanguageTags()
                if (snap.rev == rev && snap.locale == localeTag) return snap.config
            }
            return loadInternal(ctx, allowExternalStorage = false)
        }

        fun cached(ctx: Context?): Config? {
            ctx ?: return null
            if (ctx.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return null
            val rev = ctx.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE).getLong(SETTINGS_REVISION_KEY, -1L)
            val localeTag = ctx.resources.configuration.locales.toLanguageTags()
            val now = SystemClock.elapsedRealtime()
            val snap = cachedSnapshot
            if (snap != null && snap.rev == rev && snap.locale == localeTag && now - snap.checkedAtMs < 500L) {
                return snap.config
            }
            val key = snapshotKey(ctx, rev, localeTag)
            if (snap != null && snap.key == key) {
                cachedSnapshot = snap.copy(checkedAtMs = now)
                return snap.config
            }
            return load(ctx)
        }

        fun motionPolicy(ctx: Context): Motion.Policy {
            val cfg = cached(ctx) ?: fastForColdStart(ctx)
            val anim = ctx.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ANIMATIONS, cfg.animations)
            return Motion.Policy(anim, cfg.reducedMotion, cfg.focusOvershoot, cfg.advancedEffects)
        }

        fun glowStyle(value: String?): String =
            if (value != null && GLOW_HORIZON.equals(value.trim(), ignoreCase = true)) GLOW_HORIZON else GLOW_RADIAL

        fun glassStyle(value: String?): String = when (value?.trim()?.lowercase()) {
            GLASS_RIM -> GLASS_RIM
            GLASS_HALO -> GLASS_HALO
            else -> GLASS_DEFAULT
        }

        fun packageMap(entries: List<String>): Map<String, String> = HashMap<String, String>().apply {
            for (entry in entries) {
                val eq = entry.indexOf('=')
                if (eq <= 0) continue
                val pkg = entry.substring(0, eq).trim()
                val value = entry.substring(eq + 1).trim()
                if (pkg.isNotEmpty() && value.isNotEmpty()) put(pkg, value)
            }
        }

        fun load(ctx: Context): Config = loadInternal(ctx, allowExternalStorage = true)

        private fun loadInternal(ctx: Context, allowExternalStorage: Boolean): Config {
            val safeMode = SafeModeGuard.isActive(ctx)
            val lowTier = !safeMode && DeviceTier.isLowTier(ctx)
            val res = ctx.resources
            val dir = if (allowExternalStorage && !safeMode) dir(ctx) else null
            val file = dir?.let { File(it, FILE_NAME) }
            val mounted = allowExternalStorage && !safeMode && Environment.MEDIA_MOUNTED == Environment.getExternalStorageState()
            val json = if (safeMode) null else readOverlay(ctx, file, mounted)

            fun bool(id: Int, key: String): Boolean = res.getBoolean(id).let { json?.bool(key, it) ?: it }
            fun str(id: Int, key: String): String = res.getString(id).trim().let { json?.str(key, it) ?: it }
            fun intIn(id: Int, key: String, min: Int, max: Int): Int = res.getInteger(id).let { json?.intIn(key, it, min, max) ?: it }
            fun strList(id: Int, key: String): List<String> = res.getStringArray(id).toList().let { json?.strList(key, it) ?: it }
            fun posIntArr(id: Int, key: String): IntArray = res.getIntArray(id).let { json?.posIntArray(key, it) ?: it }

            val topBarApps = strList(R.array.top_bar_apps, "top_bar_apps")
            val hidden = ArrayList(strList(R.array.hidden_apps, "hidden_apps")).apply {
                for (pkg in topBarApps) if (pkg !in this) add(pkg)
            }

            val choices = ctx.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE)
            if (mounted) synchronized(themeSyncLock) { syncThemeChoices(choices, dir, file) }
            val columns = choices.getInt(KEY_COLUMNS, intIn(R.integer.columns, KEY_COLUMNS, 1, 8))
                .takeIf { it in 4..7 } ?: intIn(R.integer.columns, KEY_COLUMNS, 1, 8)
            val rowsBelowDock = choices.getInt(ROWS_BELOW_DOCK_KEY, intIn(R.integer.rows_below_dock, "rows_below_dock", 0, 3))
                .takeIf { it in 0..3 } ?: intIn(R.integer.rows_below_dock, "rows_below_dock", 0, 3)

            var wallpaper = if (safeMode) null else dir?.let { File(it, WALLPAPER_NAME) }?.takeIf { it.isFile && it.length() > 0 }
            val themeWallpaper = !safeMode && (json == null || json.bool("wallpaper", true))
            val hasWallDirMedia = !safeMode && dir != null && WallpaperRotation.hasAnyMedia(File(dir, "wallpapers"))
            val source = if (safeMode) UniversalWallpaperEngine.SOURCE_NONE else WallpaperPolicy.source(
                choices.getString(UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE, null),
                themeWallpaper, wallpaper != null || hasWallDirMedia
            )
            val enabled = !safeMode && source != UniversalWallpaperEngine.SOURCE_NONE
            val localOrCarousel = source == UniversalWallpaperEngine.SOURCE_LOCAL || source == UniversalWallpaperEngine.SOURCE_CAROUSEL
            var rotMin = json?.intIn("wallpaper_rotation_minutes", 0, 0, 1440) ?: 0
            if (enabled && localOrCarousel && hasWallDirMedia && rotMin <= 0) rotMin = 30

            val wallpapers = ArrayList<File>()
            val choice = choices.getString(WALLPAPER_CHOICE_KEY, null)
            when {
                !enabled -> wallpaper = null
                choice != null && (choice.startsWith("http://") || choice.startsWith("https://") || choice.startsWith("content://")) -> {
                    wallpaper = File(choice).also(wallpapers::add)
                }
                allowExternalStorage && localOrCarousel && choice != null -> {
                    WallpaperRotation.chosen(WallpaperRotation.allAvailable(ctx, dir), wallpaper, choice)?.let {
                        wallpapers.addAll(it); wallpaper = it.firstOrNull()
                    }
                }
                wallpaper != null && !hasWallDirMedia -> wallpaper?.let(wallpapers::add)
            }

            val rawSpacing = choices.getInt(KEY_CARD_SPACING, DEFAULT_CARD_SPACING)
            return Config(
                dockApps = strList(R.array.dock_apps, "dock_apps"),
                fillDock = bool(R.bool.fill_dock, "fill_dock"),
                hiddenApps = hidden,
                libraryApps = strList(R.array.library_apps, "library_apps"),
                liveTvPackage = str(R.string.live_tv_package, "live_tv_package"),
                liveTvAction = str(R.string.live_tv_action, "live_tv_action"),
                liveTvInputId = str(R.string.live_tv_input_id, "live_tv_input_id"),
                launchActions = packageMap(strList(R.array.launch_actions, "launch_actions")),
                appLabels = packageMap(strList(R.array.app_labels, "app_labels")),
                appBanners = packageMap(strList(R.array.app_banners, "app_banners")),
                sourcePanelService = str(R.string.source_panel_service, "source_panel_service"),
                sourcePanelAction = str(R.string.source_panel_action, "source_panel_action"),
                sourcePanelExtra = str(R.string.source_panel_extra, "source_panel_extra"),
                coocaaSources = bool(R.bool.coocaa_sources, "coocaa_sources"),
                inputAction = str(R.string.input_action, "input_action"),
                inputSources = strList(R.array.input_sources, "input_sources"),
                inputUriScheme = str(R.string.input_uri_scheme, "input_uri_scheme"),
                columns = columns,
                animations = !safeMode && choices.getBoolean(KEY_ANIMATIONS, if (lowTier) false else bool(R.bool.animations, KEY_ANIMATIONS)),
                advancedEffects = !safeMode && choices.getBoolean(KEY_ADVANCED_EFFECTS, if (lowTier) false else bool(R.bool.advanced_effects, KEY_ADVANCED_EFFECTS)),
                rowsBelowDock = rowsBelowDock,
                lunarDate = bool(R.bool.lunar_date, "lunar_date"),
                lunarUtcOffset = json?.intIn("lunar_utc_offset", -1, -1, 14) ?: -1,
                dateBelowClock = bool(R.bool.date_below_clock, "date_below_clock"),
                vpnPill = bool(R.bool.vpn_pill, "vpn_pill"),
                locale = str(R.string.locale, "locale"),
                greetingName = str(R.string.greeting_name, "greeting_name"),
                moduleCards = !safeMode && bool(R.bool.module_cards, "module_cards"),
                reducedMotion = safeMode || lowTier || bool(R.bool.reduced_motion, "reduced_motion"),
                bootToLiveTv = bool(R.bool.boot_to_live_tv, "boot_to_live_tv"),
                openOnStartChoice = bool(R.bool.open_on_start_choice, "open_on_start_choice"),
                dockTitle = bool(R.bool.dock_title, "dock_title"),
                dockRow = bool(R.bool.dock_row, "dock_row"),
                topMenu = bool(R.bool.top_menu, "top_menu"),
                launcherSettingsButton = bool(R.bool.launcher_settings_button, "launcher_settings_button"),
                reorderButton = bool(R.bool.reorder_button, "reorder_button"),
                showNetworkPill = bool(R.bool.show_network_pill, "show_network_pill"),
                showInputsPill = bool(R.bool.show_inputs_pill, "show_inputs_pill"),
                iconOnlyButtons = bool(R.bool.icon_only_buttons, "icon_only_buttons"),
                iconOnlyInputs = bool(R.bool.icon_only_inputs, "icon_only_inputs"),
                libraryButton = bool(R.bool.library_button, "library_button"),
                showLibraryPill = bool(R.bool.show_library_pill, "show_library_pill"),
                wifiLabelWidth = intIn(R.integer.wifi_label_width, "wifi_label_width", 0, 300),
                alwaysShowNames = bool(R.bool.always_show_names, "always_show_names"),
                wallpaperTrueColor = !safeMode && !lowTier && bool(R.bool.wallpaper_true_color, "wallpaper_true_color"),
                focusOvershoot = bool(R.bool.focus_overshoot, "focus_overshoot"),
                vpnApp = str(R.string.vpn_app, "vpn_app"),
                showHomeSettingsShortcut = bool(R.bool.show_home_settings_shortcut, "show_home_settings_shortcut"),
                showStats = bool(R.bool.show_stats, "show_stats"),
                appLibrary = bool(R.bool.app_library, "app_library"),
                appLibrarySelection = bool(R.bool.app_library_selection, "app_library_selection"),
                libraryOkOpens = bool(R.bool.library_ok_opens, "library_ok_opens"),
                uniformTiles = bool(R.bool.uniform_tiles, "uniform_tiles"),
                backgroundColor = json?.color("background_color", 0xFF000000.toInt()) ?: 0xFF000000.toInt(),
                skyIntensity = intIn(R.integer.sky_intensity, "sky_intensity", 0, 100),
                settingsKeycodes = posIntArr(R.array.settings_key_keycodes, "settings_key_keycodes"),
                inputKeycodes = posIntArr(R.array.input_key_keycodes, "input_key_keycodes"),
                appKeys = strList(R.array.app_keys, "app_keys"),
                keyFilter = bool(R.bool.key_filter, "key_filter"),
                gamepadPassthrough = bool(R.bool.gamepad_passthrough, "gamepad_passthrough"),
                consumeVolumeKeys = bool(R.bool.consume_volume_keys, "consume_volume_keys"),
                stockHomeRedirect = str(R.string.stock_home_redirect, "stock_home_redirect"),
                powerOnHome = bool(R.bool.power_on_home, "power_on_home"),
                homeLongPressHome = bool(R.bool.home_long_press_home, "home_long_press_home"),
                powerOnHomeAlways = bool(R.bool.power_on_home_always, "power_on_home_always"),
                settingsKeyPanel = bool(R.bool.settings_key_panel, "settings_key_panel"),
                restoreKeyServices = bool(R.bool.restore_key_services, "restore_key_services"),
                wallpaperEnabled = enabled,
                wallpaper = wallpaper,
                wallpapers = wallpapers,
                wallpaperRotationMinutes = rotMin,
                wallpaperDim = json?.intIn("wallpaper_dim", 0, 0, 90) ?: 0,
                dockOpacity = chosenDockOpacity(choices.getInt(DOCK_OPACITY_KEY, -1), json?.intIn("dock_opacity", 100, 0, 100) ?: 100),
                wallpaperOrder = json?.str("wallpaper_order", WallpaperRotation.ORDER_SHUFFLE)
                    ?.takeIf(WallpaperRotation::validOrder) ?: WallpaperRotation.ORDER_SHUFFLE,
                overlayApplied = json != null,
                cinematicHome = bool(R.bool.cinematic_home, "cinematic_home"),
                ambientGlow = !safeMode && !lowTier && bool(R.bool.ambient_glow, "ambient_glow"),
                appGlow = !safeMode && !lowTier && bool(R.bool.app_glow, "app_glow"),
                fadeRows = !safeMode && bool(R.bool.fade_rows, "fade_rows"),
                homeIdleClockMinutes = intIn(R.integer.home_idle_clock_minutes, "home_idle_clock_minutes", 0, 1440),
                dockGlass = !safeMode && !lowTier && bool(R.bool.dock_glass, "dock_glass"),
                dockEvenPadding = bool(R.bool.dock_even_padding, "dock_even_padding"),
                dockBand = bool(R.bool.dock_band, "dock_band"),
                cinematicDots = bool(R.bool.cinematic_dots, "cinematic_dots"),
                cinematicWhiteFocus = bool(R.bool.cinematic_white_focus, "cinematic_white_focus"),
                wifiStatusColor = bool(R.bool.wifi_status_color, "wifi_status_color"),
                cinematicArt = intIn(R.integer.cinematic_art, "cinematic_art", 0, 100),
                cinematicScrim = intIn(R.integer.cinematic_scrim, "cinematic_scrim", 0, 100),
                wallpaperMoods = json?.optJSONObject("wallpaper_moods")?.let(::moods) ?: moods(res.getString(R.string.wallpaper_moods)),
                glowStyle = str(R.string.glow_style, "glow_style"),
                glassStyle = str(R.string.glass_style, "glass_style"),
                wallpaperCaptions = bool(R.bool.wallpaper_captions, "wallpaper_captions"),
                handleViewInputs = bool(R.bool.handle_view_inputs, "handle_view_inputs"),
                tileMenu = bool(R.bool.tile_menu, "tile_menu"),
                wifiStatusWarnings = bool(R.bool.wifi_status_warnings, "wifi_status_warnings"),
                topBarApps = topBarApps,
                showGreeting = bool(R.bool.show_greeting, "show_greeting"),
                headerWhite = bool(R.bool.header_white, "header_white"),
                clockWallpaper = bool(R.bool.clock_wallpaper, "clock_wallpaper"),
                clockWallpaperDim = intIn(R.integer.clock_wallpaper_dim, "clock_wallpaper_dim", 0, 90),
                clockGlow = bool(R.bool.clock_glow, "clock_glow"),
                singleRow = bool(R.bool.single_row, "single_row"),
                dockBandAll = bool(R.bool.dock_band_all, "dock_band_all"),
                cardCornerRadius = choices.getInt(KEY_CARD_RADIUS, DEFAULT_CARD_RADIUS),
                cardSpacing = if (rawSpacing in 1..24) Math.round(rawSpacing / 0.4f) else rawSpacing,
                cardFocusScale = choices.getFloat(KEY_CARD_FOCUS_SCALE, DEFAULT_CARD_FOCUS_SCALE),
                iconStyle = choices.getInt(KEY_ICON_STYLE, DEFAULT_ICON_STYLE),
                wallpaperSource = source
            ).normalized().also {
                if (allowExternalStorage) {
                    val rev = choices.getLong(SETTINGS_REVISION_KEY, -1L)
                    val localeTag = ctx.resources.configuration.locales.toLanguageTags()
                    cachedSnapshot = Snapshot(rev, localeTag, SystemClock.elapsedRealtime(), snapshotKey(ctx, rev, localeTag), it)
                }
            }
        }

        private fun snapshotKey(ctx: Context, rev: Long, localeTag: String): String {
            val d = dir(ctx)
            val mounted = Environment.MEDIA_MOUNTED == Environment.getExternalStorageState()
            return "$rev|$localeTag|$mounted|${fileStamp(d?.let { File(it, FILE_NAME) })}|" +
                "${fileStamp(d?.let { File(it, THEME_REVISION_NAME) })}|${fileStamp(d?.let { File(it, WALLPAPER_NAME) })}|" +
                "${fileStamp(d?.let { File(it, "wallpapers") })}|${fileStamp(File("/sdcard/Wallpapers"))}"
        }

        private fun syncThemeChoices(choices: SharedPreferences, dir: File?, config: File?) {
            val token = dir?.let { File(it, THEME_REVISION_NAME) }
                ?.takeIf { it.isFile && it.length() <= 64 }
                ?.let { runCatching { it.readText(StandardCharsets.US_ASCII) }.getOrNull() }
                ?.takeIf { it.isNotEmpty() } ?: "absent"
            val signature = "${fileStamp(config)}:$token"
            val seen = choices.getString(THEME_SIGNATURE_KEY, null)
            if (seen == signature) return
            choices.edit().apply {
                if (seen != null || token != "absent") THEME_RESET_KEYS.forEach { remove(it) }
                putString(THEME_SIGNATURE_KEY, signature)
            }.apply()
        }

        private fun fileStamp(f: File?): String =
            if (f != null && f.isFile) "${f.length()}@${f.lastModified()}" else "absent"

        private fun readOverlay(ctx: Context, file: File?, mounted: Boolean): JSONObject? {
            val copy = File(ctx.filesDir, FILE_NAME)
            if (!mounted) return readJson(copy)
            val json = readJson(file)
            if (json == null) {
                if (copy.exists()) AppExecutors.diskWrite().execute { copy.delete() }
            } else {
                val encoded = json.toString().toByteArray(StandardCharsets.UTF_8)
                AppExecutors.diskWrite().execute {
                    val same = copy.isFile && copy.length() == encoded.size.toLong()
                        && runCatching { copy.readBytes().contentEquals(encoded) }.getOrDefault(false)
                    if (!same) {
                        try { copy.writeBytes(encoded) }
                        catch (e: IOException) { Log.w(TAG, "could not keep a copy of $file: ${e.message}") }
                    }
                }
            }
            return json
        }

        private fun readJson(file: File?): JSONObject? {
            if (file == null || !file.isFile) return null
            if (file.length() > 64 * 1024) { Log.w(TAG, "ignoring $file: larger than 64 KB"); return null }
            return try {
                JSONObject(file.readText(StandardCharsets.UTF_8).removePrefix("\uFEFF"))
            } catch (e: Exception) {
                Log.w(TAG, "ignoring $file: ${e.message}"); null
            }
        }

        private fun moods(text: String): Map<String, Set<String>> =
            if (text.isBlank()) emptyMap() else try { moods(JSONObject(text)) } catch (_: JSONException) { emptyMap() }

        private fun moods(o: JSONObject): Map<String, Set<String>> = HashMap<String, Set<String>>().apply {
            for (mood in WallpaperMood.ALL) {
                val names = o.optJSONArray(mood) ?: continue
                val group = HashSet<String>().apply {
                    for (i in 0 until names.length()) {
                        val name = names.optString(i, "").trim()
                        if (ThemeFiles.collectionImage(name)) add(name)
                    }
                }
                if (group.isNotEmpty()) put(mood, group)
            }
        }

        private fun JSONObject.str(key: String, fallback: String): String =
            (opt(key) as? String)?.trim() ?: fallback

        private fun JSONObject.bool(key: String, fallback: Boolean): Boolean =
            (opt(key) as? Boolean) ?: fallback

        private fun JSONObject.intIn(key: String, fallback: Int, min: Int, max: Int): Int {
            val v = (opt(key) as? Number)?.toInt() ?: return fallback
            return if (v in min..max) v else fallback
        }

        private fun JSONObject.color(key: String, fallback: Int): Int {
            val v = opt(key) as? String ?: return fallback
            return try { Color.parseColor(v.trim()) or 0xFF000000.toInt() } catch (_: IllegalArgumentException) { fallback }
        }

        private fun JSONObject.posIntArray(key: String, fallback: IntArray): IntArray {
            val a = opt(key) as? JSONArray ?: return fallback
            val out = IntArray(a.length())
            for (i in 0 until a.length()) {
                val n = (a.opt(i) as? Number)?.toInt() ?: return fallback
                if (n < 1) return fallback
                out[i] = n
            }
            return out
        }

        private fun JSONObject.strList(key: String, fallback: List<String>): List<String> {
            val a = opt(key) as? JSONArray ?: return fallback
            return ArrayList<String>().apply {
                for (i in 0 until a.length()) {
                    val s = (a.opt(i) as? String)?.trim()
                    if (!s.isNullOrEmpty()) add(s)
                }
            }
        }
    }
}
