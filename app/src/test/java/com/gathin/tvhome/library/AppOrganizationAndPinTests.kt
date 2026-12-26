package com.gathin.tvhome.library

import com.gathin.tvhome.icons.AppCustomizationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppOrganizationTest {
    @Test fun classifiesMediaGamesToolsAndRespectsManualOverride() {
        assertEquals(AppOrganization.GROUP_MEDIA, AppOrganization.resolveGroup("com.google.android.youtube.tv", "YouTube", false, null))
        assertEquals(AppOrganization.GROUP_MEDIA, AppOrganization.resolveGroup("com.afusekt.tv", "AfuseKtV", false, null))
        assertEquals(AppOrganization.GROUP_GAMES, AppOrganization.resolveGroup("com.retroarch", "RetroArch", false, null))
        assertEquals(AppOrganization.GROUP_GAMES, AppOrganization.resolveGroup("com.example.fun", "Fun", true, null))
        assertEquals(AppOrganization.GROUP_TOOLS, AppOrganization.resolveGroup("com.android.tv.settings", "Settings", false, null))
        assertEquals("少儿", AppOrganization.resolveGroup("com.google.android.youtube.tv", "YouTube", false, "少儿"))
    }

    @Test fun extractsLatinAndChinesePinyinInitialsAndAcronyms() {
        assertEquals('Y', AppOrganization.initialOf("YouTube"))
        assertEquals('A', AppOrganization.initialOf("afusektv"))
        assertEquals('#', AppOrganization.initialOf("123 Player"))
        assertEquals('B', AppOrganization.initialOf("哔哩哔哩"))
        assertEquals('Y', AppOrganization.initialOf("优酷"))
        assertEquals('S', AppOrganization.initialOf("设置"))
        assertEquals("GPS", AppOrganization.initialsAcronym("Google Play Store"))
        assertEquals("BLBL", AppOrganization.initialsAcronym("哔哩哔哩"))
    }

    @Test fun filtersCombinedGroupInitialAndKeywordOrAcronym() {
        assertTrue(AppOrganization.matches("哔哩哔哩", "tv.danmaku.bili", "media", "media", 'B', "bl"))
        assertFalse(AppOrganization.matches("哔哩哔哩", "tv.danmaku.bili", "media", "games", null, ""))
        assertFalse(AppOrganization.matches("YouTube", "com.google.youtube", "media", "", 'A', ""))
        assertTrue(AppOrganization.matches("Google Play Store", "com.android.vending", "tools", "", null, "gps"))
    }
}

class AppPinLockTest {
    @Test fun validatesDirectionPinSequencesAndSaltedSha256Hashing() {
        assertTrue(AppPinLock.isValidSequence("UUDR"))
        assertTrue(AppPinLock.isValidSequence("LLLL"))
        assertFalse(AppPinLock.isValidSequence("UUD"))
        assertFalse(AppPinLock.isValidSequence("UUDR1"))
        assertFalse(AppPinLock.isValidSequence("1234"))

        val h1 = AppPinLock.hashPin("saltA", "UUDR")
        val h2 = AppPinLock.hashPin("saltA", "UUDR")
        val h3 = AppPinLock.hashPin("saltB", "UUDR")
        val h4 = AppPinLock.hashPin("saltA", "UDLR")
        assertEquals(64, h1.length)
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
        assertNotEquals(h1, h4)
    }

    @Test fun tracksGroupAndLockedInCustomizationIsEmpty() {
        val c = AppCustomizationManager.Customization()
        assertTrue(c.isEmpty())
        c.group = "影音"
        assertFalse(c.isEmpty())
        c.group = null
        c.locked = true
        assertFalse(c.isEmpty())
        c.locked = false
        assertTrue(c.isEmpty())
    }
}
