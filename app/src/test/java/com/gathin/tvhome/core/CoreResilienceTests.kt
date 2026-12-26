package com.gathin.tvhome.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeModeGuardTest {
    @Test fun triggersSafeModeOnThirdCrashWithinWindow() {
        var s = SafeModeGuard.CrashState(0, 0L, false)
        s = SafeModeGuard.evaluateCrash(s, 10_000L)
        assertEquals(1, s.crashCount)
        assertFalse(s.safeModeActive)

        s = SafeModeGuard.evaluateCrash(s, 18_000L)
        assertEquals(2, s.crashCount)
        assertFalse(s.safeModeActive)

        s = SafeModeGuard.evaluateCrash(s, 25_000L)
        assertEquals(3, s.crashCount)
        assertTrue(s.safeModeActive)
    }

    @Test fun resetsStreakWhenPreviousCrashWindowExpired() {
        val prev = SafeModeGuard.CrashState(2, 10_000L, false)
        val next = SafeModeGuard.evaluateCrash(prev, 10_000L + SafeModeGuard.CRASH_WINDOW_MS + 1L)
        assertEquals(1, next.crashCount)
        assertFalse(next.safeModeActive)
    }

    @Test fun staysActiveOnceSafeModeTriggered() {
        val active = SafeModeGuard.CrashState(3, 1_000L, true)
        val later = SafeModeGuard.evaluateCrash(active, 500_000L)
        assertTrue(later.safeModeActive)
    }
}

class DeviceTierTest {
    @Test fun classifiesLowStandardAndHighHardwareCleanly() {
        assertEquals(DeviceTier.Tier.LOW, DeviceTier.classify(1024L, false, 4))
        assertEquals(DeviceTier.Tier.LOW, DeviceTier.classify(2048L, true, 4))
        assertEquals(DeviceTier.Tier.STANDARD, DeviceTier.classify(2048L, false, 4))
        assertEquals(DeviceTier.Tier.HIGH, DeviceTier.classify(4096L, false, 4))
        assertEquals(DeviceTier.Tier.STANDARD, DeviceTier.classify(4096L, false, 2))
    }
}

class UrlSafetyCleartextTest {
    @Test fun enforcesHttpsOnPublicHostsWhileAllowingPrivateLanHttp() {
        assertTrue(UrlSafety.isCleartextPermitted("https", isPrivateLan = false))
        assertTrue(UrlSafety.isCleartextPermitted("https", isPrivateLan = true))
        assertTrue(UrlSafety.isCleartextPermitted("http", isPrivateLan = true))
        assertFalse(UrlSafety.isCleartextPermitted("http", isPrivateLan = false))
        assertFalse(UrlSafety.isCleartextPermitted("ftp", isPrivateLan = true))
    }
}

class MemoryCleanerTest {
    @Test fun protectsCoreSystemSelfVpnAndPluginPackages() {
        val candidates = listOf(
            "com.gathin.tvhome",
            "com.android.systemui",
            "com.google.android.gms",
            "com.attempt.afusektv",
            "com.google.android.youtube.tv",
            "com.neilturner.aerialviews",
            "com.my.vpn",
            "com.attempt.afusektv" // duplicate
        )
        val protected = setOf("com.gathin.tvhome", "com.neilturner.aerialviews", "com.my.vpn")
        val targets = MemoryCleaner.filterKillablePackages(candidates, protected)
        assertEquals(listOf("com.attempt.afusektv", "com.google.android.youtube.tv"), targets)
    }

    @Test fun clampsFreedDeltaToZeroWhenMemDecreases() {
        val r = MemoryCleaner.CleanResult(
            before = MemoryCleaner.RamSnapshot(500, 900, 1980),
            after = MemoryCleaner.RamSnapshot(490, 960, 1980),
            targetedApps = 4
        )
        assertEquals(0L, r.kernelFreedMb)
        assertEquals(60L, r.androidFreedMb)
        assertEquals(60L, r.displayFreedMb)
    }
}
