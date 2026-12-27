package com.gathin.tvhome.library

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import com.gathin.tvhome.cards.Cards
import com.gathin.tvhome.icons.AppCustomizationManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight, zero-Drawable / zero-Bitmap installed-application metadata repository.
 *
 * Eliminates repeated cross-process `PackageManager.queryIntentActivities` scans across
 * AppLibrary, SystemSettingsPage, and MemoryCleaner while keeping peak RAM under ~8 KB and
 * invalidating deterministically on `packageSequence` changes, locale changes, or memory trim.
 */
internal object AppCatalog {

    data class Entry(
        val pkg: String,
        val activityName: String,
        val label: String,
        val isTv: Boolean,
        val firstInstallTime: Long,
        val lastUpdateTime: Long,
        val isGame: Boolean,
        val resolveInfo: ResolveInfo? = null
    ) {
        fun componentName(): ComponentName = ComponentName(pkg, activityName)
    }

    data class Snapshot(
        val sequenceNumber: Int,
        val localeTag: String,
        val entries: List<Entry>,
        val tvPackages: Set<String>,
        val leanbackResolveInfos: List<ResolveInfo> = emptyList()
    ) {
        val byPackage: Map<String, Entry> by lazy(LazyThreadSafetyMode.NONE) { entries.associateBy { it.pkg } }
    }

    private data class CachedLabel(val updated: Long, val label: String, val locale: String)

    private val lock = Any()
    private val labelCache = ConcurrentHashMap<String, CachedLabel>()
    @Volatile private var cachedSnapshot: Snapshot? = null

    /** Drops cached catalog snapshot (call on package broadcasts or background trim). */
    fun invalidate() {
        cachedSnapshot = null
    }

    /** Clears both snapshot and per-package label cache (memory trim). */
    fun clearAll() {
        cachedSnapshot = null
        labelCache.clear()
    }

    /**
     * Returns an up-to-date catalog of exported launchable apps (excluding Aura itself).
     * O(1) when neither `ChangedPackages` sequence nor active locale has changed.
     */
    fun query(context: Context, forceRefresh: Boolean = false): Snapshot {
        val app = context.applicationContext
        val pm = app.packageManager
        val localeTag = app.resources.configuration.locales.toLanguageTags()
        val snap = cachedSnapshot
        if (!forceRefresh && snap != null && snap.localeTag == localeTag) {
            val changed = runCatching { pm.getChangedPackages(snap.sequenceNumber) }.getOrNull()
            if (changed == null || changed.packageNames.isEmpty()) return snap
        }
        synchronized(lock) {
            val latest = cachedSnapshot
            if (!forceRefresh && latest != null && latest.localeTag == localeTag) {
                val changed = runCatching { pm.getChangedPackages(latest.sequenceNumber) }.getOrNull()
                if (changed == null || changed.packageNames.isEmpty()) return latest
            }
            val built = scanLocked(app, pm, localeTag)
            cachedSnapshot = built
            return built
        }
    }

    /** Returns display label honoring user customization -> catalog cleaned label -> PackageManager fallback. */
    fun displayLabel(context: Context, pkg: String): String {
        val custom = runCatching { AppCustomizationManager.getInstance(context).getLabel(pkg, null) }.getOrNull()
        if (!custom.isNullOrEmpty()) return custom
        cachedSnapshot?.byPackage?.get(pkg)?.label?.let { return it }
        val pm = context.packageManager
        return runCatching {
            Cards.cleanLabel(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(), pkg)
        }.getOrDefault(pkg)
    }

    private fun scanLocked(app: Context, pm: PackageManager, localeTag: String): Snapshot {
        val seq = runCatching { pm.getChangedPackages(0)?.sequenceNumber ?: 0 }.getOrDefault(0)
        val self = app.packageName
        val unique = LinkedHashMap<String, ResolveInfo>()
        val tv = HashSet<String>()
        var leanbackRaw: List<ResolveInfo> = emptyList()
        for (cat in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val list = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0) }
                .getOrDefault(emptyList())
            if (cat == Intent.CATEGORY_LEANBACK_LAUNCHER) leanbackRaw = list
            for (info in list) {
                val ai = info.activityInfo ?: continue
                if (!ai.exported) continue
                val pkg = ai.packageName
                if (cat == Intent.CATEGORY_LEANBACK_LAUNCHER) tv.add(pkg)
                if (pkg != self) unique.putIfAbsent(pkg, info)
            }
        }

        val entries = ArrayList<Entry>(unique.size)
        for ((pkg, info) in unique) {
            val ai = info.activityInfo ?: continue
            var firstInstall = 0L
            var lastUpdate = 0L
            var isGame = false
            runCatching {
                val pi = pm.getPackageInfo(pkg, 0)
                firstInstall = pi.firstInstallTime
                lastUpdate = pi.lastUpdateTime
                val appInfo = pi.applicationInfo
                @Suppress("DEPRECATION")
                isGame = appInfo != null && ((appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                    || (Build.VERSION.SDK_INT >= 26 && appInfo.category == ApplicationInfo.CATEGORY_GAME))
            }
            var cached = labelCache[pkg]
            if (cached == null || cached.updated != lastUpdate || cached.locale != localeTag) {
                val clean = runCatching { Cards.cleanLabel(info.loadLabel(pm).toString(), pkg) }.getOrDefault(pkg)
                cached = CachedLabel(lastUpdate, clean, localeTag)
                labelCache[pkg] = cached
            }
            entries.add(Entry(pkg, ai.name, cached.label, pkg in tv, firstInstall, lastUpdate, isGame, info))
        }
        labelCache.keys.retainAll(unique.keys)
        return Snapshot(seq, localeTag, entries, tv, leanbackRaw)
    }
}
