package com.gathin.tvhome.core

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Anti-brick continuous-crash circuit breaker backed by Direct-Boot-safe Device Protected Storage.
 *
 * If Aura crashes [CRASH_THRESHOLD] times within [CRASH_WINDOW_MS] before reaching a stable
 * drawn state, [SafeModeGuard] automatically engages Safe Mode: disabling external `config.json`,
 * dynamic wallpapers, module cards, and advanced glass/motion effects so the TV always boots into
 * a clean, navigable app grid with a one-click reset/recovery bar.
 */
object SafeModeGuard {
    private const val TAG = "Aura.SafeMode"
    private const val PREFS = "aura_safe_mode"
    private const val KEY_CRASH_COUNT = "crash_count"
    private const val KEY_WINDOW_START_MS = "window_start_ms"
    private const val KEY_SAFE_MODE = "safe_mode_active"
    private const val KEY_LAST_CRASH_REASON = "last_crash_reason"

    const val CRASH_THRESHOLD = 3
    const val CRASH_WINDOW_MS = 20_000L
    const val HEALTHY_SETTLE_MS = 5_000L

    @Volatile private var installed = false
    @Volatile private var cachedSafeMode: Boolean? = null

    data class CrashState(
        val crashCount: Int,
        val windowStartMs: Long,
        val safeModeActive: Boolean
    )

    /** Pure, deterministic state transition for unit testing. */
    fun evaluateCrash(prev: CrashState, nowMs: Long): CrashState {
        val withinWindow = prev.windowStartMs > 0L && nowMs >= prev.windowStartMs && (nowMs - prev.windowStartMs) <= CRASH_WINDOW_MS
        val nextCount = if (withinWindow) prev.crashCount + 1 else 1
        val nextStart = if (withinWindow) prev.windowStartMs else nowMs
        val triggerSafe = prev.safeModeActive || nextCount >= CRASH_THRESHOLD
        return CrashState(nextCount, nextStart, triggerSafe)
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(context: Context): Boolean {
        cachedSafeMode?.let { return it }
        return runCatching { prefs(context).getBoolean(KEY_SAFE_MODE, false) }
            .getOrDefault(false)
            .also { cachedSafeMode = it }
    }

    fun lastCrashSummary(context: Context): String =
        runCatching { prefs(context).getString(KEY_LAST_CRASH_REASON, "").orEmpty() }.getOrDefault("")

    /** Installs a chaining UncaughtExceptionHandler once per process. */
    fun installCrashHandler(context: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
            val app = context.applicationContext
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { recordCrashNow(app, throwable) }
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun recordCrashNow(context: Context, throwable: Throwable) {
        val sp = prefs(context)
        val now = SystemClock.elapsedRealtime()
        val prev = CrashState(
            crashCount = sp.getInt(KEY_CRASH_COUNT, 0),
            windowStartMs = sp.getLong(KEY_WINDOW_START_MS, 0L),
            safeModeActive = sp.getBoolean(KEY_SAFE_MODE, false)
        )
        val next = evaluateCrash(prev, now)
        val reason = "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}".take(160)
        cachedSafeMode = next.safeModeActive
        // Synchronous commit() ensures state survives immediate process termination.
        sp.edit()
            .putInt(KEY_CRASH_COUNT, next.crashCount)
            .putLong(KEY_WINDOW_START_MS, next.windowStartMs)
            .putBoolean(KEY_SAFE_MODE, next.safeModeActive)
            .putString(KEY_LAST_CRASH_REASON, reason)
            .commit()
        Log.e(TAG, "Recorded crash #${next.crashCount} (safeMode=${next.safeModeActive}): $reason")
    }

    /** Clears transient crash streak once the desktop has rendered stably. */
    fun markHealthy(context: Context) {
        if (isActive(context)) return
        runCatching {
            val sp = prefs(context)
            if (sp.getInt(KEY_CRASH_COUNT, 0) > 0) {
                sp.edit().putInt(KEY_CRASH_COUNT, 0).putLong(KEY_WINDOW_START_MS, 0L).apply()
            }
        }
    }

    /** Exits Safe Mode without wiping user settings (lets user retry normal boot). */
    fun exitSafeMode(context: Context) {
        cachedSafeMode = false
        runCatching {
            prefs(context).edit()
                .putInt(KEY_CRASH_COUNT, 0)
                .putLong(KEY_WINDOW_START_MS, 0L)
                .putBoolean(KEY_SAFE_MODE, false)
                .remove(KEY_LAST_CRASH_REASON)
                .commit()
        }
    }

    /**
     * Recovery action: quarantines external `config.json` (renames to `.bak`) and resets visual/wallpaper
     * SharedPreferences keys, then clears Safe Mode so the launcher restarts cleanly.
     */
    fun resetRiskyConfigAndExit(context: Context, settingsPrefName: String, configFileName: String) {
        runCatching {
            context.getExternalFilesDir(null)?.let { dir ->
                val cfg = File(dir, configFileName)
                if (cfg.isFile) cfg.renameTo(File(dir, "$configFileName.safe_bak"))
            }
        }
        runCatching {
            context.getSharedPreferences(settingsPrefName, Context.MODE_PRIVATE).edit()
                .remove("wallpaper_source_mode")
                .remove("wallpaper_choice")
                .remove("custom_wallpaper_feed_url")
                .remove("advanced_effects")
                .commit()
        }
        exitSafeMode(context)
    }
}
