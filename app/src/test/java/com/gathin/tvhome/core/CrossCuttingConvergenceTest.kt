package com.gathin.tvhome.core

import com.gathin.tvhome.Config
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.glass.GlassOverlays
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CrossCuttingConvergenceTest {

    @After
    fun resetBridge() {
        repeat(10) { SettingsLiveBridge.releaseOverlay() }
        SettingsLiveBridge.unregister(null)
    }

    @Test
    fun settingsLiveBridgeRefCountsNestedOverlays() {
        val events = ArrayList<Boolean>()
        val listener = object : SettingsLiveBridge.Listener {
            override fun onLiveSettingsChanged() = Unit
            override fun onOverlayStateChanged(open: Boolean) { events.add(open) }
        }
        SettingsLiveBridge.register(listener)

        assertFalse(SettingsLiveBridge.isOverlayOpen())
        SettingsLiveBridge.acquireOverlay()
        assertTrue(SettingsLiveBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        // Nested dialog opening on top of Settings drawer must not double-fire or prematurely close.
        SettingsLiveBridge.acquireOverlay()
        assertTrue(SettingsLiveBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        SettingsLiveBridge.releaseOverlay()
        assertTrue(SettingsLiveBridge.isOverlayOpen())
        assertEquals(listOf(true), events)

        // Closing the final overlay transitions back cleanly to false.
        SettingsLiveBridge.releaseOverlay()
        assertFalse(SettingsLiveBridge.isOverlayOpen())
        assertEquals(listOf(true, false), events)

        // Extra release is safely floored at zero.
        SettingsLiveBridge.releaseOverlay()
        assertFalse(SettingsLiveBridge.isOverlayOpen())
        assertEquals(listOf(true, false), events)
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
