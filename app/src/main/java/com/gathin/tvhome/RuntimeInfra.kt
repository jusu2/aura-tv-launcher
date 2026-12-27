@file:JvmName("RuntimeInfra")

package com.gathin.tvhome

import com.gathin.tvhome.icons.AppCustomizationManager
import android.app.Application
import android.content.Context
import android.os.UserManager
import android.util.Log
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.SafeModeGuard
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** Process entrypoint that arms SafeModeGuard and prewarms Config + app customizations off the main thread. */
class AuraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SafeModeGuard.installCrashHandler(this)
        if (getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        if (SafeModeGuard.isActive(this)) return
        Config.preloadAsync(this)
        AppCustomizationManager.preloadAsync(this)
    }
}

/** Compile-time stripped debug logger keeping production warnings and errors observable. */
object AuraLog {
    private const val DEBUG = false
    fun init(context: Context?) = Unit
    fun d(tag: String, msg: String) { if (DEBUG) Log.d(tag, msg) }
    fun w(tag: String, msg: String) { Log.w(tag, msg) }
    fun w(tag: String, msg: String, t: Throwable?) { Log.w(tag, msg, t) }
    fun e(tag: String, msg: String, t: Throwable?) { Log.e(tag, msg, t) }
}

/** Serial latest-wins task lane backed by a shared Executor (zero per-component OS threads). */
internal class LatestTaskExecutor private constructor(private val delegate: Executor) : Executor {
    private val queue = ArrayDeque<Runnable>(2)
    private var running = false
    private var shutdown = false

    constructor(@Suppress("UNUSED_PARAMETER") ignoredName: String) : this(AppExecutors.io())

    @Synchronized override fun execute(task: Runnable?) {
        if (shutdown || task == null) return
        queue.addLast(task)
        scheduleNextLocked()
    }

    @Synchronized fun executeLatest(task: Runnable?) {
        if (shutdown || task == null) return
        queue.clear()
        queue.addLast(task)
        scheduleNextLocked()
    }

    @Synchronized fun cancelPending() = queue.clear()
    @Synchronized fun shutdownNow() { shutdown = true; queue.clear() }

    private fun scheduleNextLocked() {
        if (running || queue.isEmpty() || shutdown) return
        val next = queue.pollFirst() ?: return
        running = true
        delegate.execute {
            try { next.run() } finally { onTaskFinished() }
        }
    }

    @Synchronized private fun onTaskFinished() {
        running = false
        scheduleNextLocked()
    }

    companion object {
        fun on(delegate: Executor) = LatestTaskExecutor(delegate)
    }
}

/** Leak-free in-process bridge between floating drawers/modals and visible MainActivity behind them. */
internal object SettingsLiveBridge {
    fun interface Listener {
        fun onLiveSettingsChanged()
        fun onOverlayStateChanged(open: Boolean) = Unit
        fun onRotateWallpaperRequested() = Unit
    }

    private var activeListener = WeakReference<Listener>(null)
    private var overlayDepthCount = 0

    @Synchronized fun register(listener: Listener?) { activeListener = WeakReference(listener) }
    @Synchronized fun unregister(listener: Listener?) { if (activeListener.get() === listener) activeListener.clear() }

    /** Ref-counted modal/drawer overlay depth: nested dialogs never prematurely un-push the desktop stage. */
    fun acquireOverlay() {
        val becameOpen: Boolean
        val listener: Listener?
        synchronized(this) {
            becameOpen = overlayDepthCount == 0
            overlayDepthCount++
            listener = activeListener.get()
        }
        if (becameOpen) listener?.onOverlayStateChanged(true)
    }

    fun releaseOverlay() {
        val becameClosed: Boolean
        val listener: Listener?
        synchronized(this) {
            if (overlayDepthCount <= 0) return
            overlayDepthCount--
            becameClosed = overlayDepthCount == 0
            listener = activeListener.get()
        }
        if (becameClosed) listener?.onOverlayStateChanged(false)
    }

    @Synchronized fun isOverlayOpen(): Boolean = overlayDepthCount > 0

    fun notifyChanged() {
        val listener = synchronized(this) { activeListener.get() }
        listener?.onLiveSettingsChanged()
    }

    /** Zero-latency in-process wallpaper advance (bypasses Android Broadcast queue delay). */
    fun requestRotateWallpaper(): Boolean {
        val listener = synchronized(this) { activeListener.get() } ?: return false
        listener.onRotateWallpaperRequested()
        return true
    }
}
