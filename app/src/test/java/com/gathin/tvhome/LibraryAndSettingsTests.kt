package com.gathin.tvhome

import com.gathin.tvhome.settings.SettingsDrawerNavigator
import com.gathin.tvhome.library.LibraryApps
import com.gathin.tvhome.library.LibraryLoads
import com.gathin.tvhome.platform.InputNames
import com.gathin.tvhome.platform.InputSources
import com.gathin.tvhome.settings.InlineStepperTrackView
import java.text.Collator
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InlineStepperMathTest {
    @Test fun stepsAndClampsWithinBounds() {
        assertEquals(55, InlineStepperTrackView.stepValue(50, 5, 0, 100))
        assertEquals(45, InlineStepperTrackView.stepValue(50, -5, 0, 100))
        assertEquals(100, InlineStepperTrackView.stepValue(98, 5, 0, 100))
        assertEquals(0, InlineStepperTrackView.stepValue(3, -5, 0, 100))
        assertEquals(0, InlineStepperTrackView.stepValue(0, -5, 0, 100))
        assertEquals(100, InlineStepperTrackView.stepValue(100, 5, 0, 100))
    }
}

class InputNamesTest {
    @Test fun philipsTypeBecomesAnEmoji() {
        assertEquals("🎮 Xbox", InputNames.tidy("Xbox&GAME_CONSOLE"))
        assertEquals("🎮 Switch", InputNames.tidy("Switch &GAME_CONSOLE"))
        assertEquals("💻 Ordinateur", InputNames.tidy("Ordinateur&COMPUTER"))
    }

    @Test fun anUnknownTypeLeavesTheNameAlone() {
        assertEquals("Box", InputNames.tidy("Box&SOMETHING_NEW"))
    }

    @Test fun aTypeWithNoNameIsJustItsEmoji() {
        assertEquals("🎮", InputNames.tidy("&GAME_CONSOLE"))
    }

    @Test fun theTextNullAndBlanksAreNoName() {
        assertNull(InputNames.tidy("null"))
        assertNull(InputNames.tidy("  "))
        assertNull(InputNames.tidy(null))
    }

    @Test fun otherNamesAreKept() {
        assertEquals("MacBook Pro", InputNames.tidy("MacBook Pro"))
        assertEquals("Tom & Jerry", InputNames.tidy("Tom & Jerry"))
        assertEquals("AT&T", InputNames.tidy("AT&T"))
        assertEquals("R&D", InputNames.tidy("R&D"))
    }
}

class InputSourcesTest {
    @Test fun mapsTheLastInputComponent() {
        assertEquals(25, InputSources.mapped(listOf("HW7=25"), "service/.Hdmi/HW7"))
    }

    @Test fun trimsMappingWhitespace() {
        assertEquals(25, InputSources.mapped(listOf(" HW7 = 25 "), "service/.Hdmi/HW7"))
    }

    @Test fun aDashHidesAnInput() {
        assertEquals(-1, InputSources.mapped(listOf("HW8=-"), "service/.Hdmi/HW8"))
    }

    @Test fun anUnknownOrMalformedInputIsNotMapped() {
        assertNull(InputSources.mapped(listOf("HW5=23", "HW7=nope"), "service/.Hdmi/HW6"))
        assertNull(InputSources.mapped(listOf("HW7=nope"), "service/.Hdmi/HW7"))
        assertNull(InputSources.mapped(null, "service/.Hdmi/HW7"))
    }
}

class LaunchActionsTest {
    @Test fun configuredActionOverridesDefaultOnlyForItsPackage() {
        val normal = Any()
        val featured = Any()
        val result = LaunchActions.select("store", mapOf("store" to "FEATURED_LAUNCH"), normal) { pkg, action ->
            assertEquals("store", pkg)
            assertEquals("FEATURED_LAUNCH", action)
            featured
        }
        assertSame(featured, result)
    }

    @Test fun unresolvedActionRetainsNormalEntry() {
        val normal = Any()
        assertSame(
            normal,
            LaunchActions.select<Any?>("store", mapOf("store" to "MISSING"), normal) { _, _ -> null }
        )
    }

    @Test fun unconfiguredPackageDoesNotTryOtherAppsAction() {
        val normal = Any()
        assertSame(
            normal,
            LaunchActions.select("other", mapOf("store" to "FEATURED_LAUNCH"), normal) { _, _ ->
                throw AssertionError("No action configured for this package")
            }
        )
    }

    @Test fun emptyConfigurationRetainsNormalEntryWithoutResolving() {
        val normal = Any()
        assertSame(
            normal,
            LaunchActions.select("store", emptyMap(), normal) { _, _ ->
                throw AssertionError("Unnecessary resolution")
            }
        )
    }
}

class LibraryAppsTest {
    @Test fun thePillHidesOnlyWhileTheTopBarButtonIsAWayIn() {
        assertTrue(LibraryApps.showPill(true, false, true))
        assertTrue(LibraryApps.showPill(true, true, true))
        assertTrue(LibraryApps.showPill(true, false, false))
        assertFalse(LibraryApps.showPill(true, true, false))
        assertFalse(LibraryApps.showPill(false, true, true))
        assertFalse(LibraryApps.showPill(false, false, true))
    }

    @Test fun okOpensHomeAppsAndEveryAppWithTheSwitchButNeverInSelectionMode() {
        assertTrue(LibraryApps.okOpens(false, false, true))
        assertFalse(LibraryApps.okOpens(false, false, false))
        assertTrue(LibraryApps.okOpens(false, true, false))
        assertTrue(LibraryApps.okOpens(false, true, true))
        assertFalse(LibraryApps.okOpens(true, true, false))
        assertFalse(LibraryApps.okOpens(true, false, true))
    }

    @Test fun hidingKeepsTheNextAppOrThePreviousAppAtTheEnd() {
        assertEquals(1, LibraryApps.nextAfterRemoval(0, 5))
        assertEquals(3, LibraryApps.nextAfterRemoval(2, 5))
        assertEquals(3, LibraryApps.nextAfterRemoval(4, 5))
        assertEquals(-1, LibraryApps.nextAfterRemoval(0, 1))
        assertEquals(-1, LibraryApps.nextAfterRemoval(0, 0))
        assertEquals(1, LibraryApps.nextAfterRemoval(-1, 3))
        assertEquals(1, LibraryApps.nextAfterRemoval(9, 3))
    }

    @Test fun checkedAppsComeFirstAndEachGroupCanUseLabelOrder() {
        assertTrue(LibraryApps.compareHomeGroup(true, false) < 0)
        assertTrue(LibraryApps.compareHomeGroup(false, true) > 0)
        assertEquals(0, LibraryApps.compareHomeGroup(true, true))
        assertEquals(0, LibraryApps.compareHomeGroup(false, false))
        val alphabet = Collator.getInstance(Locale.ENGLISH)
        assertTrue(
            LibraryApps.compareCatalog(true, "Zeta", "pkg.zeta", false, "Alpha", "pkg.alpha", alphabet) < 0
        )
        assertTrue(
            LibraryApps.compareCatalog(true, "Alpha", "pkg.alpha", true, "Zeta", "pkg.zeta", alphabet) < 0
        )
        assertTrue(
            LibraryApps.compareCatalog(false, "Alpha", "pkg.alpha", false, "Zeta", "pkg.zeta", alphabet) < 0
        )
    }

    @Test fun missingShortcutsComeBeforeHomeAppsEvenWhenTheHomeAppIsNewer() {
        val now = 100 * DAY
        assertTrue(LibraryApps.comparePriority(false, DAY, true, now, now) < 0)
        assertTrue(LibraryApps.comparePriority(true, now, false, DAY, now) > 0)
    }

    @Test fun recentMissingAppsComeFirstButOlderAppsAndHomeAppsUseLabelOrder() {
        val now = 100 * DAY
        assertTrue(LibraryApps.comparePriority(false, now, false, now - DAY, now) < 0)
        assertTrue(LibraryApps.comparePriority(false, now - DAY, false, DAY, now) < 0)
        assertEquals(0, LibraryApps.comparePriority(false, DAY, false, 2 * DAY, now))
        assertEquals(0, LibraryApps.comparePriority(true, now, true, DAY, now))
    }

    @Test fun recentMeansFirstInstalledWithinSevenDaysAndNotAnUnknownOrFutureDate() {
        val now = 100 * DAY
        assertTrue(LibraryApps.recent(now - 7 * DAY, now))
        assertFalse(LibraryApps.recent(now - 7 * DAY - 1, now))
        assertFalse(LibraryApps.recent(0L, now))
        assertFalse(LibraryApps.recent(now + 1, now))
    }

    @Test fun themeAndTvDefaultsStayInPlaceUntilTheOwnerChoosesAnApp() {
        assertTrue(LibraryApps.visible(true, false, false))
        assertFalse(LibraryApps.visible(true, true, false))
        assertFalse(LibraryApps.visible(false, false, false))
        assertTrue(LibraryApps.visible(false, false, true))
        assertTrue(LibraryApps.visible(true, true, true))
    }

    @Test fun undoingAnAdditionRestoresDefaultVisibilityAndKeepsOtherChoices() {
        val original = mutableSetOf("com.example.phone", "com.example.hidden")
        val next = LibraryApps.change(original, "com.example.phone", false)
        assertFalse("com.example.phone" in next)
        assertTrue("com.example.hidden" in next)
        assertTrue("com.example.phone" in original)
        assertFalse(LibraryApps.visible(false, false, "com.example.phone" in next))
    }

    @Test fun removingAnyHomeAppOverridesThemeDefaultsAndPreviousAdditions() {
        assertFalse(LibraryApps.visible(true, false, false, true))
        assertFalse(LibraryApps.visible(true, false, true, true))
        assertFalse(LibraryApps.visible(false, false, true, true))
        assertTrue(LibraryApps.visible(false, false, true, false))
        assertTrue(LibraryApps.visible(true, false, false, false))
    }

    @Test fun addingAdvancesPastCheckedAppsToTheNextMissingShortcut() {
        assertEquals(3, LibraryApps.nextFocus(1, 5) { it == 3 || it == 4 })
        assertEquals(0, LibraryApps.nextFocus(4, 5) { it == 0 || it == 2 })
    }

    @Test fun addingTheLastMissingShortcutKeepsANearbyCardInsteadOfJumpingToTheStart() {
        assertEquals(3, LibraryApps.nextFocus(2, 5) { false })
        assertEquals(3, LibraryApps.nextFocus(4, 5) { false })
        assertEquals(0, LibraryApps.nextFocus(0, 1) { fail("No other card to inspect"); true })
        assertEquals(-1, LibraryApps.nextFocus(0, 0) { fail("Empty catalogue"); true })
    }

    @Test fun staleFocusIsClampedAfterAnAppRemoval() {
        assertEquals(1, LibraryApps.nextFocus(9, 3) { it == 1 })
        assertEquals(1, LibraryApps.nextFocus(-1, 3) { it == 1 })
    }

    @Test fun choicesRoundTripInStableOrderIncludingAnEmptyList() {
        val apps = setOf("org.z.example", "com.a.example")
        assertEquals("com.a.example\norg.z.example\n", LibraryApps.encode(apps))
        assertEquals(apps, LibraryApps.decode(LibraryApps.encode(apps)))
        assertEquals(emptySet<String>(), LibraryApps.decode(""))
    }

    @Test fun duplicateAndMalformedRecordsAreRejected() {
        val badRecords = arrayOf(
            "com.example\ncom.example\n",
            "com..example\n",
            "com.example\n\n",
            "../file\n",
            "9bad.app\n",
            "com.example\ninvalid/name\n"
        )
        for (raw in badRecords) {
            try {
                LibraryApps.decode(raw)
                fail(raw)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun aFullListAllowsRemovalAndAnExistingChoiceButNotAnotherApp() {
        val apps = (0 until LibraryApps.MAX_ADDED).mapTo(HashSet()) { "com.example.app$it" }
        assertEquals(apps, LibraryApps.change(apps, "com.example.app0", true))
        assertEquals(LibraryApps.MAX_ADDED - 1, LibraryApps.change(apps, "com.example.app0", false).size)
        try {
            LibraryApps.change(apps, "com.example.extra", true)
            fail()
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(LibraryApps.MAX_ADDED, apps.size)
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}

class LibraryLoadsTest {
    @Test fun aRefreshDuringTheOpeningStillRevealsOnce() {
        val loads = LibraryLoads()
        val opening = loads.start(true)
        val refresh = loads.start(false) // a package changed before the opening's result came back
        assertFalse(loads.isLatest(opening))
        assertTrue(loads.isLatest(refresh))
        assertTrue(loads.takeReveal())
        assertFalse(loads.takeReveal())
    }

    @Test fun aRefreshOnItsOwnNeverReveals() {
        val loads = LibraryLoads()
        assertTrue(loads.isLatest(loads.start(false)))
        assertFalse(loads.takeReveal())
    }

    @Test fun anOpeningAfterARefreshRevealsWithItsOwnLoad() {
        val loads = LibraryLoads()
        val refresh = loads.start(false)
        val opening = loads.start(true)
        assertFalse(loads.isLatest(refresh))
        assertTrue(loads.isLatest(opening))
        assertTrue(loads.takeReveal())
    }

    @Test fun refreshesAfterTheRevealDoNotRevealAgain() {
        val loads = LibraryLoads()
        loads.start(true)
        assertTrue(loads.takeReveal())
        loads.start(false)
        assertFalse(loads.takeReveal())
    }
}

class SettingsDrawerNavigatorTest {
    @Test fun pushesSubpageAndPopsBackToRoot() {
        val state = SettingsDrawerNavigator.State()
        assertTrue(state.isAtRoot())
        assertEquals(SettingsDrawerNavigator.Page.ROOT, state.current())
        assertFalse(state.popToRoot())

        assertTrue(state.push(SettingsDrawerNavigator.Page.WALLPAPER))
        assertFalse(state.isAtRoot())
        assertEquals(SettingsDrawerNavigator.Page.WALLPAPER, state.current())
        assertEquals(SettingsDrawerNavigator.Page.WALLPAPER, state.lastDetail())

        // Duplicate push to same page is ignored.
        assertFalse(state.push(SettingsDrawerNavigator.Page.WALLPAPER))

        assertTrue(state.popToRoot())
        assertTrue(state.isAtRoot())
        assertEquals(SettingsDrawerNavigator.Page.ROOT, state.current())
        assertEquals(SettingsDrawerNavigator.Page.WALLPAPER, state.lastDetail())
    }

    @Test fun rejectsNullAndRootPush() {
        val state = SettingsDrawerNavigator.State()
        assertFalse(state.push(null))
        assertFalse(state.push(SettingsDrawerNavigator.Page.ROOT))
        assertTrue(state.isAtRoot())
    }
}

class DesktopBridgeTest {
    @After fun tearDown() {
        com.gathin.tvhome.core.DesktopBridge.resetForTests()
    }

    @Test fun notifiesRegisteredHostAndStopsAfterUnregister() {
        val calls = AtomicInteger()
        val host = com.gathin.tvhome.core.DesktopBridge.Host { calls.incrementAndGet() }

        com.gathin.tvhome.core.DesktopBridge.registerHost(host)
        com.gathin.tvhome.core.DesktopBridge.notifySettingsChanged()
        assertEquals(1, calls.get())

        com.gathin.tvhome.core.DesktopBridge.unregisterHost(host)
        com.gathin.tvhome.core.DesktopBridge.notifySettingsChanged()
        assertEquals(1, calls.get())
    }

    @Test fun unregisterDoesNotClearNewerHost() {
        val firstCalls = AtomicInteger()
        val secondCalls = AtomicInteger()
        val first = com.gathin.tvhome.core.DesktopBridge.Host { firstCalls.incrementAndGet() }
        val second = com.gathin.tvhome.core.DesktopBridge.Host { secondCalls.incrementAndGet() }

        com.gathin.tvhome.core.DesktopBridge.registerHost(first)
        com.gathin.tvhome.core.DesktopBridge.registerHost(second)
        com.gathin.tvhome.core.DesktopBridge.unregisterHost(first)

        com.gathin.tvhome.core.DesktopBridge.notifySettingsChanged()
        assertEquals(0, firstCalls.get())
        assertEquals(1, secondCalls.get())
    }

    @Test fun routesWallpaperRotateRequestWithUserInitiatedFlag() {
        assertFalse(com.gathin.tvhome.core.DesktopBridge.requestRotateWallpaper(userInitiated = true))
        val flags = ArrayList<Boolean>()
        com.gathin.tvhome.core.DesktopBridge.registerHost(object : com.gathin.tvhome.core.DesktopBridge.Host {
            override fun onLiveSettingsChanged() = Unit
            override fun onRotateWallpaperRequested(userInitiated: Boolean) { flags.add(userInitiated) }
        })
        assertTrue(com.gathin.tvhome.core.DesktopBridge.requestRotateWallpaper(userInitiated = true))
        assertTrue(com.gathin.tvhome.core.DesktopBridge.requestRotateWallpaper(userInitiated = false))
        assertEquals(listOf(true, false), flags)
    }

    @Test fun tracksOverlayOpenFlagAndNotifiesStateTransitions() {
        val events = ArrayList<Boolean>()
        com.gathin.tvhome.core.DesktopBridge.registerHost(object : com.gathin.tvhome.core.DesktopBridge.Host {
            override fun onLiveSettingsChanged() = Unit
            override fun onOverlayStateChanged(open: Boolean) { events.add(open) }
        })
        assertFalse(com.gathin.tvhome.core.DesktopBridge.isOverlayOpen())
        com.gathin.tvhome.core.DesktopBridge.acquireOverlay()
        com.gathin.tvhome.core.DesktopBridge.acquireOverlay()
        assertTrue(com.gathin.tvhome.core.DesktopBridge.isOverlayOpen())
        com.gathin.tvhome.core.DesktopBridge.releaseOverlay()
        assertTrue(com.gathin.tvhome.core.DesktopBridge.isOverlayOpen())
        com.gathin.tvhome.core.DesktopBridge.releaseOverlay()
        assertFalse(com.gathin.tvhome.core.DesktopBridge.isOverlayOpen())
        assertEquals(listOf(true, false), events)
    }
}
