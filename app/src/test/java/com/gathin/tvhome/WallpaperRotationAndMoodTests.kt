package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.MediaUrl
import com.gathin.tvhome.wallpaper.WallpaperCarousel
import com.gathin.tvhome.wallpaper.WallpaperPolicy
import com.gathin.tvhome.wallpaper.WallpaperRequests
import com.gathin.tvhome.wallpaper.PluginWallpaperManager
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import com.gathin.tvhome.wallpaper.WallpaperCaptions
import com.gathin.tvhome.wallpaper.WallpaperMood
import com.gathin.tvhome.wallpaper.WallpaperRotation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random

class WallpaperCaptionsTest {

    @Test
    fun readsFilenameTabName() {
        val names = WallpaperCaptions.parse(
            listOf(
                "001.jpg\tRed Spider Nebula · Hubble",
                "002.jpg\t  Falcon 9 at sunset  "
            )
        )
        assertEquals("Red Spider Nebula · Hubble", names["001.jpg"])
        assertEquals("Falcon 9 at sunset", names["002.jpg"])
    }

    @Test
    fun skipsCommentsBlankAndMalformedLines() {
        val names = WallpaperCaptions.parse(
            listOf(
                "# captions for the collection",
                "",
                "   ",
                "no-tab-here.jpg Dusk",
                "\tno file",
                "003.jpg\t",
                null
            )
        )
        assertTrue(names.isEmpty())
    }

    @Test
    fun cutsVeryLongNames() {
        val longName = "word ".repeat(30)
        val names = WallpaperCaptions.parse(listOf("004.jpg\t$longName"))
        assertTrue(names["004.jpg"]!!.length <= WallpaperCaptions.MAX_LENGTH)
    }

    @Test
    fun laterLineWinsForTheSameFile() {
        val names = WallpaperCaptions.parse(listOf("005.jpg\tOld", "005.jpg\tNew"))
        assertEquals("New", names["005.jpg"])
        assertFalse(names.containsKey("006.jpg"))
    }

    @Test
    fun missingFolderHasNoNames() {
        assertTrue(WallpaperCaptions.read(null).isEmpty())
    }
}

/** Verifies cyclic rotation and bounded fallback across the 4-source wallpaper carousel. */
class WallpaperCarouselTest {

    @Test
    fun cycleStartsAtDefaultGlowThenBingPluginAndLocal() {
        assertEquals(4, WallpaperCarousel.size())
        assertEquals(UniversalWallpaperEngine.SOURCE_NONE, WallpaperCarousel.sourceAt(0))
        assertEquals(UniversalWallpaperEngine.SOURCE_BING_4K, WallpaperCarousel.sourceAt(1))
        assertEquals(UniversalWallpaperEngine.SOURCE_PLUGIN, WallpaperCarousel.sourceAt(2))
        assertEquals(UniversalWallpaperEngine.SOURCE_LOCAL, WallpaperCarousel.sourceAt(3))
        assertEquals(UniversalWallpaperEngine.SOURCE_NONE, WallpaperCarousel.sourceAt(4))
    }

    @Test
    fun cursorWrapsAndNormalizesNegativeIndices() {
        assertEquals(1, WallpaperCarousel.nextCursor(0))
        assertEquals(2, WallpaperCarousel.nextCursor(1))
        assertEquals(3, WallpaperCarousel.nextCursor(2))
        assertEquals(0, WallpaperCarousel.nextCursor(3))
        assertEquals(3, WallpaperCarousel.normalizeIndex(-1))
        assertEquals(UniversalWallpaperEngine.SOURCE_LOCAL, WallpaperCarousel.sourceAt(-1))
    }

    @Test
    fun candidateAtWalksAllFourSlotsAndStopsAfterFourth() {
        assertEquals(UniversalWallpaperEngine.SOURCE_PLUGIN, WallpaperCarousel.candidateAt(2, 0))
        assertEquals(UniversalWallpaperEngine.SOURCE_LOCAL, WallpaperCarousel.candidateAt(2, 1))
        assertEquals(UniversalWallpaperEngine.SOURCE_NONE, WallpaperCarousel.candidateAt(2, 2))
        assertEquals(UniversalWallpaperEngine.SOURCE_BING_4K, WallpaperCarousel.candidateAt(2, 3))
        assertNull(WallpaperCarousel.candidateAt(2, 4))
        assertNull(WallpaperCarousel.candidateAt(2, -1))
    }
}

/** Plain JVM tests for wallpaper_moods: the time of day's group and the pictures it picks from. */
class WallpaperMoodTest {
    private val rise = 7 * 60 + 20
    private val set = 18 * 60 + 20

    private fun at(hour: Int, minute: Int): String =
        WallpaperMood.timeOfDay(hour * 60 + minute, rise, set)

    @Test
    fun timeOfDayFollowsSunriseNoonAndDusk() {
        assertEquals(WallpaperMood.NIGHT, at(0, 30))
        assertEquals(WallpaperMood.NIGHT, at(7, 19))
        assertEquals(WallpaperMood.MORNING, at(7, 20))
        assertEquals(WallpaperMood.MORNING, at(11, 59))
        assertEquals(WallpaperMood.EVENING, at(12, 0))
        assertEquals(WallpaperMood.EVENING, at(18, 49)) // half an hour after sunset is still evening
        assertEquals(WallpaperMood.NIGHT, at(18, 50))
        assertEquals(WallpaperMood.NIGHT, at(23, 59))
    }

    @Test
    fun sunComesFromTheConfiguredPlaceOrTheDefaults() {
        val day = LocalDate.of(2026, 10, 22)
        val zone = ZoneId.of("America/Los_Angeles")
        assertArrayEquals(Sun.riseAndSet(day, 37.35, -121.98, zone), WallpaperMood.sun(day, "37.35", " -121.98 ", zone))
        val defaults = intArrayOf(WallpaperMood.DEFAULT_SUNRISE, WallpaperMood.DEFAULT_SUNSET)
        assertArrayEquals(defaults, WallpaperMood.sun(day, "", "", zone))
        assertArrayEquals(defaults, WallpaperMood.sun(day, "37.35", "", zone))
        assertArrayEquals(defaults, WallpaperMood.sun(day, "north", "-121.98", zone))
        // the sun does not set at the pole in June: the defaults
        assertArrayEquals(defaults, WallpaperMood.sun(LocalDate.of(2026, 6, 21), "89.9", "0", ZoneId.of("UTC")))
    }

    private fun files(vararg names: String): List<File> = names.map { File("/walls", it) }

    private fun names(files: List<File>): List<String> = files.map { it.name }

    @Test
    fun selectKeepsTheCollectionsOrderAndFallsBackToAll() {
        val all = files("a.jpg", "b.jpg", "c.jpg", "d.jpg")
        val groups = mapOf(
            WallpaperMood.NIGHT to setOf("d.jpg", "a.jpg"),
            WallpaperMood.MORNING to setOf("gone.jpg")
        )
        assertEquals(listOf("a.jpg", "d.jpg"), names(WallpaperMood.select(all, groups, WallpaperMood.NIGHT)))
        assertEquals(all, WallpaperMood.select(all, groups, WallpaperMood.MORNING)) // none of its pictures here
        assertEquals(all, WallpaperMood.select(all, groups, WallpaperMood.EVENING)) // no group at all
        assertEquals(all, WallpaperMood.select(all, emptyMap(), WallpaperMood.NIGHT))
    }
}

class WallpaperPolicyTest {
    @Test
    fun themeWallpaperIsUsedWhenNoSourceWasChosen() {
        assertEquals("local", WallpaperPolicy.source(null, true, true))
        assertEquals("none", WallpaperPolicy.source(null, false, true))
        assertEquals("none", WallpaperPolicy.source(null, true, false))
    }

    @Test
    fun explicitChoiceOverridesTheme() {
        assertEquals("none", WallpaperPolicy.source("none", true, true))
        assertEquals("bing_4k", WallpaperPolicy.source("bing_4k", false, false))
    }
}

class WallpaperRequestsTest {
    @Test
    fun newerRotationRejectsOlderResult() {
        val requests = WallpaperRequests()
        val first = requests.next()
        val second = requests.next()
        assertFalse(requests.accepts(first, "plugin", "plugin"))
        assertTrue(requests.accepts(second, "plugin", "plugin"))
    }

    @Test
    fun sourceChangeAndCloseRejectPendingResult() {
        val requests = WallpaperRequests()
        val request = requests.next()
        assertFalse(requests.accepts(request, "bing", "local"))
        requests.close()
        assertFalse(requests.accepts(request, "bing", "bing"))
    }
}

class WallpaperRotationTest {

    private fun touch(dir: File, name: String, bytes: Int): File =
        File(dir, name).apply { writeBytes(ByteArray(bytes)) }

    private fun names(files: List<File>): List<String> = files.map { it.name }

    @Test
    fun imagesKeepsPicturesOnlySortedByName() {
        val dir = Files.createTempDirectory("walls").toFile()
        try {
            touch(dir, "b.JPG", 10)
            touch(dir, "a.png", 10)
            touch(dir, "notes.txt", 10)
            touch(dir, "empty.jpg", 0)
            touch(dir, "clip.mp4", 10)
            touch(dir, "dl_video.mp4.tmp", 10)
            File(dir, "folder.jpg").mkdir()
            val images = WallpaperRotation.images(dir)
            assertEquals(listOf("a.png", "b.JPG", "clip.mp4"), names(images))
            assertTrue(MediaUrl.isVideoFile(File(dir, "clip.mp4")))
            assertFalse(MediaUrl.isVideoFile(File(dir, "dl_video.mp4.tmp")))
            assertTrue(WallpaperRotation.images(null).isEmpty())
            assertTrue(WallpaperRotation.images(File(dir, "missing")).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pickAvoidsThePreviousPictureWhenThereIsAnother() {
        val images = listOf(File("a.jpg"), File("b.jpg"))
        val random = Random(1L)
        repeat(20) {
            assertNotEquals("a.jpg", WallpaperRotation.pick(images, "a.jpg", random)!!.name)
        }
        assertEquals("a.jpg", WallpaperRotation.pick(listOf(File("a.jpg")), "a.jpg", random)!!.name)
        assertNull(WallpaperRotation.pick(emptyList(), "", random))
    }

    @Test
    fun sequentialAdvancesInSortedOrderAndWraps() {
        val images = listOf(File("a.jpg"), File("b.jpg"), File("c.jpg"))
        assertEquals("b.jpg", WallpaperRotation.next(images, "a.jpg")!!.name)
        assertEquals("c.jpg", WallpaperRotation.next(images, "b.jpg")!!.name)
        assertEquals("a.jpg", WallpaperRotation.next(images, "c.jpg")!!.name)
        // A first run, or an image removed from the collection, starts at the first picture.
        assertEquals("a.jpg", WallpaperRotation.next(images, "")!!.name)
        assertEquals("a.jpg", WallpaperRotation.next(images, "gone.jpg")!!.name)
        assertEquals("only.jpg", WallpaperRotation.next(listOf(File("only.jpg")), "only.jpg")!!.name)
        assertNull(WallpaperRotation.next(emptyList(), ""))
    }

    @Test
    fun pickUsesTheRequestedOrder() {
        val images = listOf(File("a.jpg"), File("b.jpg"), File("c.jpg"))
        val random = Random(1L)
        assertEquals("b.jpg", WallpaperRotation.pick(images, "a.jpg", WallpaperRotation.ORDER_SEQUENTIAL, random)!!.name)
        assertEquals("a.jpg", WallpaperRotation.pick(images, "c.jpg", WallpaperRotation.ORDER_SEQUENTIAL, random)!!.name)
        repeat(20) {
            assertNotEquals("a.jpg", WallpaperRotation.pick(images, "a.jpg", WallpaperRotation.ORDER_SHUFFLE, random)!!.name)
        }
        // Unknown order keeps the historical shuffle rather than failing or blanking.
        assertNotEquals("a.jpg", WallpaperRotation.pick(images, "a.jpg", "random", random)!!.name)
    }

    @Test
    fun findsTheFirstPictureWhenThePreviousOneIsGone() {
        val images = listOf(File("a.jpg"), File("b.jpg"))
        assertEquals("a.jpg", WallpaperRotation.next(images, "deleted.jpg")!!.name)
    }

    @Test
    fun findMatchesByName() {
        val images = listOf(File("a.jpg"), File("b.jpg"))
        assertEquals("b.jpg", WallpaperRotation.find(images, "b.jpg")!!.name)
        assertNull(WallpaperRotation.find(images, "c.jpg"))
    }

    @Test
    fun anOnTvPickReplacesTheRotation() {
        val collection = listOf(File("a.jpg"), File("b.jpg"), File("c.jpg"))
        val single = File("wallpaper.jpg")
        // No choice, or a picture that has gone: the theme's rotation decides.
        assertNull(WallpaperRotation.chosen(collection, single, null))
        assertNull(WallpaperRotation.chosen(collection, single, "gone.jpg"))
        assertNull(WallpaperRotation.chosen(collection, null, "wallpaper.jpg"))
        // None: no wallpaper at all.
        assertTrue(WallpaperRotation.chosen(collection, single, WallpaperRotation.CHOICE_NONE)!!.isEmpty())
        assertTrue(WallpaperRotation.chosen(emptyList(), null, WallpaperRotation.CHOICE_NONE)!!.isEmpty())
        // A picked picture is the only one shown, so the rotation can't move past it.
        assertEquals(listOf("b.jpg"), names(WallpaperRotation.chosen(collection, single, "b.jpg")!!))
        assertEquals(listOf("wallpaper.jpg"), names(WallpaperRotation.chosen(collection, single, "wallpaper.jpg")!!))
        // Picking again simply replaces the earlier pick.
        assertEquals(listOf("c.jpg"), names(WallpaperRotation.chosen(collection, single, "c.jpg")!!))
    }

    @Test
    fun homeRebuildsWhenTheSettingsRevisionMoved() {
        assertFalse(Config.settingsChanged(0L, 0L))
        assertFalse(Config.settingsChanged(3L, 3L))
        assertTrue(Config.settingsChanged(0L, 1L))
        assertTrue(Config.settingsChanged(4L, 0L)) // settings cleared
    }

    @Test
    fun dueOnlyWithRotationOnAndTheIntervalPassed() {
        val minute = 60_000L
        assertFalse(WallpaperRotation.due(0L, 10 * minute, 0L)) // rotation off
        assertTrue(WallpaperRotation.due(0L, 10 * minute, 5 * minute)) // never changed yet
        assertFalse(WallpaperRotation.due(8 * minute, 10 * minute, 5 * minute))
        assertTrue(WallpaperRotation.due(5 * minute, 10 * minute, 5 * minute))
        assertTrue(WallpaperRotation.due(20 * minute, 10 * minute, 5 * minute)) // clock went back
    }
}

class PluginWallpaperManagerSecurityTest {
    private fun info(pkg: String) = PluginWallpaperManager.ProviderInfo(pkg, "$pkg.Svc", pkg)

    @Test
    fun avoidsBlindBindingWhenMultipleUnknownProvidersExist() {
        assertNull(PluginWallpaperManager.selectDefaultProvider(emptyList()))
        val single = info("com.example.only")
        assertEquals(single, PluginWallpaperManager.selectDefaultProvider(listOf(single)))

        val a = info("com.example.first")
        val b = info("com.example.second")
        assertNull(PluginWallpaperManager.selectDefaultProvider(listOf(a, b)))

        val aerial = info("com.neilturner.aerialviews")
        assertEquals(aerial, PluginWallpaperManager.selectDefaultProvider(listOf(a, aerial, b)))
    }

    @Test
    fun filtersMalformedOrDangerousPluginUris() {
        assertTrue(PluginWallpaperManager.isAllowedPluginUri("https://cdn.example.com/a.mp4"))
        assertTrue(PluginWallpaperManager.isAllowedPluginUri("http://192.168.1.5/wall.jpg"))
        assertTrue(PluginWallpaperManager.isAllowedPluginUri("content://com.provider/img/1"))
        assertTrue(PluginWallpaperManager.isAllowedPluginUri("file:///sdcard/Wallpapers/a.jpg"))
        assertTrue(PluginWallpaperManager.isAllowedPluginUri("/sdcard/Wallpapers/a.mp4"))

        assertFalse(PluginWallpaperManager.isAllowedPluginUri(""))
        assertFalse(PluginWallpaperManager.isAllowedPluginUri("intent:#Intent;end"))
        assertFalse(PluginWallpaperManager.isAllowedPluginUri("javascript:alert(1)"))
        assertFalse(PluginWallpaperManager.isAllowedPluginUri("https://example.com/" + "a".repeat(2100)))
    }
}
