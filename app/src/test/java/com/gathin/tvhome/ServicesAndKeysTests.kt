package com.gathin.tvhome

import com.gathin.tvhome.platform.RemoteKeys
import android.accessibilityservice.AccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BootHomeTest {
    @Test fun aNewBootCanOpenHomeEarly() {
        assertTrue(BootHome.due(204, 203, 15_000L))
        assertTrue(BootHome.due(1, -1, 0L))
    }

    @Test fun lateBroadcastOrServiceRebindCannotInterruptAnAppAfterHomeWasShown() {
        assertFalse(BootHome.due(204, 204, 30_000L))
    }

    @Test fun enablingTheHelperLaterDoesNotPullTheUserHome() {
        assertFalse(BootHome.due(204, 203, BootHome.WINDOW_MS))
        assertFalse(BootHome.due(204, -1, 3_600_000L))
    }

    @Test fun unknownBootAndInvalidUptimeDoNotLaunch() {
        assertFalse(BootHome.due(-1, -1, 15_000L))
        assertFalse(BootHome.due(-1, 204, 15_000L))
        assertFalse(BootHome.due(204, 203, -1L))
    }
}

class DefaultHomeTest {
    @Test fun googleTvPriorityCannotSilentlyOverrideTheUsersHomeChoice() {
        assertEquals(GOOGLE, DefaultHome.redirectPackage(true, AURA, GOOGLE))
    }

    @Test fun choosingAnotherLauncherDisablesAutomaticRedirection() {
        assertEquals("", DefaultHome.redirectPackage(false, AURA, GOOGLE))
    }

    @Test fun directHomeNeedsNoRedirectAndNeverLoops() {
        assertEquals("", DefaultHome.redirectPackage(true, AURA, AURA))
    }

    @Test fun systemChooserAndMissingHandlersAreNeverRedirected() {
        assertEquals("", DefaultHome.redirectPackage(true, AURA, "android"))
        assertEquals("", DefaultHome.redirectPackage(true, AURA, ""))
    }

    private companion object {
        const val AURA = "com.gathin.tvhome"
        const val GOOGLE = "com.google.android.apps.tv.launcherx"
    }
}

class GamepadPassthroughTest {
    // Sources as dumpsys input reports them on a TCL G07.
    @Test fun xboxControllerIsAGamepad() {
        assertTrue(GamepadPassthrough.isGamepad(0x01000511))
    }

    @Test fun voiceRemoteWithJoystickIsNot() {
        assertFalse(GamepadPassthrough.isGamepad(0x01000311))
    }

    @Test fun virtualSearchKeyboardIsNot() {
        assertFalse(GamepadPassthrough.isGamepad(0x00000701))
    }

    @Test fun keypadIsNot() {
        assertFalse(GamepadPassthrough.isGamepad(0x00000101))
    }
}

class HomeKeyServiceTest {
    @Test fun aTapIsAShortPress() {
        assertTrue(HomeKeyService.isShortPress(1_000L, 1_120L, 400L))
    }

    @Test fun holdingPastTheTimeoutIsALongPress() {
        assertFalse(HomeKeyService.isShortPress(1_000L, 1_400L, 400L))
        assertFalse(HomeKeyService.isShortPress(1_000L, 3_000L, 400L))
    }

    @Test fun firstBindOfANewBootProbes() {
        assertTrue(HomeKeyService.firstBindAfterBoot(12, 11, SOON))
        assertTrue(HomeKeyService.firstBindAfterBoot(1, -1, SOON))
    }

    @Test fun aRebindInTheSameBootDoesNot() {
        assertFalse(HomeKeyService.firstBindAfterBoot(12, 12, SOON))
    }

    @Test fun aBindLongAfterBootDoesNot() {
        assertFalse(HomeKeyService.firstBindAfterBoot(12, 11, HomeKeyService.BOOT_WINDOW_MS))
    }

    @Test fun noBootCountMeansNoProbe() {
        assertFalse(HomeKeyService.firstBindAfterBoot(-1, -1, SOON))
    }

    @Test fun liveTvBeforeAnyKeyGoesHome() {
        assertTrue(HomeKeyService.powerOnRedirect(TV, TV, SOON, HomeKeyService.BOOT_WINDOW_MS))
    }

    @Test fun otherAppsAndInputsAreLeftAlone() {
        assertFalse(HomeKeyService.powerOnRedirect(TV, "com.netflix.ninja", SOON, HomeKeyService.BOOT_WINDOW_MS))
        assertFalse(HomeKeyService.powerOnRedirect(TV, null, SOON, HomeKeyService.BOOT_WINDOW_MS))
    }

    @Test fun afterAKeyOrTheWindowLiveTvStays() {
        assertFalse(HomeKeyService.powerOnRedirect(TV, TV, SOON, 0L))
        assertFalse(HomeKeyService.powerOnRedirect(TV, TV, HomeKeyService.BOOT_WINDOW_MS, HomeKeyService.BOOT_WINDOW_MS))
    }

    @Test fun offMeansNothing() {
        assertFalse(HomeKeyService.powerOnRedirect("", TV, SOON, HomeKeyService.BOOT_WINDOW_MS))
    }

    @Test fun alwaysGoesHomeAfterScreenOnUntilAKey() {
        assertTrue(HomeKeyService.stillArmed(SOON, SOON + HomeKeyService.SCREEN_ON_WINDOW_MS))
        assertFalse(HomeKeyService.stillArmed(SOON, 0L))
    }

    private companion object {
        const val SOON = 45_000L
        const val TV = "com.mediatek.wwtv.tvcenter"
    }
}

class OpenOnStartTest {
    @Test fun firstHomeOfANewBootOpensTheApp() {
        assertTrue(OpenOnStart.due(12, 11, YOUTUBE, SELF))
        assertTrue(OpenOnStart.due(0, -1, YOUTUBE, SELF))
    }

    @Test fun laterHomeOfTheSameBootStaysHome() {
        assertFalse(OpenOnStart.due(12, 12, YOUTUBE, SELF))
    }

    @Test fun unknownBootCountStaysHome() {
        assertFalse(OpenOnStart.due(-1, -1, YOUTUBE, SELF))
    }

    @Test fun offStaysHome() {
        assertFalse(OpenOnStart.due(12, 11, "", SELF))
        assertFalse(OpenOnStart.due(12, 11, null, SELF))
    }

    @Test fun theLauncherItselfIsNeverOpened() {
        assertFalse(OpenOnStart.due(12, 11, SELF, SELF))
    }

    private companion object {
        const val SELF = "com.gathin.tvhome"
        const val YOUTUBE = "com.google.android.youtube.tv"
    }
}

class RemoteKeysTest {
    // Key names resolved by a stand-in: android.view.KeyEvent isn't available in JVM tests.
    private fun keyCode(name: String): Int = when (name) {
        "KEYCODE_BUTTON_3" -> 190
        "KEYCODE_BUTTON_8" -> 195
        else -> 0
    }

    private fun parse(vararg entries: String): Map<Int, String> =
        RemoteKeys.parseAppKeys(entries.asList()) { keyCode(it) }

    private fun parseHold(vararg entries: String): Map<Int, String> =
        RemoteKeys.parseHoldAppKeys(entries.asList()) { keyCode(it) }

    @Test fun inFrontMatchesTheTargetsPackageOnly() {
        assertTrue(RemoteKeys.inFront("com.vt.tv.tvcenter", "com.vt.tv.tvcenter"))
        assertTrue(RemoteKeys.inFront("io.github.maxhayim.brightness/.QuickActivity", "io.github.maxhayim.brightness"))
        assertFalse(RemoteKeys.inFront("com.vt.tv.tvcenter", "com.gathin.tvhome"))
        assertFalse(RemoteKeys.inFront("com.vt.tv.tvcenter", ""))
        assertFalse(RemoteKeys.inFront(null, "com.vt.tv.tvcenter"))
        assertFalse(RemoteKeys.inFront("input:com.vt.source.external/.HdmiInputService/HW2", "com.vt.source.external"))
    }

    @Test fun frontEntriesAreReadApartFromTheRest() {
        val entries = listOf(
            "172:com.vt.tv.tvcenter",
            "front:172:guide:com.vt.tv.tvcenter",
            "front:scan:490:com.wbd.hbomax",
            "hold:172:a.b"
        )
        assertEquals("com.vt.tv.tvcenter", RemoteKeys.parseAppKeys(entries) { keyCode(it) }[172])
        val front = RemoteKeys.parseFrontAppKeys(entries) { keyCode(it) }
        assertEquals(1, front.size)
        assertEquals("guide:com.vt.tv.tvcenter", front[172])
        assertEquals("com.wbd.hbomax", RemoteKeys.parseFrontAppScancodes(entries)[490])
        assertTrue(RemoteKeys.parseAppScancodes(entries).isEmpty())
    }

    @Test fun guideTargetNamesItsPackage() {
        assertEquals("com.vt.tv.tvcenter", RemoteKeys.guidePackage("guide:com.vt.tv.tvcenter"))
        assertNull(RemoteKeys.guidePackage("guide:"))
        assertNull(RemoteKeys.guidePackage("com.vt.tv.tvcenter"))
        assertNull(RemoteKeys.guidePackage(null))
    }

    @Test fun keyNamesWorkLikeNumbers() {
        val keys = parse("KEYCODE_BUTTON_3:com.google.android.youtube.tv", "KEYCODE_NOT_A_KEY:a.b")
        assertEquals(1, keys.size)
        assertEquals("com.google.android.youtube.tv", keys[190])
    }

    @Test fun keycodeAndPackage() {
        val keys = parse("190:com.google.android.youtube.tv", " 193 : com.netflix.ninja ")
        assertEquals(2, keys.size)
        assertEquals("com.google.android.youtube.tv", keys[190])
        assertEquals("com.netflix.ninja", keys[193])
    }

    @Test fun badEntriesAreSkipped() {
        val keys = parse("com.google.android.youtube.tv", "youtube:com.google.android.youtube.tv", "190:", "")
        assertTrue(keys.isEmpty())
    }

    @Test fun theLastEntryForAKeycodeWins() {
        val keys = parse("190:a.b", "190:c.d")
        assertEquals("c.d", keys[190])
    }

    @Test fun scancodeEntries() {
        val entries = listOf(
            "scan:490:com.wbd.hbomax",
            " scan : 491 : a.b ",
            "scan:x:a.b",
            "scan:12:",
            "190:c.d",
            "scan:491:e.f"
        )
        val scans = RemoteKeys.parseAppScancodes(entries)
        assertEquals(2, scans.size)
        assertEquals("com.wbd.hbomax", scans[490])
        assertEquals("e.f", scans[491])
        // and the keycode parser leaves scancode entries alone
        assertEquals(1, parse(*entries.toTypedArray()).size)
    }

    @Test fun inputTargets() {
        val hdmi = "com.tcl.tvinput/.passthroughinput.TvPassThroughService/HW1413743104"
        val keys = parse("4062:input:$hdmi")
        assertEquals(hdmi, RemoteKeys.inputId(keys[4062]))
        assertEquals(hdmi, RemoteKeys.inputId(RemoteKeys.parseAppScancodes(listOf("scan:586:input:$hdmi"))[586]))
        assertNull(RemoteKeys.inputId("com.netflix.ninja"))
        assertNull(RemoteKeys.inputId("input: "))
    }

    @Test fun holdEntriesGetTheirOwnMap() {
        val holds = parseHold(
            "hold:KEYCODE_BUTTON_8:org.xbmc.kodi",
            " hold:190:a.b ",
            "hold:KEYCODE_NOT_A_KEY:x.y",
            "hold:195:",
            "190:c.d",
            "hold:scan:490:d.e",
            "hold:"
        )
        assertEquals(2, holds.size)
        assertEquals("org.xbmc.kodi", holds[195])
        assertEquals("a.b", holds[190])
        // the normal parser leaves hold entries alone
        assertTrue(parse("hold:190:a.b").isEmpty())
    }

    @Test fun holdScancodeEntries() {
        val scans = RemoteKeys.parseHoldAppScancodes(
            listOf("hold:scan:490:com.wbd.hbomax", "hold:scan:491:", "hold:190:a.b", "scan:492:c.d")
        )
        assertEquals(1, scans.size)
        assertEquals("com.wbd.hbomax", scans[490])
    }

    @Test fun holdTimePicksTheHoldApp() {
        assertEquals("hold.app", RemoteKeys.target("app", "hold.app", RemoteKeys.HOLD_MS))
        assertEquals("hold.app", RemoteKeys.target("app", "hold.app", 5000L))
        assertEquals("app", RemoteKeys.target("app", "hold.app", RemoteKeys.HOLD_MS - 1))
        assertEquals("app", RemoteKeys.target("app", null, 5000L))
        assertNull(RemoteKeys.target(null, "hold.app", 0L))
    }

    @Test fun inputsTargetKeptForAScancode() {
        val scans = RemoteKeys.parseAppScancodes(listOf("scan:365:inputs"))
        assertEquals(RemoteKeys.INPUTS, scans[365])
        assertNull(RemoteKeys.inputId(RemoteKeys.INPUTS))
    }

    @Test fun actionWordsAreTargets() {
        val keys = parse("190:mute", "KEYCODE_BUTTON_8:screensaver")
        assertEquals("mute", keys[190])
        assertEquals("screensaver", keys[195])
        assertEquals("sleep", parseHold("hold:190:sleep")[190])
        for (word in arrayOf("back", "home", "recents", "mute", "sleep", "screensaver", "settings", "wifi")) {
            assertTrue(word, RemoteKeys.isAction(word))
        }
        assertFalse(RemoteKeys.isAction("com.netflix.ninja"))
        assertFalse(RemoteKeys.isAction("input:com.tcl.tvinput/.passthroughinput.TvPassThroughService/HW1"))
        assertFalse(RemoteKeys.isAction("Mute"))
    }

    @Test fun globalActions() {
        assertEquals(AccessibilityService.GLOBAL_ACTION_BACK, RemoteKeys.globalAction("back", 26))
        assertEquals(AccessibilityService.GLOBAL_ACTION_HOME, RemoteKeys.globalAction("home", 26))
        assertEquals(AccessibilityService.GLOBAL_ACTION_RECENTS, RemoteKeys.globalAction("recents", 26))
        assertEquals(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, RemoteKeys.globalAction("sleep", 28))
        // No lock-screen action before Android 9: the key is consumed and nothing happens.
        assertEquals(0, RemoteKeys.globalAction("sleep", 27))
        assertEquals(0, RemoteKeys.globalAction("mute", 34))
        assertEquals(0, RemoteKeys.globalAction("com.netflix.ninja", 34))
    }

    @Test fun anInputTargetIsNotAnActivity() {
        // Its id has slashes, but it must reach the passthrough branch, not ComponentName.unflattenFromString().
        assertFalse(RemoteKeys.isActivity("input:com.tcl.tvinput/.passthroughinput.TvPassThroughService/HW1413744640"))
        assertTrue(RemoteKeys.isActivity("io.github.maxhayim.brightness/.QuickActivity"))
        assertFalse(RemoteKeys.isActivity("com.netflix.ninja"))
        assertFalse(RemoteKeys.isActivity("/.QuickActivity"))
        assertFalse(RemoteKeys.isActivity(null))
    }

    /** Presses with a timer the test runs by hand, and the targets they open. */
    private class Remote {
        val holds = mutableListOf<Runnable>()
        val opened = mutableListOf<String?>()
        val presses = RemoteKeys.Presses(object : RemoteKeys.Presses.Timer {
            override fun post(hold: Runnable, delayMs: Long) { holds.add(hold) }
            override fun cancel(hold: Runnable) { holds.remove(hold) }
        })

        fun down(button: String, at: Long, holdApp: String?) {
            presses.down(button, at, 0, holdApp) { opened.add(it) }
        }

        fun up(button: String, at: Long, downTime: Long, app: String?, holdApp: String?) {
            presses.up(button, at, downTime, false, app, holdApp) { opened.add(it) }
        }

        /** HOLD_MS has passed: every hold still pending fires. */
        fun holdTimeout() {
            for (hold in holds.toList()) hold.run()
            holds.clear()
        }
    }

    @Test fun chordedKeysKeepTheirOwnHold() {
        val remote = Remote()
        remote.down("1:190:0", 1000L, "a.hold")
        remote.down("1:191:0", 1100L, "b.hold")
        // A is released reporting B's down time; it is still A's tap, and only A's hold is cancelled.
        remote.up("1:190:0", 1200L, 1100L, "a.tap", "a.hold")
        remote.holdTimeout()
        remote.up("1:191:0", 1700L, 1100L, "b.tap", "b.hold")
        assertEquals(listOf("a.tap", "b.hold"), remote.opened)
    }

    @Test fun holdsOnTwoDevicesStayApart() {
        val remote = Remote()
        remote.down("1:190:0", 1000L, "hold")
        remote.holdTimeout()
        remote.down("2:190:0", 1000L, "hold")
        remote.holdTimeout()
        remote.up("1:190:0", 1800L, 1000L, "tap", "hold")
        remote.up("2:190:0", 1900L, 1000L, "tap", "hold")
        assertEquals(listOf("hold", "hold"), remote.opened)
    }

    @Test fun bothServicesAnswerEachPressOnce() {
        val remote = Remote()
        // A tap, each event delivered to both services, in either order.
        remote.down("1:190:0", 1000L, "hold")
        remote.down("1:190:0", 1000L, "hold")
        remote.up("1:190:0", 1100L, 1000L, "tap", "hold")
        remote.up("1:190:0", 1100L, 1000L, "tap", "hold")
        // A hold, with the second service's DOWN arriving after the hold fired.
        remote.down("1:190:0", 2000L, "hold")
        remote.holdTimeout()
        remote.down("1:190:0", 2000L, "hold")
        remote.up("1:190:0", 2800L, 2000L, "tap", "hold")
        remote.up("1:190:0", 2800L, 2000L, "tap", "hold")
        assertEquals(listOf("tap", "hold"), remote.opened)
        assertTrue(remote.holds.isEmpty())
    }

    @Test fun aCanceledUpOpensNothingAndDropsTheHold() {
        val remote = Remote()
        remote.down("1:190:0", 1000L, "hold")
        remote.presses.up("1:190:0", 1200L, 1000L, true, "tap", "hold") { remote.opened.add(it) }
        remote.holdTimeout()
        assertTrue(remote.opened.isEmpty())
    }

    @Test fun anUpWithoutItsDownUsesTheEventsDownTime() {
        val remote = Remote()
        remote.up("1:190:0", 1100L, 1000L, "tap", "hold")
        remote.up("1:191:0", 1700L, 1000L, "tap", "hold")
        assertEquals(listOf("tap", "hold"), remote.opened)
    }
}

class VolumeKeysTest {
    @Test fun volumeUpAndDownAreHandled() {
        assertEquals(ADJUST_RAISE, VolumeKeys.direction(KEYCODE_VOLUME_UP))
        assertEquals(ADJUST_LOWER, VolumeKeys.direction(KEYCODE_VOLUME_DOWN))
    }

    @Test fun otherKeysPassThrough() {
        // Mute is one press with nothing to repeat, and the firmware did not double it.
        assertEquals(0, VolumeKeys.direction(KEYCODE_VOLUME_MUTE))
        assertEquals(0, VolumeKeys.direction(KEYCODE_DPAD_UP))
    }

    @Test fun onlyTheFirstDownAndTheUpChangeThePress() {
        assertTrue(VolumeKeys.changesPress(ACTION_DOWN, 0))
        assertTrue(VolumeKeys.changesPress(ACTION_UP, 0))
        // A remote that sends its own repeats must not restart the 500 ms delay on every one.
        assertFalse(VolumeKeys.changesPress(ACTION_DOWN, 1))
        assertFalse(VolumeKeys.changesPress(ACTION_DOWN, 12))
    }

    private companion object {
        // Android's values, written out: android.view.KeyEvent and AudioManager aren't available in JVM tests.
        const val KEYCODE_VOLUME_UP = 24
        const val KEYCODE_VOLUME_DOWN = 25
        const val KEYCODE_VOLUME_MUTE = 164
        const val KEYCODE_DPAD_UP = 19
        const val ADJUST_RAISE = 1
        const val ADJUST_LOWER = -1
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
    }
}
