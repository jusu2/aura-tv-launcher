package com.gathin.tvhome.core

import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.RustCore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Honest, zero-fake-metrics one-click background memory cleaner.
 * - Uses standard `KILL_BACKGROUND_PROCESSES` while strictly protecting Aura, Accessibility helpers,
 *   VPN apps, active wallpaper plugins, and core Android system packages.
 * - Trims Aura's own dormant drawable caches and reports real before/after `/proc/meminfo`
 *   (via RustCore) alongside Android `ActivityManager.MemoryInfo` reclaimable memory.
 */
object MemoryCleaner {
    data class RamSnapshot(
        val kernelAvailMb: Long,
        val androidAvailMb: Long,
        val totalMb: Long
    )

    data class CleanResult(
        val before: RamSnapshot,
        val after: RamSnapshot,
        val targetedApps: Int
    ) {
        val kernelFreedMb: Long get() = maxOf(0L, after.kernelAvailMb - before.kernelAvailMb)
        val androidFreedMb: Long get() = maxOf(0L, after.androidAvailMb - before.androidAvailMb)
        val displayFreedMb: Long get() = maxOf(kernelFreedMb, androidFreedMb)
    }

    private val CORE_PROTECTED = setOf(
        "android",
        "com.android.systemui",
        "com.android.tv.settings",
        "com.android.settings",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.bluetooth",
        "com.android.networkstack.process",
        "com.google.android.tv.remote.service",
        "com.google.android.inputmethod.latin"
    )

    private val cleaning = AtomicBoolean(false)

    /** Pure filter for unit testing: excludes core system, self, and user-protected packages. */
    fun filterKillablePackages(candidates: Collection<String>, protectedPackages: Set<String>): List<String> =
        candidates.asSequence()
            .filter { it.isNotEmpty() && it !in CORE_PROTECTED && it !in protectedPackages }
            .distinct()
            .toList()

    /** Reads real Linux `/proc/meminfo` (via RustCore) + Android `ActivityManager.MemoryInfo`. */
    fun snapshot(context: Context): RamSnapshot {
        val app = context.applicationContext
        val am = app.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val androidAvailMb = mi.availMem / (1024L * 1024L)
        val totalMb = mi.totalMem / (1024L * 1024L)
        val nativeStats = LongArray(5)
        val kernelAvailMb = if (RustCore.sampleSystemStats(Environment.getDataDirectory().absolutePath, true, nativeStats) && nativeStats[3] >= 0L) {
            nativeStats[3]
        } else {
            androidAvailMb
        }
        return RamSnapshot(kernelAvailMb, androidAvailMb, totalMb)
    }

    fun cleanAsync(context: Context, onComplete: (CleanResult) -> Unit) {
        if (!cleaning.compareAndSet(false, true)) return
        val app = context.applicationContext
        AppExecutors.io().execute {
            try {
                val before = snapshot(app)
                val am = app.getSystemService(ActivityManager::class.java)
                val protected = collectProtectedPackages(app)
                val candidates = collectInstalledLaunchables(app)
                val targets = filterKillablePackages(candidates, protected)
                if (am != null) {
                    for (pkg in targets) {
                        runCatching { am.killBackgroundProcesses(pkg) }
                    }
                }
                // Trim Aura's own dormant bitmap caches and hint GC.
                runCatching { AppCustomizationManager.getInstance(app).clearImageCache() }
                Runtime.getRuntime().gc()
                try { Thread.sleep(350L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                val after = snapshot(app)
                val res = CleanResult(before, after, targets.size)
                AppExecutors.main().post { onComplete(res) }
            } finally {
                cleaning.set(false)
            }
        }
    }

    fun runInteractive(activity: Activity, onDone: ((CleanResult) -> Unit)? = null) {
        val runningToast = Toast.makeText(activity, R.string.memory_boost_running, Toast.LENGTH_SHORT)
        runningToast.show()
        cleanAsync(activity) { res ->
            if (activity.isFinishing || activity.isDestroyed) return@cleanAsync
            runningToast.cancel()
            val msg = if (res.displayFreedMb >= 4L) {
                activity.getString(
                    R.string.memory_boost_freed_fmt,
                    res.displayFreedMb,
                    res.after.kernelAvailMb,
                    res.after.totalMb
                )
            } else {
                activity.getString(
                    R.string.memory_boost_trimmed_fmt,
                    res.after.kernelAvailMb,
                    res.after.totalMb
                )
            }
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            onDone?.invoke(res)
        }
    }

    private fun collectProtectedPackages(app: Context): Set<String> = HashSet<String>().apply {
        add(app.packageName)
        runCatching {
            val enabledA11y = Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            enabledA11y?.split(':')?.forEach { entry ->
                ComponentName.unflattenFromString(entry)?.packageName?.let(::add)
            }
        }
        // Protect whichever TV keyboard / IME is currently active (Leanback, Gboard, Sogou, iFlytek, etc.).
        runCatching {
            val ime = Settings.Secure.getString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ime?.let(ComponentName::unflattenFromString)?.packageName?.let(::add)
        }
        runCatching {
            val sp = app.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
            sp.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, null)
                ?.let(ComponentName::unflattenFromString)?.packageName?.let(::add)
            Config.cached(app)?.vpnApp?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    private fun collectInstalledLaunchables(app: Context): Set<String> {
        val pm = app.packageManager
        val out = HashSet<String>()
        for (cat in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            runCatching {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0)
                    .mapNotNullTo(out) { it.activityInfo?.packageName }
            }
        }
        return out
    }
}
