package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConfigTest {
    @Test fun normalizedClampsBoundsAndDependentFlags() {
        val cfg = Config(
            columns = 0,
            rowsBelowDock = -2,
            skyIntensity = 150,
            clockWallpaperDim = 120,
            dockRow = false,
            singleRow = true,
            wallpaperSource = ""
        ).normalized()

        assertEquals(1, cfg.columns)
        assertEquals(0, cfg.rowsBelowDock)
        assertEquals(100, cfg.skyIntensity)
        assertEquals(90, cfg.clockWallpaperDim)
        assertFalse(cfg.singleRow)
        assertEquals(UniversalWallpaperEngine.SOURCE_NONE, cfg.wallpaperSource)
    }
}
