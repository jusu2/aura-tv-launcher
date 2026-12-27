package com.gathin.tvhome.home

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.tv.TvInputManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import com.gathin.tvhome.Config
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.OpenOnStart
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.library.AppCatalog
import com.gathin.tvhome.platform.AppLaunchRouter
import com.gathin.tvhome.platform.NetworkStatus
import com.gathin.tvhome.settings.SettingsDiff

/**
 * Owns Home screen system monitors & live configuration bridges:
 * package/time broadcasts, ConnectivityManager/VPN callbacks, TvInputManager callbacks,
 * 1-minute ambient tick, Open-on-Start boot trigger, and zero-stall live settings preview.
 */
internal class HomeSystemMonitors(
    private val activity: Activity,
    private val handler: Handler,
    private val ui: HomeStateMachine,
    private val host: Host
) {
    internal interface Host {
        fun cfg(): Config
        fun settingsRevision(): Long
        fun isUiAlive(): Boolean
        fun onPackagesChanged()
        fun onTimeChanged()
        fun onInputsChanged()
        fun onMinuteTick()
        fun onOverlayStateChanged(open: Boolean)
        fun onRotateWallpaperRequested()
        fun onNetworkStatus(status: NetworkStatus)
        fun hasWifiNoInternetTint(): Boolean
        fun applyLivePrefsPreview(dockOpacity: Int?, cardRadiusDp: Int?, iconStyle: Int?)
        fun applyHotReload(nextCfg: Config, diff: SettingsDiff, newRevision: Long)
        fun applyVisualDelta(nextCfg: Config, dock: Boolean, radius: Boolean, wallpaper: Boolean)
        fun recreateActivity()
        fun openExternal(intent: Intent)
        fun liveTvIntent(): Intent?
    }

    private val networkLoader = LatestTaskExecutor.on(AppExecutors.io())
    private val refreshNetwork = Runnable { updateWifiLabel() }
    private val timeFilter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
    private var timeRegistered = false

    private val liveSettingsListener = object : SettingsLiveBridge.Listener {
        override fun onLiveSettingsChanged() = this@HomeSystemMonitors.onLiveSettingsChanged()
        override fun onOverlayStateChanged(open: Boolean) {
            handler.post { if (host.isUiAlive()) host.onOverlayStateChanged(open) }
        }
        override fun onRotateWallpaperRequested() {
            handler.post { if (host.isUiAlive()) host.onRotateWallpaperRequested() }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var lastValidated = false
        override fun onAvailable(network: Network) = queueNetworkRefresh()
        override fun onLost(network: Network) = queueNetworkRefresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated != lastValidated) {
                lastValidated = validated
                if (host.hasWifiNoInternetTint()) queueNetworkRefresh()
            }
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = queueNetworkRefresh()
        override fun onLost(network: Network) = queueNetworkRefresh()
    }

    private val inputCallback = object : TvInputManager.TvInputCallback() {
        override fun onInputAdded(inputId: String) = host.onInputsChanged()
        override fun onInputRemoved(inputId: String) = host.onInputsChanged()
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            AppCatalog.invalidate()
            host.onPackagesChanged()
        }
    }

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = host.onTimeChanged()
    }

    private val minuteTick = object : Runnable {
        override fun run() {
            host.onMinuteTick()
            handler.postDelayed(this, MINUTE_MS)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerLocalReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
    }

    fun registerOnCreate() {
        registerLocalReceiver(packageReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
        })
        (activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager)?.registerCallback(inputCallback, handler)
        activity.getSystemService(ConnectivityManager::class.java)?.let { cm ->
            cm.registerDefaultNetworkCallback(networkCallback)
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                vpnCallback
            )
        }
        SettingsLiveBridge.register(liveSettingsListener)
    }

    fun onStart() {
        if (!timeRegistered) {
            registerLocalReceiver(timeReceiver, timeFilter)
            timeRegistered = true
        }
    }

    fun startMinuteTicker() {
        handler.removeCallbacks(minuteTick)
        handler.postDelayed(minuteTick, MINUTE_MS)
    }

    fun onPause() {
        handler.removeCallbacks(refreshNetwork)
        handler.removeCallbacks(minuteTick)
        networkLoader.cancelPending()
    }

    fun onStop() {
        if (timeRegistered) {
            runCatching { activity.unregisterReceiver(timeReceiver) }
            timeRegistered = false
        }
    }

    fun destroy() {
        SettingsLiveBridge.unregister(liveSettingsListener)
        handler.removeCallbacks(refreshNetwork)
        handler.removeCallbacks(minuteTick)
        runCatching { activity.unregisterReceiver(packageReceiver) }
        if (timeRegistered) {
            runCatching { activity.unregisterReceiver(timeReceiver) }
            timeRegistered = false
        }
        networkLoader.shutdownNow()
        runCatching { (activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager)?.unregisterCallback(inputCallback) }
        activity.getSystemService(ConnectivityManager::class.java)?.let { cm ->
            runCatching { cm.unregisterNetworkCallback(networkCallback); cm.unregisterNetworkCallback(vpnCallback) }
        }
    }

    private fun queueNetworkRefresh() {
        handler.removeCallbacks(refreshNetwork)
        handler.postDelayed(refreshNetwork, 80)
    }

    fun updateWifiLabel() {
        if (!ui.canApplyLiveUi() || activity.isDestroyed) return
        val req = ++ui.networkRequest; val app = activity.applicationContext
        networkLoader.executeLatest {
            val status = NetworkStatus.read(app)
            handler.post { if (ui.canApplyLiveUi() && !activity.isDestroyed && req == ui.networkRequest) host.onNetworkStatus(status) }
        }
    }

    fun refreshPillsAfterNextDraw(root: View) {
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                handler.post { if (!activity.isDestroyed) { updateWifiLabel(); host.onInputsChanged() } }
                return true
            }
        })
        root.invalidate()
    }

    /** Reconciles external SD-card config/wallpapers off the Main Thread after lock-free cold start. */
    fun reconcileExternalConfigAsync() {
        Config.preloadAsync(activity) { externalCfg ->
            handler.post {
                if (!host.isUiAlive()) return@post
                val currentRev = host.settingsRevision()
                val diff = SettingsDiff.compare(host.cfg(), externalCfg)
                when (diff.action) {
                    SettingsDiff.Action.NONE -> Unit
                    SettingsDiff.Action.HOT_RELOAD -> host.applyHotReload(externalCfg, diff, currentRev)
                    SettingsDiff.Action.RECREATE -> host.recreateActivity()
                }
            }
        }
    }

    private fun onLiveSettingsChanged() {
        if (!host.isUiAlive()) return
        if (Looper.myLooper() != Looper.getMainLooper()) { handler.post(::onLiveSettingsChanged); return }
        val cfg = host.cfg()
        // Fast 0-disk-I/O live visual preview from RAM-cached SharedPreferences (eliminates 30-50ms slider stalls).
        val prefs = activity.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
        val dockOp = if (prefs.contains(Config.DOCK_OPACITY_KEY)) prefs.getInt(Config.DOCK_OPACITY_KEY, cfg.dockOpacity) else null
        val radiusDp = if (prefs.contains(Config.KEY_CARD_RADIUS)) Config.cardCornerRadiusDp(prefs.getInt(Config.KEY_CARD_RADIUS, cfg.cardCornerRadius)) else null
        val iconStyle = if (prefs.contains(Config.KEY_ICON_STYLE)) prefs.getInt(Config.KEY_ICON_STYLE, cfg.iconStyle) else null
        host.applyLivePrefsPreview(dockOp, radiusDp, iconStyle)

        val seq = ++ui.liveSettingsSeq
        val app = activity.applicationContext
        AppExecutors.io().execute {
            val currentRev = prefs.getLong(Config.SETTINGS_REVISION_KEY, 0)
            val nextCfg = Config.load(app)
            handler.post {
                if (!host.isUiAlive() || seq != ui.liveSettingsSeq) return@post
                val diff = SettingsDiff.compare(host.cfg(), nextCfg)
                if (diff.action == SettingsDiff.Action.HOT_RELOAD) host.applyHotReload(nextCfg, diff, currentRev)
                else if (diff.action == SettingsDiff.Action.RECREATE) host.applyVisualDelta(nextCfg, true, true, true)
            }
        }
    }

    fun openLiveTvAfterBoot(): Boolean {
        val cfg = host.cfg()
        val app = if (cfg.openOnStartChoice) {
            activity.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE).getString(OpenOnStart.KEY, "").orEmpty()
        } else ""
        if (!cfg.bootToLiveTv && app.isEmpty()) return false
        val boot = OpenOnStart.boot(activity)
        val prefs = activity.getSharedPreferences(OpenOnStart.BOOT_PREFS, Context.MODE_PRIVATE)
        val target = if (cfg.bootToLiveTv) cfg.liveTvPackage else app
        if (!OpenOnStart.due(boot, prefs.getInt(OpenOnStart.BOOT_KEY, -1), target, activity.packageName)) return false
        prefs.edit().putInt(OpenOnStart.BOOT_KEY, boot).apply()
        if (cfg.bootToLiveTv) {
            val launch = host.liveTvIntent() ?: return false
            host.openExternal(launch)
            return true
        }
        return AppLaunchRouter.openPackage(
            context = activity,
            pkg = app,
            launchActions = cfg.launchActions,
            animations = cfg.animations,
            reducedMotion = cfg.reducedMotion,
            recordLastOpened = true,
            enforcePinLock = false
        )
    }

    companion object {
        const val MINUTE_MS = 60_000L
    }
}
