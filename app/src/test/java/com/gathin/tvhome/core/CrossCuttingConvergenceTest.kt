package com.gathin.tvhome.core

import com.gathin.tvhome.Config
import com.gathin.tvhome.glass.GlassOverlays
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.WallpaperState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CrossCuttingConvergenceTest {

    @After
    fun resetBridge() {
        DesktopBridge.resetForTests()
    }

    @Test
    fun desktopBridgeRefCountsNestedOverlays() {
        val events = ArrayList<Boolean>()
        val host = object : DesktopBridge.Host {
            override fun onLiveSettingsChanged() = Unit
            override fun onOverlayStateChanged(open: Boolean) { events.add(open) }
        }
        DesktopBridge.registerHost(host)

        assertFalse(DesktopBridge.isOverlayOpen())
        DesktopBridge.acquireOverlay()
        assertTrue(DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        // Nested dialog opening on top of Settings drawer must not double-fire or prematurely close.
        DesktopBridge.acquireOverlay()
        assertTrue(DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        DesktopBridge.releaseOverlay()
        assertTrue(DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        // Closing the final overlay transitions back cleanly to false.
        DesktopBridge.releaseOverlay()
        assertFalse(DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true, false), events)

        // Extra release is safely floored at zero.
        DesktopBridge.releaseOverlay()
        assertFalse(DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun desktopBridgeRoutesWallpaperStateAndBackdropToObservers() {
        val states = ArrayList<WallpaperState>()
        var backdropTicks = 0
        val observer = object : DesktopBridge.WallpaperObserver {
            override fun onWallpaperStateChanged(state: WallpaperState) { states.add(state) }
            override fun onBackdropUpdated() { backdropTicks++ }
        }
        DesktopBridge.addWallpaperObserver(observer)

        val switching = WallpaperState.Switching(1, UniversalWallpaperEngine.SOURCE_CAROUSEL, userInitiated = true)
        val ready = WallpaperState.Ready(1, UniversalWallpaperEngine.SOURCE_CAROUSEL, "Alps", isVideo = false)
        DesktopBridge.publishWallpaperState(switching)
        DesktopBridge.notifyBackdropChanged()
        DesktopBridge.publishWallpaperState(ready)

        assertEquals(listOf(switching, ready), states)
        assertEquals(ready, DesktopBridge.currentWallpaperState())
        assertEquals(1, backdropTicks)

        DesktopBridge.removeWallpaperObserver(observer)
        DesktopBridge.notifyBackdropChanged()
        assertEquals(1, backdropTicks)
    }

    @Test
    fun launcherPrefsPreservesUpgradeSafeFileNames() {
        assertEquals("launcher_settings", LauncherPrefs.FILE_SETTINGS)
        assertEquals("wallpaper_rotation", LauncherPrefs.FILE_WALLPAPER_ROTATION)
        assertEquals("bing_wallpaper_state", LauncherPrefs.FILE_BING_STATE)
        assertEquals("wallpaper_feed", LauncherPrefs.FILE_WALLPAPER_FEED)
        assertEquals("local_video_titles", LauncherPrefs.FILE_LOCAL_VIDEO_TITLES)
        assertEquals("boot", LauncherPrefs.FILE_BOOT)
        assertEquals("last_opened", LauncherPrefs.FILE_LAST_OPENED)
        assertEquals("aura_app_lock", LauncherPrefs.FILE_APP_LOCK)
        assertEquals("accessibility_helpers", LauncherPrefs.FILE_A11Y_HELPERS)
        assertEquals("aura_safe_mode", LauncherPrefs.FILE_SAFE_MODE_DE)
        assertEquals("guard", LauncherPrefs.FILE_GUARD_DE)
    }

    @Test
    fun glassOverlaysExposesTwoConsistentDimTiers() {
        assertTrue(GlassOverlays.DIM_LIGHT in 0.35f..0.48f)
        assertTrue(GlassOverlays.DIM_MODAL in 0.58f..0.70f)
        assertTrue(GlassOverlays.DIM_MODAL > GlassOverlays.DIM_LIGHT)
    }

    @Test
    fun safeModeResetKeysMatchCentralConfigConstants() {
        val keys = Config.SAFE_MODE_RESET_KEYS.toSet()
        assertTrue(UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE in keys)
        assertTrue(Config.WALLPAPER_CHOICE_KEY in keys)
        assertTrue(Config.KEY_CUSTOM_WALLPAPER_FEED_URL in keys)
        assertTrue(Config.KEY_ADVANCED_EFFECTS in keys)
    }

    @Test
    fun atomicFilesDetectsMissingAndBackupFiles() {
        val missing = File(System.getProperty("java.io.tmpdir"), "aura_nonexistent_${System.nanoTime()}.txt")
        assertFalse(AtomicFiles.exists(missing))
        assertEquals(null, AtomicFiles.readText(missing))
    }
}
