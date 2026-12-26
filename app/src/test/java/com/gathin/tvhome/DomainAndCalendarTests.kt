package com.gathin.tvhome

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random

/** Known lunar dates (Vietnamese calendar, UTC+7 unless noted). Arrays are {day, month, year, leap}. */
class LunarTest {

    @Test
    fun lunarNewYear() {
        assertArrayEquals(intArrayOf(1, 1, 2024, 0), Lunar.fromSolar(10, 2, 2024, 7.0))
        assertArrayEquals(intArrayOf(1, 1, 2025, 0), Lunar.fromSolar(29, 1, 2025, 7.0))
        assertArrayEquals(intArrayOf(1, 1, 2026, 0), Lunar.fromSolar(17, 2, 2026, 7.0))
        assertArrayEquals(intArrayOf(1, 1, 2027, 0), Lunar.fromSolar(6, 2, 2027, 7.0))
    }

    @Test
    fun dayBeforeNewYearBelongsToTheOldYear() {
        assertArrayEquals(intArrayOf(29, 12, 2025, 0), Lunar.fromSolar(16, 2, 2026, 7.0))
    }

    @Test
    fun midAutumn() {
        assertArrayEquals(intArrayOf(15, 8, 2024, 0), Lunar.fromSolar(17, 9, 2024, 7.0))
        assertArrayEquals(intArrayOf(15, 8, 2025, 0), Lunar.fromSolar(6, 10, 2025, 7.0))
    }

    @Test
    fun leapSixthMonth2025() {
        assertArrayEquals(intArrayOf(1, 6, 2025, 1), Lunar.fromSolar(25, 7, 2025, 7.0))
        assertArrayEquals(intArrayOf(1, 6, 2025, 0), Lunar.fromSolar(25, 6, 2025, 7.0))
    }

    @Test
    fun lunarNewYear2023() {
        assertArrayEquals(intArrayOf(1, 1, 2023, 0), Lunar.fromSolar(22, 1, 2023, 7.0))
        assertArrayEquals(intArrayOf(30, 12, 2022, 0), Lunar.fromSolar(21, 1, 2023, 7.0))
    }

    @Test
    fun leapSecondMonth2023StartsOn22March() {
        // Month 2 runs from 20 February; the new moon of 21 March 17:23 UTC is 22 March in Vietnam.
        assertArrayEquals(intArrayOf(1, 2, 2023, 0), Lunar.fromSolar(20, 2, 2023, 7.0))
        assertArrayEquals(intArrayOf(30, 2, 2023, 0), Lunar.fromSolar(21, 3, 2023, 7.0))
        assertArrayEquals(intArrayOf(1, 2, 2023, 1), Lunar.fromSolar(22, 3, 2023, 7.0))
        assertArrayEquals(intArrayOf(1, 3, 2023, 0), Lunar.fromSolar(20, 4, 2023, 7.0))
    }

    @Test
    fun vietnamAndChinaDifferIn2007() {
        // The 2007 new year: 17 February in Vietnam, 18 February in China, where 17 February is still 30/12.
        assertArrayEquals(intArrayOf(1, 1, 2007, 0), Lunar.fromSolar(17, 2, 2007, 7.0))
        assertArrayEquals(intArrayOf(30, 12, 2006, 0), Lunar.fromSolar(17, 2, 2007, 8.0))
        assertArrayEquals(intArrayOf(1, 1, 2007, 0), Lunar.fromSolar(18, 2, 2007, 8.0))
    }

    @Test
    fun vietnamAndChinaDifferIn1985() {
        // The 1985 new year: 21 January in Vietnam (UTC+7), 20 February in China (UTC+8).
        assertArrayEquals(intArrayOf(1, 1, 1985, 0), Lunar.fromSolar(21, 1, 1985, 7.0))
        assertArrayEquals(intArrayOf(1, 1, 1985, 0), Lunar.fromSolar(20, 2, 1985, 8.0))
    }

    @Test
    fun dayBeforeANewMoonJustAfterMidnightIsTheThirtieth() {
        // The new moon of 26 March 2009 16:06 UTC is 27 March in China; the day before was day 0, not 30/2.
        assertArrayEquals(intArrayOf(30, 2, 2009, 0), Lunar.fromSolar(26, 3, 2009, 8.0))
        assertArrayEquals(intArrayOf(1, 3, 2009, 0), Lunar.fromSolar(27, 3, 2009, 8.0))
        assertArrayEquals(intArrayOf(30, 3, 2001, 0), Lunar.fromSolar(23, 4, 2001, 9.0))
        assertArrayEquals(intArrayOf(30, 3, 2054, 0), Lunar.fromSolar(7, 5, 2054, 7.0))
    }

    @Test
    fun everyDayFrom1900To2099IsDay1To30() {
        for (tz in 7..9) {
            for (jd in Lunar.jdFromDate(1, 1, 1900) until Lunar.jdFromDate(1, 1, 2100)) {
                val d = LocalDate.ofEpochDay(jd - 2440588)
                val day = Lunar.fromSolar(d.dayOfMonth, d.monthValue, d.year, tz.toDouble())[0]
                assertTrue("$d at UTC+$tz is day $day", day in 1..30)
            }
        }
    }
}

/** Plain JVM tests for the saved tile order: file format, dock_apps reset and the sort step. */
class OrderTest {

    @Test
    fun roundTrips() {
        val o = Order(Order.dockKey(DOCK), listOf("b/.B", "a/.A", "c/.C"))
        val back = Order.decode(Order.encode(o))!!
        assertEquals(o.dock, back.dock)
        assertEquals(o.keys, back.keys)
    }

    @Test
    fun dockedRoundTrips() {
        val o = Order(Order.dockKey(DOCK), listOf("b/.B", "a/.A", "c/.C"), 2)
        val text = Order.encode(o)
        assertEquals("tvhome-order 1\ndock com.plexapp.android,com.netflix.ninja\ndocked 2\nb/.B\na/.A\nc/.C\n", text)
        val back = Order.decode(text)!!
        assertEquals(2, back.docked)
        assertEquals(o.keys, back.keys)
    }

    @Test
    fun anOrderWithoutDockedLeavesTheDockToDockApps() {
        val back = Order.decode("tvhome-order 1\ndock x\na/.A\nb/.B\n")!!
        assertEquals(-1, back.docked)
        assertEquals(listOf("a/.A", "b/.B"), back.keys)
        assertEquals(-1, Order.docked(back, listOf("x")))
        assertTrue(Order.encode(Order("x", listOf("a/.A"))).indexOf("docked") < 0)
    }

    @Test
    fun dockedFollowsTheDockAppsCheck() {
        val o = Order(Order.dockKey(DOCK), listOf("b/.B", "a/.A"), 1)
        assertEquals(1, Order.docked(o, DOCK))
        assertEquals(-1, Order.docked(o, listOf("com.plexapp.android")))
        assertEquals(-1, Order.docked(null, DOCK))
    }

    @Test
    fun rejectsABadDockedLine() {
        assertNull(Order.decode("tvhome-order 1\ndock x\ndocked two\na/.A\n"))
        assertNull(Order.decode("tvhome-order 1\ndock x\ndocked -1\na/.A\n"))
        assertNull(Order.decode("tvhome-order 1\ndock x\ndocked 3\na/.A\n")) // more docked than keys
    }

    @Test
    fun emptyOrderRoundTrips() {
        val back = Order.decode(Order.encode(Order("", emptyList())))!!
        assertEquals("", back.dock)
        assertTrue(back.keys.isEmpty())
    }

    @Test
    fun rejectsWhatIsNotAnOrder() {
        assertNull(Order.decode(null))
        assertNull(Order.decode(""))
        assertNull(Order.decode("{\"version\":2}"))
        assertNull(Order.decode("tvhome-order 2\ndock x\na/.A\n"))
        assertNull(Order.decode("tvhome-order 1\na/.A\n")) // no dock line
        assertNull(Order.decode("tvhome-order 1\ndock x\na/.A\n\nb/.B\n")) // blank key in the middle
        assertNull(Order.decode("tvhome-order 1\ndock x\na/.A\na/.A\n")) // duplicate key
    }

    @Test
    fun ranksFollowTheSavedOrder() {
        val o = Order(Order.dockKey(DOCK), listOf("b/.B", "a/.A"))
        val r = Order.ranks(o, DOCK)
        assertEquals(0, r["b/.B"])
        assertEquals(1, r["a/.A"])
    }

    @Test
    fun changedDockAppsDropTheSavedOrder() {
        val o = Order(Order.dockKey(DOCK), listOf("b/.B", "a/.A"))
        assertTrue(Order.ranks(o, listOf("com.netflix.ninja", "com.plexapp.android")).isEmpty())
        assertTrue(Order.ranks(o, listOf("com.plexapp.android")).isEmpty())
        assertTrue(Order.ranks(null, DOCK).isEmpty())
    }

    @Test
    fun savedTilesComeFirstAndNewOnesKeepTheirOrderAfter() {
        val o = Order(Order.dockKey(DOCK), listOf("c/.C", "a/.A", "gone/.Gone"))
        val r = Order.ranks(o, DOCK)
        // "n" and "m" are new installs: unranked, so the usual rule (here: list order) decides between them.
        val tiles = mutableListOf("m/.M", "a/.A", "n/.N", "c/.C")
        val usual = tiles.toList()
        tiles.sortWith { x, y ->
            val c = Order.compare(r, x, y)
            if (c != 0) c else usual.indexOf(x).compareTo(usual.indexOf(y))
        }
        assertEquals(listOf("c/.C", "a/.A", "m/.M", "n/.N"), tiles)
    }

    companion object {
        private val DOCK = listOf("com.plexapp.android", "com.netflix.ninja")
    }
}

class PoetryCatalogTest {

    @Test
    fun parseTrimsAndSkipsBlankLines() {
        val sample = "\n  海内存知己，天涯若比邻。  \n\n明月松间照，清泉石上流。\n   \n"
        ByteArrayInputStream(sample.toByteArray(StandardCharsets.UTF_8)).use { input ->
            val parsed = PoetryCatalog.parse(input)
            assertArrayEquals(
                arrayOf(
                    "海内存知己，天涯若比邻。",
                    "明月松间照，清泉石上流。"
                ),
                parsed
            )
        }
    }

    @Test
    fun pickNextIndexHandlesEdgeCasesAndAvoidsImmediateRepeat() {
        val random = Random(42)
        assertEquals(-1, PoetryCatalog.pickNextIndex(0, -1, random))
        assertEquals(0, PoetryCatalog.pickNextIndex(1, 0, random))

        var prev = -1
        repeat(100) {
            val next = PoetryCatalog.pickNextIndex(5, prev, random)
            assertTrue(next in 0 until 5)
            if (prev != -1) assertNotEquals(prev, next)
            prev = next
        }
    }

    @Test
    fun bundledAssetContains3000UniqueConciseVerses() {
        var asset = File("src/main/assets/poetry_zh.txt")
        if (!asset.exists()) asset = File("app/src/main/assets/poetry_zh.txt")
        assertTrue("Expected bundled asset at ${asset.absolutePath}", asset.exists())

        val lines = FileInputStream(asset).use { PoetryCatalog.parse(it) }
        assertEquals(3000, lines.size)

        val unique = HashSet<String>(lines.size * 2)
        for (line in lines) {
            assertTrue("Line blank or too long: $line", line.length in 10..20)
            assertTrue("Duplicate verse: $line", unique.add(line))
        }
    }

    @Test
    fun reservoirSampleOneAvoidsPreviousAndHandlesSmallStreams() {
        val rng = Random(7)
        val multi = "  第一句诗词测试  \n\n第二句诗词测试\n第三句诗词测试\n".toByteArray(StandardCharsets.UTF_8)
        repeat(30) {
            val pick = ByteArrayInputStream(multi).use { PoetryCatalog.sampleOne(it, "第二句诗词测试", rng) }
            assertTrue(pick == "第一句诗词测试" || pick == "第三句诗词测试")
        }
        val single = "唯一一句诗词\n".toByteArray(StandardCharsets.UTF_8)
        assertEquals("唯一一句诗词", ByteArrayInputStream(single).use { PoetryCatalog.sampleOne(it, "唯一一句诗词", rng) })
        assertNull(ByteArrayInputStream("  \n\n ".toByteArray(StandardCharsets.UTF_8)).use { PoetryCatalog.sampleOne(it, null, rng) })
    }
}

/** Sunrise/sunset maths and the sky's stretch onto a real day. */
class SunTest {

    @Test
    fun vilniusWinterDayIsShortAndLate() {
        val t = Sun.riseAndSet(LocalDate.of(2026, 12, 21), 54.69, 25.28, VILNIUS)!!
        assertTrue("sunrise ${t[0]}", t[0] > 8 * 60 + 30 && t[0] < 9 * 60) // about 08:40
        assertTrue("sunset ${t[1]}", t[1] > 15 * 60 + 40 && t[1] < 16 * 60 + 5) // about 15:55
    }

    @Test
    fun vilniusSummerDayIsLongInLocalSummerTime() {
        val t = Sun.riseAndSet(LocalDate.of(2026, 6, 21), 54.69, 25.28, VILNIUS)!!
        assertTrue("sunrise ${t[0]}", t[0] > 4 * 60 + 30 && t[0] < 4 * 60 + 55) // about 04:42
        assertTrue("sunset ${t[1]}", t[1] > 21 * 60 + 50 && t[1] < 22 * 60 + 10) // about 22:00
    }

    @Test
    fun noSunriseOrSunsetAtThePoles() {
        assertNull(Sun.riseAndSet(LocalDate.of(2026, 12, 21), 78.2, 15.6, ZoneId.of("Arctic/Longyearbyen")))
        assertNull(Sun.riseAndSet(LocalDate.of(2026, 6, 21), 78.2, 15.6, ZoneId.of("Arctic/Longyearbyen")))
    }

    @Test
    fun skyGlowsLandOnTheRealSunriseAndSunset() {
        val sunrise = 8 * 60 + 40
        val sunset = 15 * 60 + 55
        assertEquals(Sky.at(Sky.REF_SUNRISE).sun, Sky.at(sunrise, sunrise, sunset).sun)
        assertEquals(Sky.at(Sky.REF_SUNSET).bottom, Sky.at(sunset, sunrise, sunset).bottom)
        assertEquals(Sky.at(0).top, Sky.at(0, sunrise, sunset).top)
        assertEquals(Sky.at(1440).top, Sky.at(1440, sunrise, sunset).top)
        // Five o'clock on that winter day is past sunset: the glow has gone down on the right,
        // where the reference day still has the sun in the afternoon sky.
        assertTrue(Sky.at(17 * 60, sunrise, sunset).sunX > Sky.at(17 * 60).sunX + 0.1f)
    }

    @Test
    fun theReferenceDayMapsOntoItself() {
        for (m in 0..1440 step 30) {
            assertEquals(Sky.at(m).bottom, Sky.at(m, Sky.REF_SUNRISE, Sky.REF_SUNSET).bottom)
        }
    }

    @Test
    fun nonsenseSunTimesFallBackToTheReferenceDay() {
        assertEquals(Sky.at(600).bottom, Sky.at(600, 900, 800).bottom)
        assertEquals(Sky.at(600).bottom, Sky.at(600, 0, 1440).bottom)
    }

    companion object {
        private val VILNIUS = ZoneId.of("Europe/Vilnius")
    }
}

class PackageMapTest {
    @Test
    fun anEntryMapsItsPackageToItsAction() {
        val m = Config.packageMap(listOf("com.telekom.onetv.tv.pl=com.telekom.onetv.tv.pl.action.PROGRAM_GUIDE"))
        assertEquals("com.telekom.onetv.tv.pl.action.PROGRAM_GUIDE", m["com.telekom.onetv.tv.pl"])
    }

    @Test
    fun spacesAroundTheHalvesAreTrimmed() {
        assertEquals("a.ACTION", Config.packageMap(listOf(" a.pkg = a.ACTION "))["a.pkg"])
    }

    @Test
    fun entriesWithoutBothHalvesAreSkipped() {
        assertTrue(Config.packageMap(listOf("a.pkg", "=a.ACTION", "a.pkg=", "")).isEmpty())
    }

    @Test
    fun aValueMayContainAnEqualsSign() {
        assertEquals("a=b", Config.packageMap(listOf("a.pkg=a=b"))["a.pkg"])
    }

    @Test
    fun aLaterEntryForAPackageWins() {
        assertEquals("second", Config.packageMap(listOf("a.pkg=first", "a.pkg=second"))["a.pkg"])
    }
}

class ThemeFilesTest {
    @Test
    fun themeFilesAreAllowed() {
        assertEquals("config.json", ThemeFiles.path(listOf("config.json")))
        assertEquals("wallpaper.jpg", ThemeFiles.path(listOf("wallpaper.jpg")))
        assertEquals("theme_revision", ThemeFiles.path(listOf("theme_revision")))
    }

    @Test
    fun collectionImagesAreAllowed() {
        assertEquals("wallpapers/dusk.jpg", ThemeFiles.path(listOf("wallpapers", "dusk.jpg")))
        assertEquals("wallpapers/Night_2.WEBP", ThemeFiles.path(listOf("wallpapers", "Night_2.WEBP")))
    }

    @Test
    fun theCollectionsCaptionsAreAllowed() {
        assertEquals("wallpapers/captions.txt", ThemeFiles.path(listOf("wallpapers", "captions.txt")))
        assertNull(ThemeFiles.path(listOf("captions.txt")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "notes.txt")))
        assertFalse(ThemeFiles.collectionImage("captions.txt"))
    }

    @Test
    fun anythingElseIsRefused() {
        assertNull(ThemeFiles.path(null))
        assertNull(ThemeFiles.path(emptyList()))
        assertNull(ThemeFiles.path(listOf("cards.json")))
        assertNull(ThemeFiles.path(listOf("..")))
        assertNull(ThemeFiles.path(listOf("..", "config.json")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "..")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "run.sh")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "a b.jpg")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "../config.jpg")))
        assertNull(ThemeFiles.path(listOf("wallpapers", ".jpg")))
        assertNull(ThemeFiles.path(listOf("other", "dusk.jpg")))
        assertNull(ThemeFiles.path(listOf("wallpapers", "sub", "dusk.jpg")))
    }

    @Test
    fun onlyTheBareFolderIsTheCollection() {
        assertTrue(ThemeFiles.isCollection(listOf("wallpapers")))
        assertFalse(ThemeFiles.isCollection(listOf("wallpapers", "dusk.jpg")))
        assertFalse(ThemeFiles.isCollection(listOf("config.json")))
    }
}

class LauncherLocaleTest {
    @Test
    fun plainTagsBecomeLocales() {
        assertEquals("vi", LauncherLocale.parse("vi")?.language)
        assertEquals("BR", LauncherLocale.parse("pt-BR")?.country)
        assertEquals("fil", LauncherLocale.parse(" fil ")?.language)
    }

    @Test
    fun emptyOrMalformedTagsFollowTheTv() {
        assertNull(LauncherLocale.parse(""))
        assertNull(LauncherLocale.parse(null))
        assertNull(LauncherLocale.parse("Vietnamese"))
        assertNull(LauncherLocale.parse("vi_VN"))
        assertNull(LauncherLocale.parse("../vi"))
    }
}
