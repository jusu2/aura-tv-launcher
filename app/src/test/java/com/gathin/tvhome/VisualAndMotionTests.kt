package com.gathin.tvhome

import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.DesktopToneEngine
import com.gathin.tvhome.glass.HeaderDefaults
import com.gathin.tvhome.glass.OpticalGlass
import com.gathin.tvhome.glass.TopFade
import com.gathin.tvhome.glass.WallpaperTone
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.icons.TileArtworkEngine
import com.gathin.tvhome.motion.DisplayRefreshProfile
import com.gathin.tvhome.motion.FocusAnchor
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.TileMotion
import androidx.dynamicanimation.animation.SpringForce
import androidx.dynamicanimation.animation.SpringFrames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorEngineTest {
    @Test fun clampAccentHsvRespectsHeaderAndWallpaperRanges() {
        val low = floatArrayOf(210f, 0.20f, 0.40f)
        ColorEngine.clampAccentHsv(low, 0.55f, 0.82f, 0.88f)
        assertEquals(210f, low[0], 0.001f)
        assertEquals(0.55f, low[1], 0.001f)
        assertEquals(0.88f, low[2], 0.001f)

        val high = floatArrayOf(45f, 0.96f, 0.95f)
        ColorEngine.clampAccentHsv(high, 0.58f, 0.82f, 0.88f)
        assertEquals(0.82f, high[1], 0.001f)
        assertEquals(0.95f, high[2], 0.001f)
    }

    @Test fun liftTowardsWhiteInterpolatesOpaqueChannels() {
        val lifted = ColorEngine.liftTowardsWhite(0x80000000.toInt(), 0.5f)
        assertEquals(0xFF7F7F7F.toInt(), lifted)
        assertEquals(0xFFFFFFFF.toInt(), ColorEngine.liftTowardsWhite(0xFF102030.toInt(), 1.0f))
        assertEquals(0xFF102030.toInt(), ColorEngine.liftTowardsWhite(0xFF102030.toInt(), 0.0f))
    }

    @Test fun mixRgbBlendsInLinearRgbAndClampsExtrapolation() {
        // Half photon luminance between black and white is ~0.5 linear -> sRGB 188 (not muddy sRGB 128).
        val midGray = ColorEngine.mixRgb(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f)
        assertEquals(0xFFBCBCBC.toInt(), midGray)
        assertEquals(0xFFFFFFFF.toInt(), ColorEngine.mixRgb(0xFF000000.toInt(), 0xFF808080.toInt(), 5.0f))
        assertEquals(0xFF000000.toInt(), ColorEngine.mixRgb(0xFF808080.toInt(), 0xFFFFFFFF.toInt(), -2.0f))
    }

    @Test fun lerpArgbPreservesComplementaryLuminanceAndExactEndpoints() {
        assertEquals(0x20406080, ColorEngine.lerpArgb(0x20406080, 0xA0C0E000.toInt(), 0f))
        assertEquals(0xA0C0E000.toInt(), ColorEngine.lerpArgb(0x20406080, 0xA0C0E000.toInt(), 1f))
        assertEquals(0x20406080, ColorEngine.lerpArgb(0x20406080, 0xA0C0E000.toInt(), -1f))
        assertEquals(0xA0C0E000.toInt(), ColorEngine.lerpArgb(0x20406080, 0xA0C0E000.toInt(), 2f))

        // Alpha interpolates strictly linearly while RGB stays luminous in Linear RGB space.
        val mid = ColorEngine.lerpArgb(0x20406080, 0xA0C0E000.toInt(), 0.5f)
        assertEquals(0x60, (mid ushr 24) and 0xFF)
        assertTrue(((mid ushr 16) and 0xFF) > 0x80)

        // Complementary red <-> cyan midpoint must stay bright (sRGB ~188, never muddy ~128).
        val redCyanMid = ColorEngine.lerpArgb(0xFFFF0000.toInt(), 0xFF00FFFF.toInt(), 0.5f)
        assertEquals(0xFFBCBCBC.toInt(), redCyanMid)

        // Exact 0-error round-trip identity for every 8-bit channel value when start == end or half identical.
        for (c in 0..255) {
            val color = (0xFF shl 24) or (c shl 16) or (c shl 8) or c
            assertEquals(color, ColorEngine.lerpArgb(color, color, 0.37f))
            // Different alpha forces full LUT round-trip on identical RGB channels.
            val diffAlpha = ColorEngine.lerpArgb(color and 0x00FFFFFF, color, 0.5f)
            assertEquals(c, (diffAlpha ushr 16) and 0xFF)
            assertEquals(c, (diffAlpha ushr 8) and 0xFF)
            assertEquals(c, diffAlpha and 0xFF)
        }
    }

    @Test fun wallpaperToneThresholdsAndHarmonicInksRespectContrast() {
        val darkTone = WallpaperTone(0xFF38BDF8.toInt(), 0.25f, 0.30f, 0.70f, 0.65f)
        assertFalse(darkTone.isBrightTop)
        assertFalse(darkTone.isBrightHero)
        assertFalse(darkTone.isMixedBrightTop)

        // Busy snowy forest with dark birch tree trunks (high luma AND high dark-pixel ratio) must NOT flip to black ink.
        val snowyForest = WallpaperTone(0xFF93C5FD.toInt(), 0.66f, 0.58f, 0.28f, 0.30f)
        assertFalse(snowyForest.isBrightTop)
        assertFalse(snowyForest.isBrightHero)
        assertTrue(snowyForest.isMixedBrightTop)

        // Clean sunlit golden wheatfield / clear sky (high luma AND low dark-pixel ratio) flips to deep editorial ink.
        val cleanBrightTone = WallpaperTone(0xFFF59E0B.toInt(), 0.78f, 0.68f, 0.04f, 0.08f, 0.72f, 0.06f)
        assertTrue(cleanBrightTone.isBrightTop)
        assertTrue(cleanBrightTone.isBrightHero)
        assertTrue(cleanBrightTone.isBrightBottom)
        assertFalse(cleanBrightTone.isMixedBrightTop)

        // Split landscape (dark starry sky on top, bright snowfield on bottom) adapts top and bottom independently.
        val splitSkySnow = WallpaperTone(0xFF60A5FA.toInt(), 0.18f, 0.24f, 0.80f, 0.65f, 0.76f, 0.05f)
        assertFalse(splitSkySnow.isBrightTop)
        assertFalse(splitSkySnow.isBrightHero)
        assertTrue(splitSkySnow.isBrightBottom)

        // Wallpaper dim filter reduces effective on-screen luminance so dimmed bright wallpapers stay porcelain-white.
        val dimmedLuma = WallpaperTone.effectiveLuminance(0.75f, dimPercent = 40)
        assertEquals(0.45f, dimmedLuma, 0.001f)
        assertFalse(WallpaperTone(0xFFF59E0B.toInt(), dimmedLuma, dimmedLuma, 0.02f, 0.02f).isBrightTop)

        // Deep harmonic ink must stay deeply dark (< 0.16 luminance) while carrying warm vs cool hue tint.
        val warmInk = ColorEngine.deepHarmonicInk(0xFFF59E0B.toInt())
        val coolInk = ColorEngine.deepHarmonicInk(0xFF38BDF8.toInt())
        assertEquals(0xFF, (warmInk ushr 24) and 0xFF)
        assertTrue(((warmInk ushr 16) and 0xFF) > (warmInk and 0xFF))
        assertTrue((coolInk and 0xFF) > ((coolInk ushr 16) and 0xFF))
        assertTrue(((warmInk ushr 16) and 0xFF) <= 40 && ((coolInk and 0xFF) <= 40))

        // Luminous harmonic tint must stay bright (> 200 avg) while clearly shifting toward the accent hue.
        val skyTint = ColorEngine.luminousHarmonicTint(0xFF38BDF8.toInt(), 0.34f)
        assertTrue((skyTint and 0xFF) > ((skyTint ushr 16) and 0xFF))
        assertTrue(((skyTint ushr 16) and 0xFF) >= 180)
        assertEquals(0x80123456.toInt(), ColorEngine.withAlpha(0xFF123456.toInt(), 0x80))
    }

    @Test fun tileArtworkSculpturalAndMinimalPuckGeometryAreConsistent() {
        assertTrue(TileArtworkEngine.usesIconComposition(TileArtworkEngine.STYLE_LIQUID_GLASS))
        assertTrue(TileArtworkEngine.usesIconComposition(TileArtworkEngine.STYLE_BRAND_PLATE))
        assertTrue(TileArtworkEngine.usesIconComposition(TileArtworkEngine.STYLE_MINIMAL_ICON))
        assertFalse(TileArtworkEngine.usesIconComposition(TileArtworkEngine.STYLE_BANNER_16_9))

        val glassStd = TileArtworkEngine.iconBoxSizePx(100, TileArtworkEngine.ICON_SCALE_STANDARD, TileArtworkEngine.STYLE_LIQUID_GLASS)
        val studioStd = TileArtworkEngine.iconBoxSizePx(100, TileArtworkEngine.ICON_SCALE_STANDARD, TileArtworkEngine.STYLE_BRAND_PLATE)
        val puckBox = TileArtworkEngine.iconBoxSizePx(100, TileArtworkEngine.ICON_SCALE_STANDARD, TileArtworkEngine.STYLE_MINIMAL_ICON)
        val puckBody = TileArtworkEngine.minimalPuckBodyPx(100, TileArtworkEngine.ICON_SCALE_STANDARD)
        assertTrue("Studio poster emblem should be bolder than medallion emblem", studioStd > glassStd)
        assertTrue("Minimal puck bitmap should exceed visible body to carry diffused shadow", puckBox > puckBody)
        assertTrue(TileArtworkEngine.minimalPuckRadiusPx(puckBody) > 10f)
        assertTrue(TileArtworkEngine.iconBoxSizePx(100, TileArtworkEngine.ICON_SCALE_BOLD, TileArtworkEngine.STYLE_LIQUID_GLASS) > glassStd)
        assertTrue(TileArtworkEngine.iconBoxSizePx(100, TileArtworkEngine.ICON_SCALE_COMPACT, TileArtworkEngine.STYLE_LIQUID_GLASS) < glassStd)
    }
}

class DesktopToneEngineTest {
    private fun rgbLuma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (54 * r + 183 * g + 19 * b) shr 8
    }

    @Test fun cleanBrightSceneSwitchesAllSixDesktopLayersToDeepInkWithLightFrostShadow() {
        val sunlitWheat = WallpaperTone(
            accent = 0xFFF59E0B.toInt(),
            topLuminance = 0.78f,
            heroLuminance = 0.72f,
            topDarkFraction = 0.04f,
            heroDarkFraction = 0.06f,
            bottomLuminance = 0.70f,
            bottomDarkFraction = 0.05f
        )
        val p = DesktopToneEngine.resolve(sunlitWheat)
        assertTrue(p.clock.darkInk)
        assertTrue(p.header.darkInk)
        assertTrue(p.hero.darkInk)
        assertTrue(p.gridLabel.brightBottom)

        // All foreground ink tokens stay deeply dark for WCAG AAA contrast on bright scenes.
        assertTrue(rgbLuma(p.clock.gradientTop) < 48)
        assertTrue(rgbLuma(p.header.greeting) < 48)
        assertTrue(rgbLuma(p.hero.primary) < 48)
        assertTrue(rgbLuma(p.gridLabel.darkColor) < 48)
        assertTrue(rgbLuma(p.caption.color) < 48)
        assertTrue(rgbLuma(p.dockDots.active) < 48)

        // Heavy dark top scrim fades away and shadows flip to soft light frost halos.
        assertTrue(p.header.scrimAlpha <= 0.06f)
        assertEquals(0x00FFFFFF, p.clock.shadow.color and 0x00FFFFFF)
        assertEquals(0x00FFFFFF, p.header.shadow.color and 0x00FFFFFF)
        assertEquals(0x00FFFFFF, p.hero.titleShadow.color and 0x00FFFFFF)
        assertEquals(0x00FFFFFF, p.caption.shadow.color and 0x00FFFFFF)
    }

    @Test fun busyMixedBrightSceneStaysLuminousWhiteOverAtmosphericScrim() {
        val snowyForest = WallpaperTone(
            accent = 0xFF93C5FD.toInt(),
            topLuminance = 0.66f,
            heroLuminance = 0.58f,
            topDarkFraction = 0.28f,
            heroDarkFraction = 0.30f,
            bottomLuminance = 0.50f,
            bottomDarkFraction = 0.25f
        )
        val p = DesktopToneEngine.resolve(snowyForest)
        assertFalse(p.clock.darkInk)
        assertFalse(p.header.darkInk)
        assertFalse(p.hero.darkInk)
        assertFalse(p.gridLabel.brightBottom)

        assertTrue(rgbLuma(p.clock.gradientTop) > 200)
        assertTrue(rgbLuma(p.header.greeting) > 200)
        assertTrue(p.header.scrimAlpha >= 0.80f)
        assertEquals(0x00000000, p.header.shadow.color and 0x00FFFFFF)
    }

    @Test fun darkAccentedSceneHarmonizesAllLayersAndHonorsHeaderWhiteOption() {
        val aurora = WallpaperTone(
            accent = 0xFF22C55E.toInt(),
            topLuminance = 0.22f,
            heroLuminance = 0.18f,
            topDarkFraction = 0.72f,
            heroDarkFraction = 0.78f,
            bottomLuminance = 0.14f,
            bottomDarkFraction = 0.82f
        )
        val p = DesktopToneEngine.resolve(aurora)
        assertFalse(p.clock.darkInk)
        // Green channel dominates in aurora-tinted porcelain clock & hero meta.
        assertTrue(((p.clock.gradientBot ushr 8) and 0xFF) > ((p.clock.gradientBot ushr 16) and 0xFF))
        assertTrue(((p.hero.dotActive ushr 8) and 0xFF) > ((p.hero.dotActive ushr 16) and 0xFF))
        assertEquals(0x00000000, p.clock.shadow.color and 0x00FFFFFF)

        val whiteHeader = DesktopToneEngine.resolveHeader(aurora, HeaderDefaults(headerWhite = true))
        assertEquals(0xFFFFFFFF.toInt(), whiteHeader.greeting)
        assertEquals(0xFFFFFFFF.toInt(), whiteHeader.date)
        assertEquals(0xFFFFFFFF.toInt(), whiteHeader.divider)
    }

    @Test fun ambientToneForAppIsStrictlyDarkGroundAndTuned() {
        val tone = DesktopToneEngine.ambientToneForApp(0xFF1D4ED8.toInt())
        assertFalse(tone.isBrightTop)
        assertFalse(tone.isBrightHero)
        assertFalse(tone.isBrightBottom)
        assertNotEquals(0, tone.accent)
        assertEquals(0, DesktopToneEngine.ambientToneForApp(0).accent)
    }
}

class FocusAnchorTest {
    @Test fun aScrollDoesNotMoveTheSpringDestinationInContentSpace() {
        val anchor = FocusAnchor()
        anchor.reset(400f, 800f)
        anchor.scrollBy(0, 317)
        assertEquals(483f, anchor.y, 0f)
        assertEquals(800f, anchor.contentY(), 0f)
        assertFalse(anchor.moveTo(400f, 483f))
    }

    @Test fun switchingTilesMidScrollUsesTheNewTileWithoutLosingScrollOffset() {
        val anchor = FocusAnchor()
        anchor.reset(400f, 800f)
        anchor.scrollBy(0, 200)
        assertTrue(anchor.moveTo(800f, 900f))
        assertEquals(1100f, anchor.contentY(), 0f)
        anchor.scrollBy(0, -100)
        assertEquals(1100f, anchor.contentY(), 0f)
        assertEquals(1000f, anchor.y, 0f)
    }

    @Test fun horizontalAndVerticalScrollCanReverseIndependently() {
        val anchor = FocusAnchor()
        anchor.reset(300f, 700f)
        anchor.scrollBy(200, 100)
        anchor.scrollBy(-50, -40)
        assertEquals(300f, anchor.contentX(), 0f)
        assertEquals(700f, anchor.contentY(), 0f)
        assertEquals(150f, anchor.x, 0f)
        assertEquals(640f, anchor.y, 0f)
    }

    @Test fun returningFromAnotherWindowDoesNotInheritOldScrollCoordinates() {
        val anchor = FocusAnchor()
        anchor.reset(300f, 700f)
        anchor.scrollBy(100, 300)
        anchor.reset(100f, 200f)
        assertEquals(100f, anchor.contentX(), 0f)
        assertEquals(200f, anchor.contentY(), 0f)
        assertFalse(anchor.moveTo(100.2f, 200.3f))
        assertTrue(anchor.moveTo(102f, 202f))
    }
}

/** glass_style from config.xml or a theme: rim or halo by name, glass for anything else. */
class GlassStyleTest {
    @Test fun rimByNameAnyCase() {
        assertEquals(Config.GLASS_RIM, Config.glassStyle("rim"))
        assertEquals(Config.GLASS_RIM, Config.glassStyle(" Rim "))
    }

    @Test fun haloByNameAnyCase() {
        assertEquals(Config.GLASS_HALO, Config.glassStyle("halo"))
        assertEquals(Config.GLASS_HALO, Config.glassStyle("HALO "))
    }

    @Test fun anythingElseIsGlass() {
        assertEquals(Config.GLASS_DEFAULT, Config.glassStyle("glass"))
        assertEquals(Config.GLASS_DEFAULT, Config.glassStyle(""))
        assertEquals(Config.GLASS_DEFAULT, Config.glassStyle(null))
        assertEquals(Config.GLASS_DEFAULT, Config.glassStyle("frosted"))
    }
}

/** glow_style from config.xml or a theme: horizon by name, radial for anything else. */
class GlowStyleTest {
    @Test fun horizonByNameAnyCase() {
        assertEquals(Config.GLOW_HORIZON, Config.glowStyle("horizon"))
        assertEquals(Config.GLOW_HORIZON, Config.glowStyle(" Horizon "))
    }

    @Test fun anythingElseIsRadial() {
        assertEquals(Config.GLOW_RADIAL, Config.glowStyle("radial"))
        assertEquals(Config.GLOW_RADIAL, Config.glowStyle(""))
        assertEquals(Config.GLOW_RADIAL, Config.glowStyle(null))
        assertEquals(Config.GLOW_RADIAL, Config.glowStyle("aurora"))
    }
}

/** Reduced motion's spring: no bounce, and settled within 5 frames at 60 Hz for any move on a 1080p screen. */
class MotionTest {
    @Test fun reducedSpringSettlesWithinFiveFrames() {
        for (px in floatArrayOf(50f, 150f, 300f, 600f, 1000f, 1920f)) {
            val frames = SpringFrames.toSettle(
                Motion.REDUCED_STIFFNESS,
                SpringForce.DAMPING_RATIO_NO_BOUNCY,
                Motion.REDUCED_MIN_CHANGE,
                px
            )
            assertTrue("$px px took $frames frames", frames <= 5)
        }
    }

    @Test fun reducedAnimationsLastAtMost100ms() {
        assertTrue(Motion.REDUCED_MS <= 100)
        assertEquals(Motion.REDUCED_MS, Motion.duration(true, Motion.POPUP_DROP_IN_MS))
        assertEquals(Motion.POPUP_DROP_IN_MS, Motion.duration(false, Motion.POPUP_DROP_IN_MS))
    }

    @Test fun highlightSpringSpecsAreUnifiedAcrossModes() {
        assertEquals(Motion.HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV, Motion.highlightStiffness(true, true), 0.01f)
        assertEquals(Motion.HIGHLIGHT_OVERSHOOT_STIFFNESS, Motion.highlightStiffness(true, false), 0.01f)
        assertEquals(Motion.HIGHLIGHT_CRISP_STIFFNESS_ADV, Motion.highlightStiffness(false, true), 0.01f)
        assertEquals(Motion.HIGHLIGHT_CRISP_STIFFNESS, Motion.highlightStiffness(false, false), 0.01f)
        assertEquals(1f, Motion.highlightDamping(false, true), 0.001f)
        assertEquals(Motion.HIGHLIGHT_OVERSHOOT_DAMPING_ADV, Motion.highlightDamping(true, true), 0.001f)
        assertTrue(Motion.SHEEN_SWEEP_MS > 0 && Motion.SHEEN_SWEEP_MS <= 400)
        assertTrue(Motion.DOCK_LIGHT_STIFFNESS > 0f && Motion.TILE_TILT_DAMPING > 0f)
        // Harmonic spring lock: focused tile scale/lift & focus bezel share identical natural frequency.
        assertEquals(Motion.FOCUS_STIFFNESS, Motion.HIGHLIGHT_OVERSHOOT_STIFFNESS_ADV, 0.01f)
        assertEquals(Motion.FOCUS_DAMPING, Motion.HIGHLIGHT_OVERSHOOT_DAMPING_ADV, 0.001f)
    }

    @Test fun cardCornerRadiusMapsFullRangeIncludingCapsules() {
        assertEquals(0, Config.cardCornerRadiusDp(0))
        assertEquals(22, Config.cardCornerRadiusDp(Config.DEFAULT_CARD_RADIUS))
        assertEquals(50, Config.cardCornerRadiusDp(100))
        assertEquals(50, Config.cardCornerRadiusDp(150))
        // Natural geometric cap: half the tile height gives a true smooth pill capsule at 100%.
        val tileW = 360
        val tileH = AppAdapter.tileHeightPx(tileW)
        assertEquals(tileH * 0.5f, AppAdapter.cornerRadius(tileW, 2f, 80), 0.01f)
    }

    @Test fun tileArtworkEngineResolvesStylesAndScales() {
        assertEquals(
            com.gathin.tvhome.icons.TileArtworkEngine.STYLE_LIQUID_GLASS,
            com.gathin.tvhome.icons.TileArtworkEngine.resolveStyle(
                com.gathin.tvhome.icons.TileArtworkEngine.STYLE_LIQUID_GLASS,
                AppCustomizationManager.STYLE_DEFAULT,
                false
            )
        )
        assertEquals(
            com.gathin.tvhome.icons.TileArtworkEngine.STYLE_BANNER_16_9,
            com.gathin.tvhome.icons.TileArtworkEngine.resolveStyle(
                com.gathin.tvhome.icons.TileArtworkEngine.STYLE_LIQUID_GLASS,
                AppCustomizationManager.STYLE_BANNER_16_9,
                false
            )
        )
        assertTrue(com.gathin.tvhome.icons.TileArtworkEngine.usesIconComposition(AppCustomizationManager.STYLE_LIQUID_GLASS))
        assertTrue(com.gathin.tvhome.icons.TileArtworkEngine.usesIconComposition(AppCustomizationManager.STYLE_BRAND_PLATE))
        assertTrue(com.gathin.tvhome.icons.TileArtworkEngine.usesIconComposition(AppCustomizationManager.STYLE_MINIMAL_ICON))
        assertFalse(com.gathin.tvhome.icons.TileArtworkEngine.usesIconComposition(AppCustomizationManager.STYLE_BANNER_16_9))
        assertTrue(
            com.gathin.tvhome.icons.TileArtworkEngine.iconBoxSizePx(200, 118) >
                com.gathin.tvhome.icons.TileArtworkEngine.iconBoxSizePx(200, 100)
        )
        assertTrue(
            com.gathin.tvhome.icons.TileArtworkEngine.iconBoxSizePx(200, 100) >
                com.gathin.tvhome.icons.TileArtworkEngine.iconBoxSizePx(200, 85)
        )
    }

    @Test fun displayRefreshProfileAdaptsPhysicsFor30Hz60Hz120Hz() {
        assertEquals(DisplayRefreshProfile.LOW_30HZ, DisplayRefreshProfile.classify(30f))
        assertEquals(DisplayRefreshProfile.LOW_30HZ, DisplayRefreshProfile.classify(29.97f))
        assertEquals(DisplayRefreshProfile.STANDARD_60HZ, DisplayRefreshProfile.classify(60f))
        assertEquals(DisplayRefreshProfile.HIGH_120HZ, DisplayRefreshProfile.classify(120f))
        assertEquals(DisplayRefreshProfile.STANDARD_60HZ, DisplayRefreshProfile.classify(0f))

        // 30Hz damps micro-overshoot jitter and prevents ultra-short sub-5-frame cuts.
        assertTrue(DisplayRefreshProfile.LOW_30HZ.adaptDamping(0.82f, true) >= 0.94f)
        assertEquals(1f, DisplayRefreshProfile.LOW_30HZ.adaptDamping(0.82f, false), 0.001f)
        assertTrue(DisplayRefreshProfile.LOW_30HZ.adaptDurationMs(200) > 200)
        assertEquals(200, DisplayRefreshProfile.STANDARD_60HZ.adaptDurationMs(200))
        assertTrue(DisplayRefreshProfile.HIGH_120HZ.adaptDurationMs(200) < 200)

        try {
            Motion.configureDisplayRefreshRate(30f)
            assertEquals(DisplayRefreshProfile.LOW_30HZ, Motion.refreshProfile)
            assertTrue(Motion.duration(false, Motion.HERO_GLIDE_MS) > Motion.HERO_GLIDE_MS)
            assertEquals(Motion.REDUCED_MS, Motion.duration(true, Motion.HERO_GLIDE_MS))
        } finally {
            Motion.configureDisplayRefreshRate(60f)
        }
    }

    @Test fun edgeBumpAndSpatialDepthMathAreSignedAndBounded() {
        assertEquals(Motion.EDGE_BUMP_DP * 2f, Motion.edgeBumpOffsetPx(1, 2f), 0.001f)
        assertEquals(-Motion.EDGE_BUMP_DP * 2f, Motion.edgeBumpOffsetPx(-1, 2f), 0.001f)
        assertEquals(0f, Motion.edgeBumpOffsetPx(0, 2f), 0.001f)

        assertEquals(1f, Motion.depthScale(0f), 0.001f)
        assertEquals(Motion.DEPTH_PUSHBACK_SCALE, Motion.depthScale(1f), 0.001f)
        assertEquals(1f, Motion.depthScale(-2f), 0.001f)
        assertTrue(Motion.depthScale(5f) < Motion.DEPTH_PUSHBACK_SCALE)

        assertEquals(-Motion.DEPTH_PUSHBACK_SHIFT_DP * 2f, Motion.depthShiftPx(1f, 2f, rtl = false), 0.001f)
        assertEquals(Motion.DEPTH_PUSHBACK_SHIFT_DP * 2f, Motion.depthShiftPx(1f, 2f, rtl = true), 0.001f)
        assertEquals(0f, Motion.depthShiftPx(0f, 2f, rtl = false), 0.001f)
    }
}

/** Plain JVM tests for the sunset palette: anchors, interpolation and clamping. */
class SkyTest {
    @Test fun nightLooksTheSameAtBothEndsOfTheDay() {
        val first = Sky.at(0)
        val last = Sky.at(1439)
        assertEquals(first.top, last.top)
        assertEquals(first.mid, last.mid)
        assertEquals(first.bottom, last.bottom)
        assertEquals(0, last.sun)
    }

    @Test fun glowPeaksAtSunriseAndSunset() {
        assertTrue(Sky.at(450).sun > Sky.at(780).sun) // 07:30 sunrise vs 13:00 day
        assertTrue(Sky.at(1140).sun > Sky.at(1260).sun) // 19:00 sunset vs 21:00 dusk
        assertTrue(Sky.at(1140).sun > Sky.at(450).sun) // the evening is the warmest moment
        assertEquals(0, Sky.at(60).sun)
        assertEquals(0, Sky.at(1400).sun)
    }

    @Test fun theGlowTracksTheSunFromLeftToRight() {
        assertTrue(Sky.at(390).sunX < Sky.at(780).sunX)
        assertTrue(Sky.at(780).sunX < Sky.at(1140).sunX)
        assertTrue(Sky.at(780).sunX > 0.4f && Sky.at(780).sunX < 0.6f) // midday is near the centre
    }

    @Test fun coloursInterpolateBetweenAnchors() {
        val dawn = Sky.at(390)
        val sunrise = Sky.at(450)
        val half = Sky.at(420)
        assertEquals(ColorEngine.lerpArgb(dawn.top, sunrise.top, 0.5f), half.top)
        assertNotEquals(dawn.top, half.top)
        assertNotEquals(sunrise.top, half.top)
    }

    @Test fun timeIsClampedAndAnsweredEveryMinuteOfTheDay() {
        assertEquals(Sky.at(0).top, Sky.at(-30).top)
        assertEquals(Sky.at(1440).top, Sky.at(4000).top)
        for (minute in 0 until 1440 step 5) {
            val p = Sky.at(minute)
            val top = luma(p.top)
            val mid = luma(p.mid)
            // The header and the clock sit on the top two thirds; they stay on dark ground all day.
            assertTrue("top too bright at $minute", top < 0.4)
            assertTrue("mid too bright at $minute", mid < 0.4)
        }
        assertEquals(1439, Sky.minuteOfDay(23, 59))
        assertEquals(0, Sky.minuteOfDay(0, 0))
    }

    /** Rough relative brightness of an opaque ARGB colour, 0 to 1. */
    private fun luma(color: Int): Double =
        (0.2126 * ((color shr 16) and 0xFF) + 0.7152 * ((color shr 8) and 0xFF) + 0.0722 * (color and 0xFF)) / 255.0
}

class TileMotionTest {
    @Test fun neighborInfluenceDecaysByDistance() {
        assertEquals(0f, TileMotion.influence(0, -1), 0.001f)
        assertEquals(1f, TileMotion.influence(2, 2), 0.001f)
        assertEquals(0.32f, TileMotion.influence(1, 2), 0.001f)
        assertEquals(0.32f, TileMotion.influence(3, 2), 0.001f)
        assertEquals(0.06f, TileMotion.influence(0, 2), 0.001f)
        assertEquals(0f, TileMotion.influence(5, 2), 0.001f)
    }

    @Test fun directionalTiltIsBounded() {
        assertEquals(0f, TileMotion.tiltDegrees(0f), 0.001f)
        assertEquals(TileMotion.MAX_TILT_DEG, TileMotion.tiltDegrees(2.5f), 0.001f)
        assertEquals(-TileMotion.MAX_TILT_DEG, TileMotion.tiltDegrees(-2.5f), 0.001f)
        assertEquals(TileMotion.MAX_TILT_DEG * 0.5f, TileMotion.tiltDegrees(0.5f), 0.001f)
    }

    @Test fun innerParallaxStaysWithinMaxPx() {
        assertEquals(5f, TileMotion.parallaxOffset(1.8f, 5f), 0.001f)
        assertEquals(-5f, TileMotion.parallaxOffset(-1.8f, 5f), 0.001f)
        assertEquals(-2.5f, TileMotion.parallaxOffset(-0.5f, 5f), 0.001f)
    }
}

/** Plain JVM tests for fade_rows: how tall the fade at the grid's top edge is for a given scroll. */
class TopFadeTest {
    @Test fun theDockAtRestIsUntouched() {
        assertEquals(0f, TopFade.height(0, 72f), 0f)
        assertEquals(0f, TopFade.height(-5, 72f), 0f) // an overscroll never fades anything
    }

    @Test fun theFadeGrowsInWithTheFirstPixelsOfScrolling() {
        assertEquals(10f, TopFade.height(10, 72f), 0f)
        assertEquals(71f, TopFade.height(71, 72f), 0f)
    }

    @Test fun thenItStaysAtItsFullLength() {
        assertEquals(72f, TopFade.height(72, 72f), 0f)
        assertEquals(72f, TopFade.height(5000, 72f), 0f)
    }
}

class OpticalGlassTest {
    @Test fun blendAmbientPreservesAlphaAndZeroAccentIsNoOp() {
        val base = 0xCE191D26.toInt()
        assertEquals(base, OpticalGlass.blendAmbient(base, 0, 0.08f))
        assertEquals(base, OpticalGlass.blendAmbient(base, 0xFF7DD3FC.toInt(), 0f))
        val tinted = OpticalGlass.blendAmbient(base, 0xFF7DD3FC.toInt(), 0.10f)
        assertEquals(0xCE, (tinted ushr 24) and 0xFF)
        assertTrue(((tinted ushr 16) and 0xFF) > ((base ushr 16) and 0xFF))
        assertTrue((tinted and 0xFF) > (base and 0xFF))
    }

    @Test fun fresnelColorsClampAndCarryWhiteRgb() {
        val colors = OpticalGlass.fresnelColors(0x8E, 0x2A, 0x14, 0x2E)
        assertEquals(4, colors.size)
        assertEquals(0x8EFFFFFF.toInt(), colors[0])
        assertEquals(0x2AFFFFFF, colors[1])
        assertEquals(0x14FFFFFF, colors[2])
        assertEquals(0x2EFFFFFF, colors[3])
    }
}
