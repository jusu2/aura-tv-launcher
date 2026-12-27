package com.gathin.tvhome.wallpaper

/**
 * Explicit, single-source-of-truth state machine for wallpaper switches.
 *
 * Eliminates implicit boolean flag guesswork in settings overlays by guaranteeing that every
 * switch request reaches a terminal state ([Ready] or [Failed]) — via rendered media, explicit
 * error/clear handling, or watchdog timeout.
 */
sealed class WallpaperState {
    abstract val requestId: Int

    data object Idle : WallpaperState() {
        override val requestId: Int = 0
    }

    data class Switching(
        override val requestId: Int,
        val source: String,
        val userInitiated: Boolean
    ) : WallpaperState()

    data class Ready(
        override val requestId: Int,
        val source: String,
        val title: String?,
        val isVideo: Boolean
    ) : WallpaperState()

    data class Failed(
        override val requestId: Int,
        val source: String,
        val reason: Reason,
        val userInitiated: Boolean
    ) : WallpaperState() {
        enum class Reason { TIMEOUT, DECODE_ERROR, VIDEO_ERROR, UNAVAILABLE, CLEARED }
    }
}

/**
 * Thread-safe, zero-Android-dependency tracker governing generation-stamped wallpaper transitions
 * and single-retry fallback eligibility.
 */
internal class WallpaperSessionTracker {
    @Volatile
    var state: WallpaperState = WallpaperState.Idle
        private set

    private var seq = 0
    private var activeUserInitiated = false
    private var fallbackAttempted = false

    @Synchronized
    fun beginSwitch(source: String, userInitiated: Boolean): WallpaperState.Switching {
        val id = ++seq
        activeUserInitiated = userInitiated
        fallbackAttempted = false
        return WallpaperState.Switching(id, source, userInitiated).also { state = it }
    }

    @Synchronized
    fun currentRequestId(): Int = seq

    @Synchronized
    fun isPending(requestId: Int): Boolean =
        requestId == seq && state is WallpaperState.Switching

    /**
     * Grants at most one fallback attempt per switch request so error/timeout loops can never spin.
     */
    @Synchronized
    fun tryBeginFallback(requestId: Int): Boolean {
        if (requestId != seq || fallbackAttempted) return false
        fallbackAttempted = true
        return true
    }

    @Synchronized
    fun markReady(requestId: Int, source: String, title: String?, isVideo: Boolean): WallpaperState.Ready? {
        if (requestId != seq) return null
        return WallpaperState.Ready(requestId, source, title, isVideo).also { state = it }
    }

    @Synchronized
    fun markFailed(requestId: Int, source: String, reason: WallpaperState.Failed.Reason): WallpaperState.Failed? {
        if (requestId != seq) return null
        return WallpaperState.Failed(requestId, source, reason, activeUserInitiated).also { state = it }
    }

    @Synchronized
    fun resetToIdle(): WallpaperState.Idle {
        seq++
        activeUserInitiated = false
        fallbackAttempted = false
        return WallpaperState.Idle.also { state = it }
    }
}
