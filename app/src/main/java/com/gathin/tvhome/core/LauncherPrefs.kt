package com.gathin.tvhome.core

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import com.gathin.tvhome.Config

/**
 * Centralized, Direct-Boot-aware persistent preference registry.
 *
 * Eliminates scattered raw `getSharedPreferences(...)` calls across 16+ files while preserving
 * 100% existing XML filenames for seamless in-place upgrades.
 */
internal object LauncherPrefs {
    const val FILE_SETTINGS = Config.SETTINGS_NAME
    const val FILE_WALLPAPER_ROTATION = "wallpaper_rotation"
    const val FILE_BING_STATE = "bing_wallpaper_state"
    const val FILE_WALLPAPER_FEED = "wallpaper_feed"
    const val FILE_LOCAL_VIDEO_TITLES = "local_video_titles"
    const val FILE_BOOT = "boot"
    const val FILE_LAST_OPENED = "last_opened"
    const val FILE_APP_LOCK = "aura_app_lock"
    const val FILE_A11Y_HELPERS = "accessibility_helpers"
    const val FILE_SAFE_MODE_DE = "aura_safe_mode"
    const val FILE_GUARD_DE = "guard"

    @Volatile
    private var guardMigrated = false

    fun isUserUnlocked(context: Context): Boolean =
        context.getSystemService(UserManager::class.java)?.isUserUnlocked != false

    fun settings(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_SETTINGS, Context.MODE_PRIVATE)

    fun settingsRevision(context: Context): Long =
        settings(context).getLong(Config.SETTINGS_REVISION_KEY, 0L)

    fun bumpSettingsRevision(context: Context): Long {
        val sp = settings(context)
        val next = sp.getLong(Config.SETTINGS_REVISION_KEY, 0L) + 1L
        sp.edit().putLong(Config.SETTINGS_REVISION_KEY, next).apply()
        return next
    }

    fun soundEffectsEnabled(context: Context): Boolean =
        settings(context).getBoolean(Config.KEY_SOUND_EFFECTS, true)

    fun animationsEnabled(context: Context, defaultValue: Boolean): Boolean =
        settings(context).getBoolean(Config.KEY_ANIMATIONS, defaultValue)

    fun wallpaperRotation(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_WALLPAPER_ROTATION, Context.MODE_PRIVATE)

    fun bingState(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_BING_STATE, Context.MODE_PRIVATE)

    fun wallpaperFeed(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_WALLPAPER_FEED, Context.MODE_PRIVATE)

    fun localVideoTitles(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_LOCAL_VIDEO_TITLES, Context.MODE_PRIVATE)

    fun bootState(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_BOOT, Context.MODE_PRIVATE)

    fun lastOpened(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_LAST_OPENED, Context.MODE_PRIVATE)

    fun appLock(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_APP_LOCK, Context.MODE_PRIVATE)

    fun a11yHelpers(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_A11Y_HELPERS, Context.MODE_PRIVATE)

    /** Direct-Boot-safe Device Protected Storage for the anti-brick crash circuit breaker. */
    fun safeModeDe(context: Context): SharedPreferences =
        context.applicationContext.createDeviceProtectedStorageContext()
            .getSharedPreferences(FILE_SAFE_MODE_DE, Context.MODE_PRIVATE)

    /** Direct-Boot-safe Device Protected Storage for HomeKeyService standby guard with one-time CE->DE migration. */
    fun guardDe(context: Context): SharedPreferences {
        val app = context.applicationContext
        val deCtx = app.createDeviceProtectedStorageContext()
        if (!guardMigrated && isUserUnlocked(app)) {
            guardMigrated = true
            runCatching { deCtx.moveSharedPreferencesFrom(app, FILE_GUARD_DE) }
        }
        return deCtx.getSharedPreferences(FILE_GUARD_DE, Context.MODE_PRIVATE)
    }

    /** Clears risky preference keys synchronously during Safe Mode recovery. */
    fun removeSettingsKeysCommit(context: Context, prefName: String, keys: Array<String>) {
        context.applicationContext.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit().apply {
            for (key in keys) remove(key)
        }.commit()
    }
}
