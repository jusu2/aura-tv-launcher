package com.gathin.tvhome.core

import com.gathin.tvhome.wallpaper.WallpaperState
import java.lang.ref.WeakReference

/**
 * Single leak-free in-process communication bridge between MainActivity and floating overlays
 * (Settings drawer, App Library, modal dialogs).
 *
 * Unifies three explicit channels that were previously fragmented across `SettingsLiveBridge`,
 * `GlassSurface.backdropObserver`, and internal broadcasts:
 * 1. Ref-counted overlay depth (`acquireOverlay` / `releaseOverlay` / `isOverlayOpen`)
 * 2. Live settings revision & wallpaper rotation dispatch (`notifySettingsChanged` / `requestRotateWallpaper`)
 * 3. Explicit wallpaper session state & backdrop update notifications (`WallpaperObserver`)
 */
internal object DesktopBridge {

    fun interface Host {
        fun onLiveSettingsChanged()
        fun onOverlayStateChanged(open: Boolean) = Unit
        fun onRotateWallpaperRequested(userInitiated: Boolean) = Unit
    }

    interface WallpaperObserver {
        fun onWallpaperStateChanged(state: WallpaperState)
        fun onBackdropUpdated() = Unit
    }

    private var activeHost = WeakReference<Host>(null)
    private var overlayDepthCount = 0
    @Volatile
    private var wallpaperState: WallpaperState = WallpaperState.Idle
    private val wallpaperObservers = ArrayList<WeakReference<WallpaperObserver>>(2)

    @Synchronized
    fun registerHost(host: Host?) {
        activeHost = WeakReference(host)
    }

    @Synchronized
    fun unregisterHost(host: Host?) {
        if (host == null || activeHost.get() === host) activeHost.clear()
    }

    /** Ref-counted overlay depth so nested dialogs never prematurely un-push the desktop stage. */
    fun acquireOverlay() {
        val becameOpen: Boolean
        val host: Host?
        synchronized(this) {
            becameOpen = overlayDepthCount == 0
            overlayDepthCount++
            host = activeHost.get()
        }
        if (becameOpen) host?.onOverlayStateChanged(true)
    }

    fun releaseOverlay() {
        val becameClosed: Boolean
        val host: Host?
        synchronized(this) {
            if (overlayDepthCount <= 0) return
            overlayDepthCount--
            becameClosed = overlayDepthCount == 0
            host = activeHost.get()
        }
        if (becameClosed) host?.onOverlayStateChanged(false)
    }

    @Synchronized
    fun isOverlayOpen(): Boolean = overlayDepthCount > 0

    fun notifySettingsChanged() {
        val host = synchronized(this) { activeHost.get() }
        host?.onLiveSettingsChanged()
    }

    /** Zero-latency in-process wallpaper advance routed directly to MainActivity's WallpaperPlayer. */
    fun requestRotateWallpaper(userInitiated: Boolean = true): Boolean {
        val host = synchronized(this) { activeHost.get() } ?: return false
        host.onRotateWallpaperRequested(userInitiated)
        return true
    }

    fun currentWallpaperState(): WallpaperState = wallpaperState

    fun publishWallpaperState(state: WallpaperState) {
        wallpaperState = state
        for (observer in snapshotObservers()) observer.onWallpaperStateChanged(state)
    }

    fun notifyBackdropChanged() {
        for (observer in snapshotObservers()) observer.onBackdropUpdated()
    }

    @Synchronized
    fun addWallpaperObserver(observer: WallpaperObserver) {
        var present = false
        val it = wallpaperObservers.iterator()
        while (it.hasNext()) {
            val cur = it.next().get()
            if (cur == null) it.remove()
            else if (cur === observer) present = true
        }
        if (!present) wallpaperObservers.add(WeakReference(observer))
    }

    @Synchronized
    fun removeWallpaperObserver(observer: WallpaperObserver) {
        val it = wallpaperObservers.iterator()
        while (it.hasNext()) {
            val cur = it.next().get()
            if (cur == null || cur === observer) it.remove()
        }
    }

    @Synchronized
    private fun snapshotObservers(): List<WallpaperObserver> {
        if (wallpaperObservers.isEmpty()) return emptyList()
        val out = ArrayList<WallpaperObserver>(wallpaperObservers.size)
        val it = wallpaperObservers.iterator()
        while (it.hasNext()) {
            val cur = it.next().get()
            if (cur == null) it.remove() else out.add(cur)
        }
        return out
    }

    @Synchronized
    internal fun resetForTests() {
        activeHost.clear()
        overlayDepthCount = 0
        wallpaperState = WallpaperState.Idle
        wallpaperObservers.clear()
    }
}
