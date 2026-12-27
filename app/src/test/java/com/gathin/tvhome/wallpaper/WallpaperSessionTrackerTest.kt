package com.gathin.tvhome.wallpaper

import com.gathin.tvhome.library.AppArtworkLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperSessionTrackerTest {

    @Test
    fun switchReachesReadyAndClearsPending() {
        val tracker = WallpaperSessionTracker()
        assertEquals(WallpaperState.Idle, tracker.state)

        val switching = tracker.beginSwitch(UniversalWallpaperEngine.SOURCE_CAROUSEL, userInitiated = true)
        assertTrue(tracker.isPending(switching.requestId))
        assertEquals(switching, tracker.state)

        val ready = tracker.markReady(switching.requestId, UniversalWallpaperEngine.SOURCE_BING_4K, "Dolomites", isVideo = false)
        assertNotNull(ready)
        assertFalse(tracker.isPending(switching.requestId))
        assertEquals(ready, tracker.state)
        assertEquals("Dolomites", ready!!.title)
    }

    @Test
    fun staleRequestIdCannotOverwriteNewerSwitch() {
        val tracker = WallpaperSessionTracker()
        val first = tracker.beginSwitch(UniversalWallpaperEngine.SOURCE_PLUGIN, userInitiated = true)
        val second = tracker.beginSwitch(UniversalWallpaperEngine.SOURCE_BING_4K, userInitiated = true)

        assertFalse(tracker.isPending(first.requestId))
        assertTrue(tracker.isPending(second.requestId))
        assertNull(tracker.markReady(first.requestId, UniversalWallpaperEngine.SOURCE_PLUGIN, "Stale", isVideo = true))
        assertNull(tracker.markFailed(first.requestId, UniversalWallpaperEngine.SOURCE_PLUGIN, WallpaperState.Failed.Reason.VIDEO_ERROR))
        assertEquals(second, tracker.state)
    }

    @Test
    fun fallbackAllowedExactlyOncePerSwitchPreventingInfiniteRetryLoops() {
        val tracker = WallpaperSessionTracker()
        val req = tracker.beginSwitch(UniversalWallpaperEngine.SOURCE_CAROUSEL, userInitiated = true)

        // First video error or watchdog timeout triggers fallback once.
        assertTrue(tracker.tryBeginFallback(req.requestId))
        // Second failure in the same switch request must terminate cleanly instead of looping forever.
        assertFalse(tracker.tryBeginFallback(req.requestId))

        val failed = tracker.markFailed(req.requestId, UniversalWallpaperEngine.SOURCE_CAROUSEL, WallpaperState.Failed.Reason.TIMEOUT)
        assertNotNull(failed)
        assertTrue(failed!!.userInitiated)
        assertEquals(WallpaperState.Failed.Reason.TIMEOUT, failed.reason)
        assertFalse(tracker.isPending(req.requestId))
    }

    @Test
    fun resetToIdleInvalidatesInFlightSwitch() {
        val tracker = WallpaperSessionTracker()
        val req = tracker.beginSwitch(UniversalWallpaperEngine.SOURCE_LOCAL, userInitiated = true)
        assertTrue(tracker.isPending(req.requestId))

        assertEquals(WallpaperState.Idle, tracker.resetToIdle())
        assertFalse(tracker.isPending(req.requestId))
        assertFalse(tracker.tryBeginFallback(req.requestId))
        assertNull(tracker.markReady(req.requestId, UniversalWallpaperEngine.SOURCE_LOCAL, "Late", isVideo = false))
    }

    @Test
    fun artworkLoaderBannerAspectMatchesTvStandard() {
        assertTrue(AppArtworkLoader.isBannerShaped(320, 180))
        assertTrue(AppArtworkLoader.isBannerShaped(280, 200))
        assertFalse(AppArtworkLoader.isBannerShaped(256, 256))
        assertFalse(AppArtworkLoader.isBannerShaped(120, 180))
        assertTrue(AppArtworkLoader.isBannerShaped(-1, -1))
    }
}
