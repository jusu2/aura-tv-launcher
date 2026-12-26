package com.gathin.tvhome.settings

import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.LauncherSettingsActivity
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.MemoryCleaner
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.library.AppPinLock
import com.gathin.tvhome.transfer.LanTransferDialog
import java.io.File
import java.util.Locale

/**
 * Floating right-side liquid-glass Settings drawer (Scheme A).
 * Keeps the left 60% of the TV desktop visible for zero-recreate real-time preview of Dock glass,
 * tile corner radius, and wallpaper changes, with lazy ViewStub subpages and inline D-pad steppers.
 */
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.wallpaper.LocalVideoWallpaperManager
import com.gathin.tvhome.wallpaper.PluginWallpaperManager
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine


/**
 * Owns the local dynamic video wallpaper manager UI flows inside LauncherSettingsActivity,
 * keeping all disk inspection, cache checks, and deletions off the main thread.
 */
internal class LocalVideoSettingsController(
    private val activity: Activity,
    private val choices: SharedPreferences,
    private val summaryView: TextView?,
    private val activateLocalSourceNow: (String?) -> Unit
) {
    private val ioLane = LatestTaskExecutor.on(AppExecutors.io())
    private var downloadActive = false
    private var downloadStatus: String? = null

    fun refreshSummary() {
        val view = summaryView ?: return
        if (downloadActive && downloadStatus != null) { view.text = downloadStatus; return }
        val app = activity.applicationContext
        ioLane.executeLatest {
            val stats = LocalVideoWallpaperManager.inspect(app)
            activity.postIfAlive {
                if (downloadActive) return@postIfAlive
                val freeGb = stats.usableSpaceBytes / (1024.0 * 1024.0 * 1024.0)
                view.text = if (stats.managedCount == 0) {
                    activity.getString(R.string.local_video_row_empty, freeGb)
                } else {
                    activity.getString(R.string.local_video_row_state, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0), freeGb)
                }
            }
        }
    }

    fun openManager() {
        if (downloadActive) {
            Toast.makeText(activity, R.string.local_video_busy, Toast.LENGTH_SHORT).show(); return
        }
        val app = activity.applicationContext
        ioLane.executeLatest {
            val stats = LocalVideoWallpaperManager.inspect(app)
            val plugins = PluginWallpaperManager.discoverProviders(app)
            activity.postIfAlive { if (activity.hasWindowFocus()) showMenu(stats, plugins) }
        }
    }

    fun close() = ioLane.shutdownNow()

    private fun showMenu(stats: LocalVideoWallpaperManager.StorageStats, plugins: List<PluginWallpaperManager.ProviderInfo>) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: String, action: () -> Unit) { labels.add(label); actions.add(action) }

        add(activity.getString(R.string.local_video_starter_pack), ::startStarterPackDownload)
        add(activity.getString(R.string.local_video_browse_presets), ::openPresetPickerAsync)
        if (plugins.isNotEmpty()) {
            val preferred = choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
                .takeIf { it.isNotEmpty() }?.let(ComponentName::unflattenFromString) ?: plugins[0].toComponentName()
            add(activity.getString(R.string.local_video_cache_plugin)) { startPluginVideoCache(preferred) }
        }
        if (stats.managedCount > 0) {
            add(activity.getString(R.string.local_video_use_now)) { activateLocalSourceNow(null) }
            add(activity.getString(R.string.local_video_manage_cached, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0))) {
                openCachedVideosAsync(stats)
            }
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.local_video_manager_title)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openPresetPickerAsync() {
        val app = activity.applicationContext
        val presets = LocalVideoWallpaperManager.PRESETS
        ioLane.executeLatest {
            val cached = BooleanArray(presets.size) { LocalVideoWallpaperManager.isCached(app, presets[it].url) }
            activity.postIfAlive {
                val labels = Array(presets.size) { i ->
                    val p = presets[i]
                    activity.getString(
                        if (cached[i]) R.string.local_video_preset_cached else R.string.local_video_preset_remote,
                        activity.getString(p.titleRes), p.approxMb
                    )
                }
                GlassDialogBuilder(activity)
                    .setTitle(R.string.local_video_browse_presets)
                    .setItems(labels) { _, which ->
                        val picked = presets.getOrNull(which) ?: return@setItems
                        if (cached[which]) activateLocalSourceNow(LocalVideoWallpaperManager.cachedFileName(picked.url))
                        else startSingleVideoDownload(picked.url, activity.getString(picked.titleRes))
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun openCachedVideosAsync(stats: LocalVideoWallpaperManager.StorageStats) {
        val app = activity.applicationContext
        val files = stats.managedFiles
        ioLane.executeLatest {
            val titles = files.map { LocalVideoWallpaperManager.titleFor(app, it) }
            val labels = files.mapIndexed { i, f ->
                app.getString(R.string.local_video_cached_item, titles[i], f.length() / (1024.0 * 1024.0))
            } + app.getString(R.string.local_video_clear_all)
            activity.postIfAlive {
                GlassDialogBuilder(activity)
                    .setTitle(activity.getString(R.string.local_video_manage_cached, stats.managedCount, stats.managedBytes / (1024.0 * 1024.0)))
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which == files.size) {
                            AppExecutors.io().execute {
                                val cleared = LocalVideoWallpaperManager.clearManagedCache(app)
                                activity.postIfAlive {
                                    Toast.makeText(activity, activity.getString(R.string.local_video_cleared, cleared), Toast.LENGTH_SHORT).show()
                                    refreshSummary()
                                }
                            }
                        } else if (which in files.indices) {
                            val target = files[which]; val title = titles[which]
                            AppExecutors.io().execute {
                                if (LocalVideoWallpaperManager.deleteManagedVideo(app, target)) {
                                    activity.postIfAlive {
                                        Toast.makeText(activity, activity.getString(R.string.local_video_deleted, title), Toast.LENGTH_SHORT).show()
                                        refreshSummary()
                                    }
                                }
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun startStarterPackDownload() {
        val pack = LocalVideoWallpaperManager.PRESETS.subList(0, 3)
        val titles = pack.map { activity.getString(it.titleRes) }
        beginDownload(activity.getString(R.string.local_video_row_pack_progress, 1, pack.size, titles[0], 0), titles[0])
        LocalVideoWallpaperManager.downloadStarterPack(activity, pack, titles, object : LocalVideoWallpaperManager.PackCallback {
            override fun onProgress(index: Int, total: Int, title: String, percent: Int) {
                if (activity.isFinishing || activity.isDestroyed) return
                downloadStatus = activity.getString(R.string.local_video_row_pack_progress, index, total, title, percent)
                summaryView?.text = downloadStatus
            }
            override fun onComplete(downloadedCount: Int, skippedCount: Int, errorMessage: String?) {
                downloadActive = false; downloadStatus = null
                if (activity.isFinishing || activity.isDestroyed) return
                when {
                    downloadedCount > 0 || skippedCount > 0 ->
                        Toast.makeText(activity, activity.getString(R.string.local_video_pack_done, downloadedCount, skippedCount), Toast.LENGTH_LONG).show()
                    errorMessage != null -> Toast.makeText(activity, errorMessage, Toast.LENGTH_LONG).show()
                }
                refreshSummary()
            }
        })
    }

    private fun startSingleVideoDownload(url: String, title: String) {
        beginDownload(activity.getString(R.string.local_video_row_progress, title, 0), title)
        LocalVideoWallpaperManager.downloadVideo(activity, url, title, createCallback())
    }

    private fun startPluginVideoCache(component: ComponentName) {
        val label = activity.getString(R.string.wallpaper_aerial_views)
        beginDownload(activity.getString(R.string.local_video_row_progress, label, 0), label)
        LocalVideoWallpaperManager.cacheFromPlugin(activity, component, createCallback())
    }

    private fun beginDownload(initialStatus: String, toastLabel: String) {
        downloadActive = true; downloadStatus = initialStatus
        refreshSummary()
        Toast.makeText(activity, activity.getString(R.string.local_video_download_started, toastLabel), Toast.LENGTH_SHORT).show()
    }

    private fun createCallback() = object : LocalVideoWallpaperManager.DownloadCallback {
        override fun onProgress(itemTitle: String, percent: Int) {
            if (activity.isFinishing || activity.isDestroyed) return
            downloadStatus = activity.getString(R.string.local_video_row_progress, itemTitle, percent)
            summaryView?.text = downloadStatus
        }
        override fun onSuccess(file: File, itemTitle: String) {
            finishDownload(activity.getString(R.string.local_video_download_done, itemTitle), Toast.LENGTH_SHORT)
            if (!activity.isFinishing && !activity.isDestroyed) activateLocalSourceNow(file.name)
        }
        override fun onError(message: String) = finishDownload(message, Toast.LENGTH_LONG)
    }

    private fun finishDownload(message: String, length: Int) {
        downloadActive = false; downloadStatus = null
        if (activity.isFinishing || activity.isDestroyed) return
        Toast.makeText(activity, message, length).show()
        refreshSummary()
    }
}
