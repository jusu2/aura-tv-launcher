package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.MediaLimits
import com.gathin.tvhome.wallpaper.MediaUrl
import com.gathin.tvhome.wallpaper.VideoPrepareState
import com.gathin.tvhome.wallpaper.VideoResumePoint
import com.gathin.tvhome.wallpaper.WallpaperCache
import com.gathin.tvhome.wallpaper.WallpaperSize
import com.gathin.tvhome.wallpaper.LocalVideoWallpaperManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class LocalVideoWallpaperManagerTest {

    private fun writeDummy(dir: File, name: String, bytes: Int, modifiedMs: Long): File =
        File(dir, name).apply {
            writeBytes(ByteArray(bytes))
            assertTrue(setLastModified(modifiedMs))
        }

    @Test
    fun cachedFileNameIsDeterministicAndPreservesVideoExtension() {
        val a = LocalVideoWallpaperManager.cachedFileName("https://cdn.example.com/clips/sunset.mov?token=123")
        val b = LocalVideoWallpaperManager.cachedFileName("https://cdn.example.com/clips/sunset.mov?token=123")
        val c = LocalVideoWallpaperManager.cachedFileName("https://cdn.example.com/clips/beach.mp4")
        val d = LocalVideoWallpaperManager.cachedFileName("https://cdn.example.com/clips/no_ext")
        assertEquals(a, b)
        assertTrue(a.startsWith(LocalVideoWallpaperManager.CACHE_PREFIX))
        assertTrue(a.endsWith(".mov"))
        assertTrue(c.endsWith(".mp4"))
        assertTrue(d.endsWith(".mp4"))
        assertNotEquals(a, c)
    }

    @Test
    fun canFitRespectsQuotaSingleCapAndReserveFloor() {
        val mb = 1024L * 1024L
        val maxCache = 200L * mb
        val reserve = 250L * mb
        // 800 MB free with 0 managed -> fits 35 MB easily
        assertTrue(LocalVideoWallpaperManager.canFit(35L * mb, 0L, 800L * mb, maxCache, reserve))
        // Over 120 MB single-video cap -> rejected
        assertFalse(LocalVideoWallpaperManager.canFit(125L * mb, 0L, 800L * mb, maxCache, reserve))
        // Free would drop below 250 MB (even accounting for evictable 40 MB) -> rejected
        assertFalse(LocalVideoWallpaperManager.canFit(45L * mb, 40L * mb, 240L * mb, maxCache, reserve))
        // Evicting 40 MB + 260 MB usable = 300 MB; 300 - 45 = 255 MB >= 250 MB -> accepted
        assertTrue(LocalVideoWallpaperManager.canFit(45L * mb, 40L * mb, 260L * mb, maxCache, reserve))
    }

    @Test
    fun evictToMakeRoomDeletesOldestManagedOnlyAndKeepsUserFiles() {
        val dir = Files.createTempDirectory("local-video-test").toFile()
        try {
            val oldVid = writeDummy(dir, "aura_vid_111111.mp4", 60, 1_000L)
            val midVid = writeDummy(dir, "aura_vid_222222.mov", 60, 2_000L)
            val keepVid = writeDummy(dir, "aura_vid_333333.mp4", 60, 500L)
            val staleTmp = writeDummy(dir, "dl_partial.tmp", 20, 3_000L)
            val userPhoto = writeDummy(dir, "family_trip.jpg", 80, 100L)
            val userVideo = writeDummy(dir, "my_aerial.mp4", 80, 100L)

            val freed = LocalVideoWallpaperManager.evictToMakeRoom(
                dir, 80L, keepVid, 200L, 0L, 1_000L
            )

            assertEquals(80L, freed) // staleTmp (20) + oldVid (60)
            assertFalse(staleTmp.exists())
            assertFalse(oldVid.exists())
            assertTrue(midVid.exists())
            assertTrue(keepVid.exists())
            assertTrue(userPhoto.exists())
            assertTrue(userVideo.exists())

            val stats = LocalVideoWallpaperManager.inspect(dir, 500L)
            assertEquals(2, stats.managedCount)
            assertEquals(120L, stats.managedBytes)
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test
    fun curatedPresetsAreUniqueHttpsAndStarterPackFitsCap() {
        assertTrue(LocalVideoWallpaperManager.PRESETS.size >= 6)
        val ids = HashSet<String>()
        var starterMb = 0
        LocalVideoWallpaperManager.PRESETS.forEachIndexed { i, p ->
            assertTrue("Duplicate preset id: ${p.id}", ids.add(p.id))
            assertTrue(p.url.startsWith("https://"))
            assertTrue(p.approxMb in 1..100)
            if (i < 3) starterMb += p.approxMb
        }
        assertTrue("Starter pack too heavy: $starterMb", starterMb <= 60)
    }
}

class MediaLimitsTest {
    @Test
    fun allowsExactlyTheLimit() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val out = ByteArrayOutputStream()
        assertEquals(4L, MediaLimits.copy(ByteArrayInputStream(bytes), out, 4L))
        assertArrayEquals(bytes, out.toByteArray())
    }

    @Test
    fun rejectsOversizedResponses() {
        val out = ByteArrayOutputStream()
        try {
            MediaLimits.copy(ByteArrayInputStream(ByteArray(10)), out, 9L)
            fail("oversized content accepted")
        } catch (_: IOException) {
            assertTrue(out.size() <= 9)
        }
    }

    @Test
    fun emptyResponseRemainsEmpty() {
        assertEquals(0L, MediaLimits.copy(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream(), 1L))
    }
}

class MediaUrlTest {
    @Test
    fun recognizesVideoWithQueryAndUppercaseExtension() {
        assertTrue(MediaUrl.isVideo("https://example.org/VIDEO.MP4?token=abc"))
        assertTrue(MediaUrl.isVideo("https://example.org/video.webm"))
    }

    @Test
    fun rejectsImagesAndMalformedUrls() {
        assertFalse(MediaUrl.isVideo("https://example.org/photo.jpg?name=movie.mp4"))
        assertFalse(MediaUrl.isVideo("not a valid URI"))
    }

    @Test
    fun classifiesLocalFilesImagesAndExtensionsFromSingleSourceOfTruth() {
        assertTrue(MediaUrl.isVideoFile(File("/wallpapers/aerial.MOV")))
        assertFalse(MediaUrl.isVideoFile(File("/wallpapers/aerial.mp4.tmp")))
        assertFalse(MediaUrl.isVideoFile(File("/wallpapers/photo.webp")))
        assertTrue(MediaUrl.isImageName("Bing_UHD.JPG"))
        assertFalse(MediaUrl.isImageName("clip.mp4"))
        assertEquals(".mov", MediaUrl.videoExtensionOf("https://cdn.example.com/a.MOV?x=1"))
        assertEquals(".webm", MediaUrl.videoExtensionOf("https://cdn.example.com/a.webm"))
        assertEquals(".mp4", MediaUrl.videoExtensionOf("https://cdn.example.com/no_ext"))
    }
}

class VideoPrepareStateTest {
    @Test
    fun onlyLatestSourceCanFinish() {
        val state = VideoPrepareState()
        val slow = state.begin()
        val latest = state.begin()
        assertFalse(state.finish(slow))
        assertTrue(state.pending())
        assertTrue(state.finish(latest))
        assertFalse(state.pending())
        assertTrue(state.current(latest))
        assertFalse(state.finish(latest))
    }

    @Test
    fun stoppingInvalidatesAnInFlightPreparation() {
        val state = VideoPrepareState()
        val request = state.begin()
        state.cancel()
        assertFalse(state.pending())
        assertFalse(state.finish(request))
        assertTrue(state.finish(state.begin()))
    }

    @Test
    fun lateBackgroundReleaseCannotCancelANewSource() {
        val state = VideoPrepareState()
        val old = state.begin()
        state.finish(old)
        val next = state.begin()
        assertFalse(state.cancelIfCurrent(old))
        assertTrue(state.pending())
        assertTrue(state.finish(next))
    }

    @Test
    fun releasingCurrentDecoderInvalidatesItsCallbacks() {
        val state = VideoPrepareState()
        val request = state.begin()
        assertTrue(state.cancelIfCurrent(request))
        assertFalse(state.current(request))
        assertFalse(state.pending())
        assertTrue(state.current(request + 1))
        assertFalse(state.cancelIfCurrent(request))
        assertTrue(state.finish(state.begin()))
    }
}

class VideoResumePointTest {
    @Test
    fun sameVideoResumesOnlyOnce() {
        val point = VideoResumePoint()
        point.remember("video-a", 12345L)
        assertEquals(12345L, point.take("video-a"))
        assertEquals(0L, point.take("video-a"))
    }

    @Test
    fun newVideoDiscardsOldPosition() {
        val point = VideoResumePoint()
        point.remember("video-a", 12345L)
        assertEquals(0L, point.take("video-b"))
        assertEquals(0L, point.take("video-a"))
    }

    @Test
    fun invalidPositionStartsAtBeginning() {
        val point = VideoResumePoint()
        point.remember("video-a", -1L)
        assertEquals(0L, point.take("video-a"))
    }

    @Test
    fun explicitNewPlaybackClearsResumePosition() {
        val point = VideoResumePoint()
        point.remember("video-a", 12345L)
        point.clear()
        assertEquals(0L, point.take("video-a"))
        assertEquals(0L, point.take(null))
    }
}

class WallpaperCacheTest {
    @Test
    fun evictsOlderFilesAndKeepsCurrentWallpaper() {
        val dir = Files.createTempDirectory("wallpaper-cache-test").toFile()
        val old = File(dir, "old.jpg")
        val current = File(dir, "current.jpg")
        try {
            old.writeBytes(ByteArray(10))
            current.writeBytes(ByteArray(10))
            assertTrue(old.setLastModified(1L))
            WallpaperCache.trim(dir, current, 10L)
            assertFalse(old.exists())
            assertTrue(current.exists())
        } finally {
            old.delete()
            current.delete()
            dir.delete()
        }
    }
}

class WallpaperSizeTest {
    @Test
    fun veryWidePictureIsRefused() {
        assertFalse(WallpaperSize.accepted(65535, 2159))
    }

    @Test
    fun fourKPictureIsAccepted() {
        assertTrue(WallpaperSize.accepted(3840, 2160))
        assertTrue(WallpaperSize.accepted(1920, 1080))
    }

    @Test
    fun unreadablePictureIsRefused() {
        assertFalse(WallpaperSize.accepted(-1, -1))
        assertFalse(WallpaperSize.accepted(0, 1080))
    }

    @Test
    fun fourKOn1080pSamplesByTwo() {
        assertEquals(2, WallpaperSize.sampleSize(3840, 2160, 1920, 1080))
        assertNull(WallpaperSize.coverScale(1920, 1080, 1920, 1080))
    }

    @Test
    fun photoBetweenSampleSizesIsScaledToTheScreen() {
        // 3000x2000 keeps sample size 1; the cover is limited by the width, so it decodes 1920 wide.
        assertEquals(1, WallpaperSize.sampleSize(3000, 2000, 1920, 1080))
        assertArrayEquals(intArrayOf(3000, 1920), WallpaperSize.coverScale(3000, 2000, 1920, 1080))
    }

    @Test
    fun widePictureIsScaledByItsHeight() {
        assertArrayEquals(intArrayOf(2000, 1080), WallpaperSize.coverScale(4000, 2000, 1920, 1080))
    }

    @Test
    fun smallPictureIsNotScaled() {
        assertEquals(1, WallpaperSize.sampleSize(1280, 720, 1920, 1080))
        assertNull(WallpaperSize.coverScale(1280, 720, 1920, 1080))
    }

    @Test
    fun aPhoneSizedPhotoIsAcceptedOnceSampledDown() {
        val s = WallpaperSize.sampleSize(4032, 3024, 1920, 1080)
        assertTrue(WallpaperSize.accepted(4032 / s, 3024 / s))
        val t = WallpaperSize.sampleSize(65535, 2159, 1920, 1080)
        assertFalse(WallpaperSize.accepted(65535 / t, 2159 / t))
    }
}

class RustCoreFallbackTest {
    @Test
    fun desktopJvmGracefullyReportsUnavailableWithoutCrash() {
        assertFalse(RustCore.available)
        assertFalse(RustCore.sampleSystemStats("/data", false, LongArray(5)))
    }
}
