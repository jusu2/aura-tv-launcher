package com.gathin.tvhome

import com.gathin.tvhome.settings.SettingsDiff
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsDiffTest {
    @Test fun identicalConfigsRequireNoAction() {
        val diff = SettingsDiff.compare(Config(), Config())
        assertEquals(SettingsDiff.Action.NONE, diff.action)
        assertFalse(diff.wallpaperChanged)
        assertFalse(diff.dockOpacityChanged)
        assertFalse(diff.cardCornerRadiusChanged)
    }

    @Test fun wallpaperDockOpacityAndRadiusHotReloadWithoutRecreate() {
        val a = Config()
        val b = a.copy(
            wallpaperEnabled = true,
            wallpaperSource = UniversalWallpaperEngine.SOURCE_BING_4K,
            dockOpacity = 40,
            cardCornerRadius = 50
        )

        val diff = SettingsDiff.compare(a, b)
        assertEquals(SettingsDiff.Action.HOT_RELOAD, diff.action)
        assertTrue(diff.wallpaperChanged)
        assertTrue(diff.dockOpacityChanged)
        assertTrue(diff.cardCornerRadiusChanged)
    }

    @Test fun externalWallpaperFileDiscoveryHotReloadsWithoutRecreate() {
        val coldFast = Config(wallpaperEnabled = true, wallpaper = null, wallpapers = emptyList())
        val externalFile = File("/sdcard/Wallpapers/aurora.jpg")
        val reconciled = coldFast.copy(wallpaper = externalFile, wallpapers = listOf(externalFile))
        val diff = SettingsDiff.compare(coldFast, reconciled)
        assertEquals(SettingsDiff.Action.HOT_RELOAD, diff.action)
        assertTrue(diff.wallpaperChanged)
    }

    @Test fun structuralChangesRequireRecreate() {
        val base = Config()
        assertEquals(SettingsDiff.Action.RECREATE, SettingsDiff.compare(base, base.copy(columns = 5)).action)
        assertEquals(SettingsDiff.Action.RECREATE, SettingsDiff.compare(base, base.copy(rowsBelowDock = 2)).action)
        assertEquals(SettingsDiff.Action.RECREATE, SettingsDiff.compare(base, base.copy(animations = false)).action)
        assertEquals(SettingsDiff.Action.RECREATE, SettingsDiff.compare(base, base.copy(cardSpacing = 60)).action)
    }
}
