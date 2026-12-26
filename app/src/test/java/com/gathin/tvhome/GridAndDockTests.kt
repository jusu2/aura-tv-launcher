package com.gathin.tvhome

import com.gathin.tvhome.glass.DockDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The dock band's corners are concentric with its tiles' corners. */
class DockCornersTest {
    private companion object {
        const val DENSITY = 2f // 1080p TV, 320 dpi
        /** activity_main.xml: 56dp root padding and 10dp grid padding on each side of a 1920 px screen. */
        const val INNER = 1920 - 2 * 56 * 2 - 2 * 10 * 2
    }

    @Test fun bandRadiusIsTileRadiusPlusPadding() {
        assertEquals(77f, DockDecoration.radiusPx(25f, 52f), 0f)
    }

    @Test fun evenPaddingIsTheGapBetweenTilesUnlessTheEdgeIsTighter() {
        assertEquals(50f, DockDecoration.evenPaddingPx(1000, 4, 200, 80f), 0.001f)
        assertEquals(30f, DockDecoration.evenPaddingPx(1000, 4, 200, 30f), 0.001f)
        assertEquals(0f, DockDecoration.evenPaddingPx(1000, 0, 200, 30f), 0.001f)
    }

    @Test fun evenPaddingStaysPositiveAndBelowTheCellFromFourToSevenColumns() {
        for (columns in 4..7) {
            val tile = AppAdapter.tileWidthPx(INNER, columns, DENSITY)
            val gap = INNER / columns.toFloat() - tile
            val pad = DockDecoration.evenPaddingPx(INNER, columns, tile, Float.MAX_VALUE)
            assertEquals("columns $columns", gap, pad, 0.001f)
            val radius = DockDecoration.radiusPx(AppAdapter.cornerRadius(tile, DENSITY), pad)
            assertEquals("columns $columns", pad, radius - AppAdapter.cornerRadius(tile, DENSITY), 0.001f)
        }
    }

    @Test fun dockPageCountAndIndexStayClamped() {
        assertEquals(1, DockDecoration.pageCount(0, 4))
        assertEquals(1, DockDecoration.pageCount(4, 4))
        assertEquals(2, DockDecoration.pageCount(5, 4))
        assertEquals(3, DockDecoration.pageCount(9, 4))
        assertEquals(0, DockDecoration.pageIndex(-1, 4, 3))
        assertEquals(0, DockDecoration.pageIndex(3, 4, 3))
        assertEquals(1, DockDecoration.pageIndex(4, 4, 3))
        assertEquals(2, DockDecoration.pageIndex(11, 4, 3))
        assertEquals(2, DockDecoration.pageIndex(99, 4, 3))
    }

    @Test fun lightXStaysInsideSafeBevelSpan() {
        assertEquals(140f, DockDecoration.clampLightX(50f, 100f, 900f, 40f), 0.001f)
        assertEquals(860f, DockDecoration.clampLightX(990f, 100f, 900f, 40f), 0.001f)
        assertEquals(420f, DockDecoration.clampLightX(420f, 100f, 900f, 40f), 0.001f)
        assertEquals(150f, DockDecoration.clampLightX(10f, 100f, 200f, 80f), 0.001f)
    }
}

class DockOpacityTest {
    @Test fun aChoiceMadeOnTheTvWinsOverTheTheme() {
        // Theme says 80, the owner picked 30 in Launcher settings.
        assertEquals(30, Config.chosenDockOpacity(30, 80))
        assertEquals(100, Config.chosenDockOpacity(100, 80))
    }

    @Test fun noChoiceKeepsTheThemeValue() {
        // -1 is what Config passes when nothing is saved (or a theme push cleared it).
        assertEquals(80, Config.chosenDockOpacity(-1, 80))
    }

    @Test fun everyTransparencyPercentageSurvivesSavingAndReloading() {
        for (transparency in 0..100) {
            val savedOpacity = 100 - transparency
            assertEquals(transparency, 100 - Config.chosenDockOpacity(savedOpacity, 70))
        }
    }

    @Test fun anOutOfRangeChoiceIsIgnored() {
        assertEquals(80, Config.chosenDockOpacity(-2, 80))
        assertEquals(80, Config.chosenDockOpacity(101, 80))
    }
}

class DockSlotsTest {
    @Test fun anAppCarriedIntoTheDockStaysThere() {
        // #499: Apple TV (not in dock_apps) carried into the 4th slot, YouTube carried out into the grid.
        val keys = listOf("tivimate", "jellyfin", "iplayer", "appletv", "my5", "youtube")
        val dock = setOf("tivimate", "jellyfin", "iplayer", "appletv")
        assertEquals(keys, DockSlots.dockFirst(keys, 4, dock))
        assertEquals(4, DockSlots.dockCount(keys, 4, dock))
    }

    @Test fun aGridAppThatOnlySlidIntoAFreeSlotGoesBackToTheGrid() {
        // #162: three dock apps and a free slot. Reorder mode shows no empty slot, so "my5" sits in the 4th place
        // without the owner putting it there; only a grid tile moved.
        val keys = listOf("tivimate", "jellyfin", "iplayer", "my5", "vlc", "appletv")
        val dock = setOf("tivimate", "jellyfin", "iplayer")
        assertEquals(keys, DockSlots.dockFirst(keys, 4, dock))
        assertEquals(3, DockSlots.dockCount(keys, 4, dock))
    }

    @Test fun aSlidInGridAppAheadOfADockAppMovesBehindTheDock() {
        // "tivimate" carried from the 1st place to the 4th: "my5" slid in at the 3rd and must not split the dock.
        val keys = listOf("jellyfin", "iplayer", "my5", "tivimate", "vlc")
        val dock = setOf("tivimate", "jellyfin", "iplayer")
        assertEquals(listOf("jellyfin", "iplayer", "tivimate", "my5", "vlc"), DockSlots.dockFirst(keys, 4, dock))
        assertEquals(3, DockSlots.dockCount(keys, 4, dock))
    }

    @Test fun aDockAppPushedPastTheDockLeavesIt() {
        // An app carried into the 1st place pushes the 4th dock app into the grid.
        val keys = listOf("appletv", "tivimate", "jellyfin", "iplayer", "youtube")
        val dock = setOf("appletv", "tivimate", "jellyfin", "iplayer", "youtube")
        assertEquals(keys, DockSlots.dockFirst(keys, 4, dock))
        assertEquals(4, DockSlots.dockCount(keys, 4, dock))
    }

    @Test fun fewerTilesThanDockSlotsStillPutTheDockFirst() {
        val keys = listOf("a", "b")
        assertEquals(listOf("b", "a"), DockSlots.dockFirst(keys, 4, setOf("b")))
        assertEquals(1, DockSlots.dockCount(keys, 4, setOf("b")))
    }

    @Test fun threeDockAppsInFourColumnsLeaveOneSlotEmpty() {
        assertEquals(1, DockSlots.empty(3, 4, 20, false))
    }

    @Test fun fillDockKeepsTheOldBehaviour() {
        assertEquals(0, DockSlots.empty(3, 4, 20, true))
    }

    @Test fun aFullDockNeedsNoEmptySlot() {
        assertEquals(0, DockSlots.empty(4, 4, 20, false))
        assertEquals(0, DockSlots.empty(6, 6, 20, false))
    }

    @Test fun noInstalledDockAppFillsTheFirstRow() {
        assertEquals(0, DockSlots.empty(0, 4, 20, false))
    }

    @Test fun nothingAfterTheDockNeedsNoEmptySlot() {
        assertEquals(0, DockSlots.empty(2, 4, 2, false))
    }

    @Test fun focusOnAnEmptySlotGoesToTheLastDockApp() {
        assertEquals(2, DockSlots.focusable(3, 3, 1))
        assertEquals(1, DockSlots.focusable(2, 2, 2))
        assertEquals(1, DockSlots.focusable(3, 2, 2))
    }

    @Test fun focusOnATileStaysPut() {
        assertEquals(0, DockSlots.focusable(0, 3, 1))
        assertEquals(2, DockSlots.focusable(2, 3, 1))
        assertEquals(4, DockSlots.focusable(4, 3, 1))
        assertEquals(3, DockSlots.focusable(3, 4, 0))
    }
}

class GridNavigationTest {
    @Test fun hebrewDockStartsOnTheRightAndStopsAtTheLeft() {
        assertTrue(GridNavigation.atHorizontalEdge(0, 11, 4, true, false))
        assertFalse(GridNavigation.atHorizontalEdge(0, 11, 4, true, true))
        assertTrue(GridNavigation.atHorizontalEdge(3, 11, 4, true, true))
        assertFalse(GridNavigation.atHorizontalEdge(3, 11, 4, true, false))
    }

    @Test fun incompleteHebrewLastRowDoesNotWrapIntoEmptySpace() {
        assertTrue(GridNavigation.atHorizontalEdge(8, 11, 4, true, false))
        assertTrue(GridNavigation.atHorizontalEdge(10, 11, 4, true, true))
        assertFalse(GridNavigation.atHorizontalEdge(9, 11, 4, true, true))
        assertFalse(GridNavigation.atHorizontalEdge(9, 11, 4, true, false))
    }

    @Test fun originalLeftToRightBoundariesArePreserved() {
        assertTrue(GridNavigation.atHorizontalEdge(0, 11, 4, false, true))
        assertTrue(GridNavigation.atHorizontalEdge(3, 11, 4, false, false))
        assertTrue(GridNavigation.atHorizontalEdge(10, 11, 4, false, false))
        assertFalse(GridNavigation.atHorizontalEdge(1, 11, 4, false, true))
        assertFalse(GridNavigation.atHorizontalEdge(1, 11, 4, false, false))
    }

    @Test fun singleColumnHasBothHorizontalEdges() {
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, true, true))
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, true, false))
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, false, true))
        assertTrue(GridNavigation.atHorizontalEdge(1, 3, 1, false, false))
    }

    @Test fun horizontalEdgesMatchExplicitRowsAcrossColumnCountsAndDirections() {
        for (grid in grids()) {
            for (rtl in booleanArrayOf(false, true)) {
                for (position in 0 until grid.count) {
                    for (left in booleanArrayOf(false, true)) {
                        val expected = isPhysicalEdge(grid.rows, position, rtl, left)
                        val message = "count=${grid.count}, columns=${grid.columns}, position=$position, " +
                            "rtl=$rtl, direction=${if (left) "left" else "right"}"
                        assertEquals(
                            message,
                            expected,
                            GridNavigation.atHorizontalEdge(position, grid.count, grid.columns, rtl, left)
                        )
                    }
                }
            }
        }
    }

    @Test fun sparseDockRedirectsEmptySlotsAndKeepsGridRowBoundary() {
        val dockApps = 2
        val columns = 6
        val gridApps = 12
        val emptySlots = DockSlots.empty(dockApps, columns, dockApps + gridApps, false)
        val totalSlots = dockApps + gridApps + emptySlots
        assertEquals("two occupied dock slots leave four empty slots", 4, emptySlots)
        for (position in dockApps until (dockApps + emptySlots)) {
            assertEquals(
                "empty dock position=$position",
                dockApps - 1,
                DockSlots.focusable(position, dockApps, emptySlots)
            )
        }
        assertEquals(
            "occupied dock position remains focused",
            0,
            DockSlots.focusable(0, dockApps, emptySlots)
        )
        assertEquals(
            "first grid app remains focused",
            dockApps + emptySlots,
            DockSlots.focusable(dockApps + emptySlots, dockApps, emptySlots)
        )

        for (rtl in booleanArrayOf(false, true)) {
            val dockStartIsLeft = !rtl
            assertTrue(
                "dock count=$dockApps, columns=$columns, position=0, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "left" else "right"}",
                GridNavigation.atHorizontalEdge(0, dockApps, columns, rtl, dockStartIsLeft)
            )
            assertFalse(
                "dock count=$dockApps, columns=$columns, position=0, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "right" else "left"}",
                GridNavigation.atHorizontalEdge(0, dockApps, columns, rtl, !dockStartIsLeft)
            )
            assertTrue(
                "dock count=$dockApps, columns=$columns, position=1, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "right" else "left"}",
                GridNavigation.atHorizontalEdge(1, dockApps, columns, rtl, !dockStartIsLeft)
            )
            assertFalse(
                "dock count=$dockApps, columns=$columns, position=1, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "left" else "right"}",
                GridNavigation.atHorizontalEdge(1, dockApps, columns, rtl, dockStartIsLeft)
            )

            // MainActivity must pass the reduced dock count to keep the outward dock edge here.
            // This helper contract does not exercise that wiring.
            assertTrue(
                "grid count=$totalSlots, columns=$columns, position=$columns, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "left" else "right"}",
                GridNavigation.atHorizontalEdge(columns, totalSlots, columns, rtl, dockStartIsLeft)
            )
            assertFalse(
                "grid count=$totalSlots, columns=$columns, position=$columns, rtl=$rtl, " +
                    "direction=${if (dockStartIsLeft) "right" else "left"}",
                GridNavigation.atHorizontalEdge(columns, totalSlots, columns, rtl, !dockStartIsLeft)
            )
        }
    }

    private fun grids(): List<GridCase> = buildList {
        for (columns in 1..8) {
            add(GridCase(columns, 1))
            add(GridCase(columns, columns))
            add(GridCase(columns, columns, 1))
            add(GridCase(columns, columns, columns))
        }
    }

    /** Row lengths declare the expected groups; positions are assigned in reading order. */
    private class GridCase(val columns: Int, vararg rowLengths: Int) {
        val rows: List<List<Int>>
        val count: Int

        init {
            var nextPosition = 0
            rows = rowLengths.map { rowLength -> List(rowLength) { nextPosition++ } }
            count = nextPosition
        }
    }

    private fun isPhysicalEdge(rows: List<List<Int>>, position: Int, rtl: Boolean, left: Boolean): Boolean =
        rows.any { row ->
            val leftEdge = if (rtl) row.last() else row.first()
            val rightEdge = if (rtl) row.first() else row.last()
            position == if (left) leftEdge else rightEdge
        }
}

class GridViewportTest {
    @Test fun fullyVisibleRowsDoNotGetDraggedDownToDockPadding() {
        assertEquals(0, GridViewport.verticalDelta(10, 220, 800, 80))
        assertEquals(0, GridViewport.verticalDelta(560, 790, 800, 80))
    }

    @Test fun aNewRowStopsAboveTheBottomMargin() {
        assertEquals(180, GridViewport.verticalDelta(680, 900, 800, 80))
    }

    @Test fun aClippedTopRowScrollsBackOnlyAsFarAsNecessary() {
        assertEquals(-50, GridViewport.verticalDelta(-50, 180, 800, 80))
    }

    @Test fun anOversizedItemAlignsItsTopInsteadOfMakingItUnreachable() {
        assertEquals(30, GridViewport.verticalDelta(30, 1100, 800, 80))
    }

    @Test fun sidewaysRowsRespectBothPhysicalEdges() {
        assertEquals(-45, GridViewport.horizontalDelta(-25, 200, 900, 20, 20))
        assertEquals(70, GridViewport.horizontalDelta(750, 950, 900, 20, 20))
        assertEquals(0, GridViewport.horizontalDelta(300, 520, 900, 20, 20))
    }

    @Test fun pagedDockRowFadesSmoothlyOutsideDockSlot() {
        assertEquals(1f, GridViewport.pagedRowAlpha(500, 500, 140f), 0.001f)
        assertEquals(1f, GridViewport.pagedRowAlpha(502, 500, 140f), 0.001f)
        assertEquals(0.25f, GridViewport.pagedRowAlpha(570, 500, 140f), 0.001f)
        assertEquals(0f, GridViewport.pagedRowAlpha(640, 500, 140f), 0.001f)
        assertEquals(0f, GridViewport.pagedRowAlpha(320, 500, 140f), 0.001f)
    }

    @Test fun pagedDockRowTucksSmoothlyOutsideDockSlot() {
        assertEquals(1f, GridViewport.pagedRowScale(500, 500, 140f), 0.001f)
        assertEquals(1f, GridViewport.pagedRowScale(502, 500, 140f), 0.001f)
        assertEquals(0.955f, GridViewport.pagedRowScale(570, 500, 140f), 0.001f)
        assertEquals(0.91f, GridViewport.pagedRowScale(640, 500, 140f), 0.001f)
        assertEquals(0.91f, GridViewport.pagedRowScale(320, 500, 140f), 0.001f)
    }
}

class StableTileIdsTest {
    @Test fun sameKeyIsStableAndHashCollisionsRemainDistinct() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val ids = StableTileIds()
        val first = ids.id("Aa")
        val second = ids.id("BB")
        assertNotEquals(first, second)
        assertEquals(first, ids.id("Aa"))
        assertNotEquals(Long.MIN_VALUE, first)
    }
}
