package com.gathin.tvhome.settings

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Outline
import android.os.Build
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.core.DesktopBridge
import com.gathin.tvhome.core.postIfAlive
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import com.gathin.tvhome.transfer.LanTransferDialog
import com.gathin.tvhome.wallpaper.PluginWallpaperManager
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.UniversalWallpaperFeedEngine
import com.gathin.tvhome.wallpaper.WallpaperRotation
import com.gathin.tvhome.wallpaper.WallpaperState
import java.io.File

/**
 * Owns the Wallpaper settings drawer subpage: live backdrop preview, source picker (Bing/Plugins/Local/Feed),
 * rotation interval picker, local video manager hookup, and LAN Quick Transfer entry.
 */
internal class WallpaperSettingsPage(private val host: SettingsPageHost) {

    private var bound = false
    private var wallpaperPreviewImage: ImageView? = null
    private lateinit var wallpaperPreviewTitle: TextView
    private lateinit var wallpaperSourceValue: TextView
    private lateinit var wallpaperIntervalValue: TextView
    private lateinit var wallpaperControlsRow: View
    private lateinit var wallpaperNextAction: View
    private var localVideoController: LocalVideoSettingsController? = null
    private var lastHandledFailureId = 0
    private var wallpaperPickGeneration = 0
    private var providerDiscoveryGeneration = 0

    fun bind(page: View): View {
        bound = true
        page.findViewById<View>(R.id.backWallpaper).setOnClickListener { host.navigateBack() }

        val previewRadius = 14f * host.activity.resources.displayMetrics.density
        page.findViewById<View>(R.id.wallpaperPreviewCard).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, previewRadius)
                }
            }
            clipToOutline = true
        }

        wallpaperPreviewImage = page.findViewById(R.id.wallpaperPreviewImage)
        wallpaperPreviewTitle = page.findViewById(R.id.wallpaperPreviewTitle)
        wallpaperSourceValue = page.findViewById(R.id.wallpaperSourceValue)
        wallpaperIntervalValue = page.findViewById(R.id.wallpaperIntervalValue)
        wallpaperControlsRow = page.findViewById(R.id.wallpaperControlsRow)
        wallpaperNextAction = page.findViewById(R.id.wallpaperNextAction)

        val wallpaperChoice = page.findViewById<View>(R.id.wallpaperChoice)
        wallpaperChoice.setOnClickListener { showWallpaperPicker() }
        page.findViewById<View>(R.id.wallpaperIntervalChoice).setOnClickListener { showIntervalPicker() }
        wallpaperNextAction.setOnClickListener { btn ->
            MotionFeedback.play(btn, SoundEffectConstants.CLICK)
            if (host.animations && !host.reducedMotion) {
                btn.animate().cancel()
                btn.scaleX = 0.96f; btn.scaleY = 0.96f
                btn.animate().scaleX(1f).scaleY(1f).setDuration(Motion.PRESS_RELEASE_MS.toLong()).setInterpolator(Motion.DECEL_SOFT).start()
            }
            if (!DesktopBridge.requestRotateWallpaper(userInitiated = true)) {
                UniversalWallpaperEngine.broadcastRotateNext(host.activity)
                host.toast(R.string.wallpaper_applied)
            }
        }

        localVideoController = LocalVideoSettingsController(
            host.activity, host.choices, page.findViewById(R.id.localVideoSummary)
        ) { fileName ->
            WallpaperRotation.invalidateCache()
            activateLocalSourceNow(fileName)
        }
        page.findViewById<View>(R.id.localVideoChoice).setOnClickListener { localVideoController?.openManager() }
        page.findViewById<View>(R.id.lanTransferChoice).setOnClickListener {
            LanTransferDialog.show(
                activity = host.activity,
                onWallpaperReceived = { file ->
                    WallpaperRotation.invalidateCache()
                    activateLocalSourceNow(file.name)
                },
                onConfigReceived = {
                    Config.invalidateCache()
                    host.notifyChanged(true)
                    host.refreshAll(true)
                }
            )
        }

        refresh()
        refreshPreview()
        return wallpaperChoice
    }

    fun summaryText(): String =
        resolveSourceLabel(UniversalWallpaperEngine.readSource(host.choices, host.initialConfig))

    fun refresh() {
        if (!bound) return
        val source = UniversalWallpaperEngine.readSource(host.choices, host.initialConfig)
        val vis = if (source == UniversalWallpaperEngine.SOURCE_NONE) View.GONE else View.VISIBLE
        wallpaperControlsRow.visibility = vis
        wallpaperNextAction.visibility = vis

        val sourceLabel = resolveSourceLabel(source)
        wallpaperSourceValue.text = sourceLabel
        renderPreviewTitle(DesktopBridge.currentWallpaperState(), sourceLabel)

        val intervalMin = UniversalWallpaperEngine.readRotationIntervalMinutes(host.choices, host.initialConfig)
        wallpaperIntervalValue.text = when {
            intervalMin == 0 -> host.activity.getString(R.string.interval_on_completion)
            intervalMin >= 60 -> host.activity.getString(R.string.interval_hours_fmt, intervalMin / 60)
            else -> host.activity.getString(R.string.interval_minutes_fmt, intervalMin)
        }
        localVideoController?.refreshSummary()
    }

    fun refreshPreview() {
        if (!bound) return
        val image = wallpaperPreviewImage ?: return
        val backdrop = GlassSurface.currentBackdrop()
        if (backdrop != null && !backdrop.isRecycled) image.setImageBitmap(backdrop)
        else image.setImageDrawable(null)
        val source = UniversalWallpaperEngine.readSource(host.choices, host.initialConfig)
        renderPreviewTitle(DesktopBridge.currentWallpaperState(), resolveSourceLabel(source))
    }

    fun onWallpaperStateChanged(state: WallpaperState) {
        if (!bound) return
        val source = UniversalWallpaperEngine.readSource(host.choices, host.initialConfig)
        renderPreviewTitle(state, resolveSourceLabel(source))
        if (state is WallpaperState.Ready || state is WallpaperState.Idle || state is WallpaperState.Failed) {
            refreshPreview()
        }
        if (state is WallpaperState.Failed && state.userInitiated && state.requestId != lastHandledFailureId) {
            lastHandledFailureId = state.requestId
            val msgRes = if (state.reason == WallpaperState.Failed.Reason.TIMEOUT) {
                R.string.wallpaper_switch_timeout
            } else {
                R.string.wallpaper_switch_unavailable
            }
            host.toast(msgRes)
        }
    }

    private fun renderPreviewTitle(state: WallpaperState, sourceLabel: String) {
        wallpaperPreviewTitle.text = when (state) {
            is WallpaperState.Switching -> host.activity.getString(R.string.wallpaper_switching_live)
            is WallpaperState.Ready -> state.title?.takeIf { it.isNotBlank() } ?: sourceLabel
            WallpaperState.Idle, is WallpaperState.Failed -> sourceLabel
        }
    }

    fun clearPreview() {
        wallpaperPreviewImage?.setImageDrawable(null)
    }

    fun invalidatePendingPicks() {
        wallpaperPickGeneration++
    }

    fun close() {
        clearPreview()
        providerDiscoveryGeneration++
        localVideoController?.close()
    }

    private fun resolveSourceLabel(source: String): String = when (source) {
        UniversalWallpaperEngine.SOURCE_CAROUSEL -> host.activity.getString(R.string.wallpaper_carousel)
        UniversalWallpaperEngine.SOURCE_BING_4K -> host.activity.getString(R.string.wallpaper_bing_daily_full)
        UniversalWallpaperEngine.SOURCE_LOCAL -> host.activity.getString(R.string.wallpaper_local_folder)
        UniversalWallpaperEngine.SOURCE_CUSTOM_URL -> host.activity.getString(R.string.wallpaper_custom_url)
        UniversalWallpaperEngine.SOURCE_PLUGIN -> {
            val comp = host.choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
                .takeIf { it.isNotEmpty() }?.let(ComponentName::unflattenFromString)
            if (comp != null) {
                val pm = host.activity.packageManager
                val label = runCatching { pm.getServiceInfo(comp, 0).loadLabel(pm).toString() }
                    .getOrDefault(comp.packageName)
                host.activity.getString(R.string.wallpaper_plugin_label_fmt, label)
            } else host.activity.getString(R.string.wallpaper_plugin_default_label)
        }
        else -> host.activity.getString(R.string.wallpaper_none)
    }

    private fun showWallpaperPicker() {
        val request = ++providerDiscoveryGeneration
        val app = host.activity.applicationContext
        host.ioLane.executeLatest {
            val plugins = PluginWallpaperManager.discoverProviders(app)
            host.activity.postIfAlive {
                if (host.activity.hasWindowFocus() && request == providerDiscoveryGeneration) {
                    showWallpaperPicker(plugins)
                }
            }
        }
    }

    private fun showWallpaperPicker(plugins: List<PluginWallpaperManager.ProviderInfo>) {
        val labels = ArrayList<String>()
        val keys = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(key: String, label: String, action: () -> Unit) { keys.add(key); labels.add(label); actions.add(action) }

        add(UniversalWallpaperEngine.SOURCE_NONE, host.activity.getString(R.string.wallpaper_none)) {
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_NONE, choiceValue = "none")
        }
        add(UniversalWallpaperEngine.SOURCE_CAROUSEL, host.activity.getString(R.string.wallpaper_carousel)) {
            requestWallpaperPermissions()
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_CAROUSEL, broadcast = false)
        }
        add(UniversalWallpaperEngine.SOURCE_BING_4K, host.activity.getString(R.string.wallpaper_bing_daily_full)) {
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_BING_4K)
        }
        for (p in plugins) {
            val flat = p.toComponentName().flattenToString()
            add("plugin:$flat", host.activity.getString(R.string.wallpaper_plugin_label_fmt, p.label)) {
                host.choices.edit().putString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, flat).apply()
                selectWallpaperSource(UniversalWallpaperEngine.SOURCE_PLUGIN)
            }
        }
        add(UniversalWallpaperEngine.SOURCE_LOCAL, host.activity.getString(R.string.wallpaper_local_folder)) {
            requestWallpaperPermissions()
            selectWallpaperSource(UniversalWallpaperEngine.SOURCE_LOCAL)
        }
        add(UniversalWallpaperEngine.SOURCE_CUSTOM_URL, host.activity.getString(R.string.wallpaper_custom_url), ::showCustomUrlDialog)

        val currentSource = UniversalWallpaperEngine.readSource(host.choices, host.initialConfig)
        val currentComp = host.choices.getString(UniversalWallpaperEngine.KEY_PLUGIN_COMPONENT, "").orEmpty()
        val checked = keys.indexOfFirst { k ->
            k == currentSource || (currentSource == UniversalWallpaperEngine.SOURCE_PLUGIN && k == "plugin:$currentComp")
        }.coerceAtLeast(0)

        host.showSingleChoice(R.string.wallpaper_source_label, labels.toTypedArray(), checked) { which ->
            actions.getOrNull(which)?.invoke()
        }
    }

    private fun selectWallpaperSource(source: String, choiceValue: String? = null, broadcast: Boolean = true) {
        val prevSource = UniversalWallpaperEngine.readSource(host.choices, host.initialConfig)
        wallpaperPickGeneration++
        UniversalWallpaperEngine.writeSource(host.choices, source)
        host.choices.edit().apply {
            if (choiceValue != null) putString(Config.WALLPAPER_CHOICE_KEY, choiceValue) else remove(Config.WALLPAPER_CHOICE_KEY)
        }.apply()
        // When source changed, notifyChanged(true) triggers reloadConfig(forceRotate = true) once (no double rotation!).
        // Only trigger an explicit rotation when re-picking within the same source (e.g. pinning a specific local file).
        host.notifyChanged(true)
        if (broadcast && prevSource == source) {
            if (!DesktopBridge.requestRotateWallpaper(userInitiated = true)) {
                UniversalWallpaperEngine.broadcastRotateNext(host.activity)
            }
        }
        host.refreshAll(true)
    }

    private fun activateLocalSourceNow(pinnedFileName: String? = null) {
        selectWallpaperSource(UniversalWallpaperEngine.SOURCE_LOCAL, choiceValue = pinnedFileName)
        host.toast(R.string.wallpaper_applied)
    }

    private fun requestWallpaperPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter { host.activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) host.activity.requestPermissions(missing.toTypedArray(), 104)
    }

    private fun showIntervalPicker() {
        val minutes = intArrayOf(5, 15, 30, 60, 1440, 0)
        val labels = arrayOf(
            host.activity.getString(R.string.interval_5_min), host.activity.getString(R.string.interval_15_min),
            host.activity.getString(R.string.interval_30_min), host.activity.getString(R.string.interval_1_hour),
            host.activity.getString(R.string.interval_24_hour), host.activity.getString(R.string.interval_on_completion)
        )
        val current = UniversalWallpaperEngine.readRotationIntervalMinutes(host.choices, host.initialConfig)
        val checked = minutes.indexOf(current).let { if (it >= 0) it else 2 }
        host.showSingleChoice(R.string.wallpaper_rotation_label, labels, checked) { which ->
            minutes.getOrNull(which)?.let {
                UniversalWallpaperEngine.writeRotationIntervalMinutes(host.choices, it)
                host.notifyChanged(true); host.refreshAll(true)
            }
        }
    }

    private fun showCustomUrlDialog() {
        val input = EditText(host.activity).apply {
            setSingleLine(true)
            setHint(R.string.wallpaper_custom_url_hint)
            setText(host.choices.getString(Config.KEY_CUSTOM_WALLPAPER_FEED_URL, ""))
        }
        GlassDialogBuilder(host.activity)
            .setTitle(R.string.wallpaper_custom_url)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) fetchAndApplyFeed(url)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun fetchAndApplyFeed(url: String) {
        val request = ++wallpaperPickGeneration
        host.toast(R.string.fetching_wallpaper)
        fun applyCustom(toastMsg: String) = host.activity.postIfAlive {
            if (request != wallpaperPickGeneration) return@postIfAlive
            host.choices.edit()
                .putString(UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE, UniversalWallpaperEngine.SOURCE_CUSTOM_URL)
                .putString(Config.KEY_CUSTOM_WALLPAPER_FEED_URL, url)
                .remove(Config.WALLPAPER_CHOICE_KEY).apply()
            host.notifyChanged(true); host.toast(toastMsg); host.refreshAll(true)
        }
        UniversalWallpaperFeedEngine.fetch(host.activity, url, object : UniversalWallpaperFeedEngine.FetchCallback {
            override fun onSuccess(downloadedFile: File, title: String) =
                applyCustom(host.activity.getString(R.string.wallpaper_applied))
            override fun onStreamUrlAvailable(streamUrl: String, title: String, isVideo: Boolean) = applyCustom(title)
            override fun onError(e: Exception) = host.activity.postIfAlive {
                if (request == wallpaperPickGeneration) host.toast(R.string.fetching_failed)
            }
        })
    }
}
