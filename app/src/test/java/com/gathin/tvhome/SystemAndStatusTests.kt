package com.gathin.tvhome

import android.content.ComponentCallbacks2
import com.gathin.tvhome.core.AppExecutors
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestTaskExecutorTest {
    @Test fun replacesWaitingWorkWithoutInterruptingRunningWork() {
        val executor = LatestTaskExecutor("latest-test")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val value = AtomicInteger()
        try {
            executor.execute {
                started.countDown()
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                value.addAndGet(1)
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            executor.executeLatest { value.addAndGet(100) }
            executor.executeLatest {
                value.addAndGet(10)
                finished.countDown()
            }
            release.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertEquals(11, value.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun shuttingDownOneLaneDoesNotAffectSiblingLanesOnSharedPool() {
        val a = LatestTaskExecutor.on(AppExecutors.io())
        val b = LatestTaskExecutor.on(AppExecutors.io())
        a.shutdownNow()
        val done = CountDownLatch(1)
        b.executeLatest { done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        b.shutdownNow()
    }
}

class MemoryTrimPolicyTest {
    @Test fun ordinaryBackgroundTransitionKeepsWarmResources() {
        assertFalse(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, false))
        assertFalse(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, true))
    }

    @Test fun backgroundPressureReleasesResourcesOnlyWhenHomeIsStopped() {
        assertTrue(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, false))
        assertTrue(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, false))
        assertFalse(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, true))
        assertFalse(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, true))
    }

    @Test fun lowMemorySignalsReleaseResourcesWhenHomeIsStopped() {
        assertTrue(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, false))
        assertTrue(MemoryTrimPolicy.shouldRelease(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, false))
    }
}

class StatsTextTest {
    @Test fun preservesEnglishExactly() {
        val text = "CPU 8%  ·  Memory 1202 MB free  ·  Storage 0.8 GB free"
        assertEquals(text, StatsText.forLocale(text, Locale.ENGLISH))
    }

    @Test fun isolatesUnitsAndPercentAsWholeMeasurements() {
        val text = StatsText.forLocale("CPU 8%  ·  זיכרון 1202 MB פנוי  ·  אחסון 0.8 GB פנוי", Locale("he"))
        assertTrue(text.contains("\u200E\u202A8%\u202C\u200E"))
        assertTrue(text.contains("\u200E\u202A1202 MB\u202C\u200E"))
        assertTrue(text.contains("\u200E\u202A0.8 GB\u202C\u200E"))
        assertEquals(3, text.count { it == '\u202A' })
    }

    @Test fun supportsAbsentCpuAndLargeValues() {
        val text = StatsText.forLocale("זיכרון 123456 MB פנוי  ·  אחסון 100 GB פנוי", Locale("iw"))
        assertFalse(text.contains("CPU"))
        assertTrue(text.contains("\u200E\u202A123456 MB\u202C\u200E"))
        assertTrue(text.contains("\u200E\u202A100 GB\u202C\u200E"))
    }

    @Test fun keepsCapacityRatiosInOneDirectionRun() {
        val text = StatsText.forLocale("זיכרון 850/2850 MB פנוי  ·  אחסון 0.8/4.4 GB פנוי", Locale("he"))
        assertTrue(text.contains("\u200E\u202A850/2850 MB\u202C\u200E"))
        assertTrue(text.contains("\u200E\u202A0.8/4.4 GB\u202C\u200E"))
    }

    @Test fun preservesUpstreamSpacedUsedTotalAsOneRun() {
        val text = StatsText.forLocale("זיכרון 1853 / 2915 MB", Locale("he"))
        assertTrue(text.contains("\u200E\u202A1853 / 2915 MB\u202C\u200E"))
        assertEquals(1, text.count { it == '\u202A' })
    }
}

class SystemStatsMonitorTest {
    @Test fun parsesAggregateCpuStatLineCleanly() {
        val parsed = SystemStatsMonitor.parseProcStatCpuLine("cpu  100 10 40 800 20 15 15 0 0 0")
        assertArrayEquals(longArrayOf(1000L, 820L), parsed)
        val fourFields = SystemStatsMonitor.parseProcStatCpuLine("cpu\t50  25 25 900  ")
        assertArrayEquals(longArrayOf(1000L, 900L), fourFields)
    }

    @Test fun rejectsMalformedProcStatLines() {
        assertNull(SystemStatsMonitor.parseProcStatCpuLine(null))
        assertNull(SystemStatsMonitor.parseProcStatCpuLine("intr 123 456"))
        assertNull(SystemStatsMonitor.parseProcStatCpuLine("cpu 10 20"))
        assertNull(SystemStatsMonitor.parseProcStatCpuLine("cpu a b c d"))
    }

    @Test fun smoothsCpuWithExpectedWeighting() {
        assertEquals(40, SystemStatsMonitor.smoothCpu(-1, 40))
        assertEquals(36, SystemStatsMonitor.smoothCpu(20, 60))
    }

    @Test fun parsesProcStatBytesZeroAlloc() {
        val raw = "cpu  100 10 40 800 20 15 15 0 0 0\ncpu0 50 5 20 400 10 8 7\n".toByteArray(Charsets.US_ASCII)
        val out = LongArray(2)
        assertTrue(SystemStatsMonitor.parseProcStatCpuBytes(raw, raw.size, out))
        assertArrayEquals(longArrayOf(1000L, 820L), out)
        val bad = "intr 123 456\n".toByteArray(Charsets.US_ASCII)
        assertFalse(SystemStatsMonitor.parseProcStatCpuBytes(bad, bad.size, out))
    }
}

class VpnPillTest {
    @Test fun greenWhileAnyVpnIsUp() {
        assertEquals(VpnBadge.PILL_UP, VpnBadge.pillState(true, true))
        assertEquals(VpnBadge.PILL_UP, VpnBadge.pillState(true, false))
    }

    @Test fun redWhileTheInstalledVpnAppIsDown() {
        assertEquals(VpnBadge.PILL_OFF, VpnBadge.pillState(false, true))
    }

    @Test fun hiddenWithNoVpnAndNoInstalledVpnApp() {
        assertEquals(VpnBadge.PILL_HIDDEN, VpnBadge.pillState(false, false))
    }
}
