package com.gathin.tvhome

import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.wallpaper.WallpaperRotation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.math.roundToInt

class ArtworkBudgetTest {
    @Test fun keepsNormalLeanbackBannersUntouched() {
        val bounds = ArtworkBudget.bannerBounds(260, 146, 1.08f)
        assertArrayEquals(intArrayOf(480, 270), bounds)
        assertNull(ArtworkBudget.scaledDimensions(320, 180, bounds[0], bounds[1]))
        assertNull(ArtworkBudget.scaledDimensions(640, 360, bounds[0], bounds[1]))
    }

    @Test fun capsOversized4kBannerWithAspectRatio() {
        val bounds = ArtworkBudget.bannerBounds(360, 202, 1.12f)
        assertEquals(504, bounds[0])
        assertEquals(283, bounds[1])
        val scaled = ArtworkBudget.scaledDimensions(3840, 2160, bounds[0], bounds[1])
        assertNotNull(scaled)
        assertEquals(503, scaled!![0])
        assertEquals(283, scaled[1])
    }

    @Test fun capsOversizedSquareIconWithinBound() {
        val bound = ArtworkBudget.iconBound(180, 1.08f)
        assertEquals(224, bound)
        assertNull(ArtworkBudget.scaledDimensions(192, 192, bound, bound))
        val scaled = ArtworkBudget.scaledDimensions(1024, 1024, bound, bound)
        assertNotNull(scaled)
        assertArrayEquals(intArrayOf(224, 224), scaled!!)
    }
}

class ArtworkLoadStateTest {
    @Test fun detachedTilesSkipQueuedWorkAndLoadWhenVisibleAgain() {
        val state = ArtworkLoadState(false)
        state.acquire()
        assertTrue(state.begin())
        state.release()
        assertFalse(state.wanted())
        assertFalse(state.skipped())
        state.acquire()
        assertTrue(state.begin())
        state.completed()
        assertTrue(state.ready())
        assertFalse(state.begin())
    }

    @Test fun aSecondHolderKeepsArtworkWanted() {
        val state = ArtworkLoadState(false)
        state.acquire()
        state.acquire()
        state.release()
        assertTrue(state.wanted())
        assertTrue(state.begin())
        assertFalse(state.begin())
        state.release()
        state.acquire()
        assertTrue(state.skipped())
        assertTrue(state.begin())
    }
}

class BannerShapeTest {
    @Test fun wideBannersAreKept() {
        assertTrue(AppAdapter.isBannerShaped(320, 180))
        assertTrue(AppAdapter.isBannerShaped(1920, 1080))
    }

    @Test fun squareAndTallPicturesAreNotBanners() {
        assertFalse(AppAdapter.isBannerShaped(64, 64))
        assertFalse(AppAdapter.isBannerShaped(256, 256))
        assertFalse(AppAdapter.isBannerShaped(100, 160))
    }

    @Test fun drawablesWithoutAnIntrinsicSizeStillFillTheTile() {
        assertTrue(AppAdapter.isBannerShaped(-1, -1))
        assertTrue(AppAdapter.isBannerShaped(0, 0))
    }
}

class TileArtworkPreservationTest {
    @Test fun preservesReadyAccentAndStateForUnchangedEntry() {
        val oldEntry = AppAdapter.Entry(
            AppAdapter.Entry.APP,
            "AfuseKtV",
            "com.attempt.afusektv",
            "com.attempt.afusektv/.Main",
            0
        ).apply {
            ambient = 0xFF112233.toInt()
            backdrop = intArrayOf(0xFF101010.toInt(), 0xFF202020.toInt())
            artworkState = ArtworkLoadState(true)
        }

        val newEntry = AppAdapter.Entry(
            AppAdapter.Entry.APP,
            "AfuseKtV",
            "com.attempt.afusektv",
            "com.attempt.afusektv/.Main",
            0
        ).apply {
            artworkState = ArtworkLoadState(false)
        }

        AppAdapter.preserveArtwork(listOf(oldEntry), listOf(newEntry))

        assertTrue(newEntry.artworkState.ready())
        assertEquals(0xFF112233.toInt(), newEntry.ambient)
        assertArrayEquals(intArrayOf(0xFF101010.toInt(), 0xFF202020.toInt()), newEntry.backdrop)
        assertTrue(AppAdapter.sameTileContent(oldEntry, newEntry))
    }

    @Test fun invalidatesPreservedArtworkWhenStyleOrFixedAccentChanges() {
        val oldEntry = AppAdapter.Entry(
            AppAdapter.Entry.APP,
            "SmartTube",
            "org.smarttube.stable",
            "org.smarttube.stable/.Main",
            0
        ).apply {
            artworkStyle = AppCustomizationManager.STYLE_DEFAULT
            ambient = 0xFFFF0000.toInt()
            artworkState = ArtworkLoadState(true)
        }

        val restyled = AppAdapter.Entry(
            AppAdapter.Entry.APP,
            "SmartTube",
            "org.smarttube.stable",
            "org.smarttube.stable/.Main",
            0
        ).apply {
            artworkStyle = AppCustomizationManager.STYLE_ADAPTIVE_ICON
            artworkState = ArtworkLoadState(false)
        }

        val recolored = AppAdapter.Entry(
            AppAdapter.Entry.APP,
            "SmartTube",
            "org.smarttube.stable",
            "org.smarttube.stable/.Main",
            0xFF00E5FF.toInt()
        ).apply {
            artworkStyle = AppCustomizationManager.STYLE_DEFAULT
            artworkState = ArtworkLoadState(false)
        }

        AppAdapter.preserveArtwork(listOf(oldEntry), listOf(restyled, recolored))

        assertFalse(restyled.artworkState.ready())
        assertFalse(recolored.artworkState.ready())
        assertFalse(AppAdapter.sameTileContent(oldEntry, restyled))
    }

    @Test fun hasAnyMediaDetectsValidMediaAndIgnoresTmpOrEmptyFiles() {
        val dir = Files.createTempDirectory("aura-wall-check").toFile()
        try {
            assertFalse(WallpaperRotation.hasAnyMedia(dir))
            val tmp = File(dir, "dl_123.tmp")
            FileOutputStream(tmp).use { it.write(1) }
            assertFalse(WallpaperRotation.hasAnyMedia(dir))

            val empty = File(dir, "empty.jpg")
            assertTrue(empty.createNewFile())
            assertFalse(WallpaperRotation.hasAnyMedia(dir))

            val valid = File(dir, "scene.jpg")
            FileOutputStream(valid).use { it.write(byteArrayOf(1, 2, 3, 4)) }
            assertTrue(WallpaperRotation.hasAnyMedia(dir))
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }
}

/** AppAdapter.tileWidthPx with rows_below_dock: the dock, its title and the rows must fit the grid's height. */
class TileFitTest {
    private companion object {
        const val D = 2f // 1080p TV: 2 px per dp
        const val INNER = 1696 // grid width minus padding at 1920 px
        const val GRID_H = 846 // grid height under the top bar
    }

    private fun height(tileW: Int, rows: Int, title: Boolean): Int {
        val itemH = AppAdapter.itemHeightPx(AppAdapter.tileHeightPx(tileW), D)
        return itemH * (rows + 1) +
            ((AppAdapter.DOCK_EXTRA_DP + AppAdapter.BOTTOM_ROOM_DP + (if (title) AppAdapter.TITLE_ROOM_DP else 0f)) * D)
                .roundToInt()
    }

    @Test fun noRowsBelowDockKeepsTheWidthOnlySize() {
        val widthOnly = AppAdapter.tileWidthPx(INNER, 4, D)
        assertEquals(widthOnly, AppAdapter.tileWidthPx(INNER, GRID_H, 4, 0, true, true, D))
        assertEquals(widthOnly, AppAdapter.tileWidthPx(INNER, 0, 4, 3, true, true, D)) // not laid out yet
    }

    @Test fun dockTitleAndRowsFitTheHeightUnlessThatMeansTinyTiles() {
        val floor = (AppAdapter.tileWidthPx(INNER, 4, D) * AppAdapter.MIN_HEIGHT_FIT).roundToInt()
        for (rows in 1..3) {
            for (title in booleanArrayOf(true, false)) {
                val w = AppAdapter.tileWidthPx(INNER, GRID_H, 4, rows, title, true, D)
                assertTrue("rows $rows title $title below the floor", w >= floor)
                if (w > floor) assertTrue("rows $rows title $title", height(w, rows, title) <= GRID_H + 2)
            }
        }
    }

    @Test fun oneRowUnderATitledDockFits() {
        val w = AppAdapter.tileWidthPx(INNER, GRID_H, 4, 1, true, true, D)
        assertTrue(w < AppAdapter.tileWidthPx(INNER, 4, D))
        assertTrue(height(w, 1, true) <= GRID_H + 2)
    }

    @Test fun moreRowsStopAtTheFloorInsteadOfShrinkingTheTiles() {
        // Two or three rows under a titled dock would need tiles under half their size: they stop at 85% and
        // the extra rows run off the bottom instead.
        val floor = (AppAdapter.tileWidthPx(INNER, 4, D) * AppAdapter.MIN_HEIGHT_FIT).roundToInt()
        assertEquals(floor, AppAdapter.tileWidthPx(INNER, GRID_H, 4, 2, true, true, D))
        assertEquals(floor, AppAdapter.tileWidthPx(INNER, GRID_H, 4, 3, true, true, D))
    }

    @Test fun plainGridFitsFourRowsAtSixColumns() {
        // dock_row false, rows_below_dock 3: the first row and 3 more under a 12dp top margin.
        val widthOnly = AppAdapter.tileWidthPx(INNER, 6, D)
        val floor = (widthOnly * AppAdapter.MIN_HEIGHT_FIT).roundToInt()
        val w = AppAdapter.tileWidthPx(INNER, GRID_H, 6, 3, true, false, D)
        val itemH = AppAdapter.itemHeightPx(AppAdapter.tileHeightPx(w), false, D)
        val needed = itemH * 4 + ((AppAdapter.TOP_ROOM_DP + AppAdapter.COMPACT_BOTTOM_ROOM_DP) * D).roundToInt()
        assertTrue("$needed > $GRID_H", needed <= GRID_H + 2)
        assertTrue("below floor", w >= floor)
        assertTrue("exceeds width cap", w <= widthOnly)
    }

    @Test fun tilesMaintainHarmoniousStageSpanAcrossFourToSevenColumns() {
        for (columns in 4..7) {
            val tileW = AppAdapter.tileWidthPx(INNER, columns, D)
            val stageFill = (tileW * columns) / INNER.toFloat()
            assertTrue("columns $columns fill too narrow: $stageFill", stageFill >= 0.80f)
            assertTrue("columns $columns overflow cell: $stageFill", stageFill < 0.96f)
        }
    }

    @Test fun droppingTheTitleGivesBiggerTiles() {
        assertTrue(
            AppAdapter.tileWidthPx(INNER, GRID_H, 4, 1, false, true, D) >
                AppAdapter.tileWidthPx(INNER, GRID_H, 4, 1, true, true, D)
        )
    }
}

class TileLoadsTest {
    @Test fun packageUpdateDuringColdStartStillRevealsTheLatestCatalogue() {
        val loads = TileLoads()
        val cold = loads.start(true, true)
        val updated = loads.start(false, false)
        assertNull(loads.finish(cold))
        val result = loads.finish(updated)
        assertNotNull(result)
        assertTrue(result!!.focus)
        assertTrue(result.entrance)
        assertNull(loads.finish(updated))
    }

    @Test fun backgroundCompletionCannotRepopulateTrimmedViews() {
        val loads = TileLoads()
        val request = loads.start(true, true)
        assertTrue(loads.cancel())
        assertFalse(loads.cancel())
        assertNull(loads.finish(request))
        val resumed = loads.finish(loads.start(true, false))
        assertNotNull(resumed)
        assertTrue(resumed!!.focus)
        assertFalse(resumed.entrance)
    }

    @Test fun refreshDoesNotReplayAnEarlierEntranceOrStealFocus() {
        val loads = TileLoads()
        loads.finish(loads.start(true, true))
        val result = loads.finish(loads.start(false, true))
        assertNotNull(result)
        assertFalse(result!!.focus)
        assertFalse(result.entrance)
    }

    @Test fun obsoleteResultCannotConsumeNewerFocusRequest() {
        val loads = TileLoads()
        val old = loads.start(false, false)
        val current = loads.start(true, false)
        assertNull(loads.finish(old))
        val result = loads.finish(current)
        assertNotNull(result)
        assertTrue(result!!.focus)
    }
}

/** When Home rebuilds its tiles and when it only puts the focus back. */
class TileRefreshTest {
    @Test fun firstResumeBuildsTheTiles() {
        val r = TileRefresh()
        r.onStart()
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(false))
    }

    @Test fun backFromAnAppWithNothingChangedOnlyRefocuses() {
        val r = shown()
        r.onStop()
        r.onStart()
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false))
    }

    @Test fun anAppChangedInTheBackgroundRebuildsOnceOnReturn() {
        val r = shown()
        r.onStop()
        assertFalse(r.onPackagesChanged())
        assertFalse(r.onPackagesChanged())
        r.onStart()
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(false))
        r.onStop()
        r.onStart()
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false))
    }

    @Test fun aMissedBroadcastStillRebuilds() {
        val r = shown()
        r.onStop()
        r.onStart()
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(true))
    }

    @Test fun anAppChangedWhileHomeIsShownRebuildsAtOnce() {
        val r = shown()
        assertTrue(r.onPackagesChanged())
        assertEquals(TileRefresh.Action.NOTHING, r.onResume(false))
    }

    @Test fun homeOnHomeGoesBackToTheFirstTileWithoutRebuilding() {
        val r = shown()
        r.onHomeAgain()
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false))
    }

    @Test fun homePressedInAnAppRefocusesWithoutRebuilding() {
        // onNewIntent calls onHomeAgain only while Home is stopped; on screen (#552) it just focuses the first tile.
        val r = shown()
        r.onStop()
        r.onHomeAgain()
        r.onStart()
        assertEquals(TileRefresh.Action.REFOCUS, r.onResume(false))
    }

    @Test fun tilesDroppedForMemoryAreRebuiltOnReturn() {
        val r = shown()
        r.onStop()
        r.invalidate()
        r.onStart()
        assertEquals(TileRefresh.Action.REBUILD, r.onResume(false))
    }

    @Test fun pauseWithoutStopChangesNothing() {
        val r = shown()
        assertEquals(TileRefresh.Action.NOTHING, r.onResume(false))
    }

    private fun shown(): TileRefresh = TileRefresh().apply {
        onStart()
        onResume(false)
    }
}
