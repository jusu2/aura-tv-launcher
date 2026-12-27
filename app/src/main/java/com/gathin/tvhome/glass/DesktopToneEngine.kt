package com.gathin.tvhome.glass

import android.graphics.Color
import android.widget.TextView

/**
 * Single-source-of-truth desktop typography, contrast, scrim, and drop-shadow token engine.
 *
 * Pure value-object design (zero static View references, 100% pure-JVM unit-testable):
 * translates a [WallpaperTone] (3-band effective Rec.709 luminance + dark-pixel ratio + accent)
 * into immutable per-layer palettes consumed uniformly by Clock, Header, Hero Shelf, Grid Labels,
 * Wallpaper Caption, and Dock Page Dots — eliminating scattered hardcoded ARGB alphas and shadow specs.
 */
internal data class TextShadowSpec(
    val radiusDp: Float,
    val dyDp: Float,
    val color: Int
)

internal fun TextView.applyTextShadow(spec: TextShadowSpec, density: Float) {
    setShadowLayer(spec.radiusDp * density, 0f, spec.dyDp * density, spec.color)
}

internal data class HeaderDefaults(
    val headerWhite: Boolean = false,
    val greeting: Int = 0xCCFFFFFF.toInt(),
    val poetry: Int = 0xCCFFFFFF.toInt(),
    val lunar: Int = 0x99FFFFFF.toInt(),
    val ampm: Int = 0xA8FFFFFF.toInt(),
    val stats: Int = 0x8AFFFFFF.toInt()
)

internal data class ClockToneTokens(
    val gradientTop: Int,
    val gradientMid: Int,
    val gradientBot: Int,
    val colonColor: Int,
    val shadow: TextShadowSpec,
    val darkInk: Boolean
)

internal data class HeaderToneTokens(
    val greeting: Int,
    val poetry: Int,
    val divider: Int,
    val date: Int,
    val lunar: Int,
    val ampm: Int,
    val stats: Int,
    val scrimAlpha: Float,
    val shadow: TextShadowSpec,
    val ampmShadow: TextShadowSpec,
    val statsShadow: TextShadowSpec,
    val darkInk: Boolean,
    val applyCalendarAlways: Boolean
)

internal data class HeroToneTokens(
    val primary: Int,
    val meta: Int,
    val metaStrong: Int,
    val dotActive: Int,
    val dotIdle: Int,
    val titleShadow: TextShadowSpec,
    val metaShadow: TextShadowSpec,
    val darkInk: Boolean
)

internal data class GridLabelToneTokens(
    val brightBottom: Boolean,
    val darkColor: Int,
    val lightColor: Int,
    val darkShadow: TextShadowSpec,
    val lightShadow: TextShadowSpec
)

internal data class CaptionToneTokens(
    val color: Int,
    val shadow: TextShadowSpec
)

internal data class DockDotsToneTokens(
    val idle: Int,
    val active: Int
)

internal data class DesktopPalette(
    val accent: Int,
    val clock: ClockToneTokens,
    val header: HeaderToneTokens,
    val hero: HeroToneTokens,
    val gridLabel: GridLabelToneTokens,
    val caption: CaptionToneTokens,
    val dockDots: DockDotsToneTokens
)

internal object DesktopToneEngine {

    private val SHADOW_BRIGHT_CLOCK = TextShadowSpec(7f, 1f, 0xA8FFFFFF.toInt())
    private val SHADOW_DARK_CLOCK = TextShadowSpec(7f, 2f, 0x8C000000.toInt())

    private val SHADOW_BRIGHT_HEADER = TextShadowSpec(6f, 1f, 0xA8FFFFFF.toInt())
    private val SHADOW_MIXED_HEADER = TextShadowSpec(7f, 1f, 0xB4000000.toInt())
    private val SHADOW_DARK_HEADER = TextShadowSpec(5f, 1f, 0x82000000.toInt())

    private val SHADOW_BRIGHT_HERO_TITLE = TextShadowSpec(5.5f, 1f, 0x96FFFFFF.toInt())
    private val SHADOW_BRIGHT_HERO_META = TextShadowSpec(4f, 1f, 0x88FFFFFF.toInt())
    private val SHADOW_DARK_HERO_TITLE = TextShadowSpec(6f, 2f, 0x88000000.toInt())
    private val SHADOW_DARK_HERO_META = TextShadowSpec(4.5f, 1f, 0x7A000000)

    private val SHADOW_BRIGHT_GRID_LABEL = TextShadowSpec(4f, 1f, 0x80FFFFFF.toInt())
    private val SHADOW_DARK_GRID_LABEL = TextShadowSpec(4.5f, 1.2f, 0x96000000.toInt())

    private val SHADOW_BRIGHT_CAPTION = TextShadowSpec(4f, 1f, 0x88FFFFFF.toInt())
    private val SHADOW_DARK_CAPTION = TextShadowSpec(5f, 1f, 0xCC000000.toInt())

    val DEFAULT_HEADER = HeaderDefaults()

    /** Builds a strictly dark-ground ambient tone from an app tile's extracted brand color. */
    fun ambientToneForApp(appColor: Int): WallpaperTone {
        val tuned = if (appColor == 0) 0 else ColorEngine.tuneAccentForHeader(appColor)
        return WallpaperTone(
            accent = tuned,
            topLuminance = 0f,
            heroLuminance = 0f,
            topDarkFraction = 1f,
            heroDarkFraction = 1f,
            bottomLuminance = 0f,
            bottomDarkFraction = 1f
        )
    }

    /** Resolves all six desktop typography & indicator layers in one consistent pass. */
    fun resolve(tone: WallpaperTone, headerDefaults: HeaderDefaults = DEFAULT_HEADER): DesktopPalette =
        DesktopPalette(
            accent = tone.accent,
            clock = resolveClock(tone),
            header = resolveHeader(tone, headerDefaults),
            hero = resolveHero(tone),
            gridLabel = resolveGridLabels(tone),
            caption = resolveCaption(tone),
            dockDots = resolveDockDots(tone)
        )

    fun resolveClock(tone: WallpaperTone): ClockToneTokens =
        resolveClock(tone.accent, tone.isBrightTop)

    fun resolveClock(accent: Int, useDarkInk: Boolean): ClockToneTokens {
        if (useDarkInk) {
            val baseInk = ColorEngine.deepHarmonicInk(accent)
            return ClockToneTokens(
                gradientTop = ColorEngine.withAlpha(baseInk, 0xF5),
                gradientMid = ColorEngine.withAlpha(ColorEngine.liftTowardsWhite(baseInk, 0.08f), 0xEB),
                gradientBot = ColorEngine.withAlpha(ColorEngine.liftTowardsWhite(baseInk, 0.16f), 0xDE),
                colonColor = ColorEngine.withAlpha(baseInk, 0x88),
                shadow = SHADOW_BRIGHT_CLOCK,
                darkInk = true
            )
        }
        return if (accent == 0) {
            ClockToneTokens(
                gradientTop = 0xFFFFFFFF.toInt(),
                gradientMid = 0xFFF2F5FA.toInt(),
                gradientBot = 0xFFDCE5F2.toInt(),
                colonColor = 0x8CFFFFFF.toInt(),
                shadow = SHADOW_DARK_CLOCK,
                darkInk = false
            )
        } else {
            ClockToneTokens(
                gradientTop = ColorEngine.luminousHarmonicTint(accent, 0.16f),
                gradientMid = ColorEngine.luminousHarmonicTint(accent, 0.34f),
                gradientBot = ColorEngine.luminousHarmonicTint(accent, 0.50f),
                colonColor = ColorEngine.withAlpha(ColorEngine.luminousHarmonicTint(accent, 0.34f), 0xA4),
                shadow = SHADOW_DARK_CLOCK,
                darkInk = false
            )
        }
    }

    fun resolveHeader(tone: WallpaperTone, defaults: HeaderDefaults = DEFAULT_HEADER): HeaderToneTokens {
        val accent = tone.accent
        if (tone.isBrightTop) {
            val ink = ColorEngine.deepHarmonicInk(accent)
            val s = SHADOW_BRIGHT_HEADER
            return HeaderToneTokens(
                greeting = ColorEngine.withAlpha(ink, 0xEA),
                poetry = ColorEngine.withAlpha(ink, 0xDC),
                divider = ColorEngine.withAlpha(ink, 0x4C),
                date = ColorEngine.withAlpha(ink, 0xEE),
                lunar = ColorEngine.withAlpha(ink, 0xC0),
                ampm = ColorEngine.withAlpha(ink, 0xCC),
                stats = ColorEngine.withAlpha(ink, 0xB8),
                scrimAlpha = 0.04f,
                shadow = s,
                ampmShadow = scaledShadow(s, 0.85f),
                statsShadow = scaledShadow(s, 0.80f),
                darkInk = true,
                applyCalendarAlways = false
            )
        }
        val mixed = tone.isMixedBrightTop
        val s = if (mixed) SHADOW_MIXED_HEADER else SHADOW_DARK_HEADER
        if (accent == 0) {
            return HeaderToneTokens(
                greeting = defaults.greeting,
                poetry = defaults.poetry,
                divider = if (defaults.headerWhite) Color.WHITE else 0x38FFFFFF,
                date = if (defaults.headerWhite) Color.WHITE else 0xB8FFFFFF.toInt(),
                lunar = defaults.lunar,
                ampm = if (defaults.headerWhite) Color.WHITE else defaults.ampm,
                stats = defaults.stats,
                scrimAlpha = if (mixed) 0.78f else 0.82f,
                shadow = s,
                ampmShadow = scaledShadow(s, 0.85f),
                statsShadow = scaledShadow(s, 0.80f),
                darkInk = false,
                applyCalendarAlways = true
            )
        }
        val tintHi = ColorEngine.luminousHarmonicTint(accent, if (mixed) 0.18f else 0.30f)
        val tintMid = ColorEngine.luminousHarmonicTint(accent, if (mixed) 0.22f else 0.38f)
        val tintDiv = ColorEngine.luminousHarmonicTint(accent, 0.48f)
        return HeaderToneTokens(
            greeting = if (defaults.headerWhite) Color.WHITE else ColorEngine.withAlpha(tintMid, 0xF2),
            poetry = if (defaults.headerWhite) Color.WHITE else ColorEngine.withAlpha(tintHi, if (mixed) 0xEB else 0xDC),
            divider = if (defaults.headerWhite) Color.WHITE else ColorEngine.withAlpha(tintDiv, 0x62),
            date = if (defaults.headerWhite) Color.WHITE else ColorEngine.withAlpha(tintHi, 0xF2),
            lunar = ColorEngine.withAlpha(tintMid, 0xBE),
            ampm = if (defaults.headerWhite) Color.WHITE else ColorEngine.withAlpha(tintMid, 0xC4),
            stats = ColorEngine.withAlpha(tintHi, 0xA8),
            scrimAlpha = if (mixed) 0.88f else 0.76f,
            shadow = s,
            ampmShadow = scaledShadow(s, 0.85f),
            statsShadow = scaledShadow(s, 0.80f),
            darkInk = false,
            applyCalendarAlways = false
        )
    }

    fun resolveHero(tone: WallpaperTone): HeroToneTokens {
        if (tone.isBrightHero) {
            val ink = ColorEngine.deepHarmonicInk(tone.accent)
            return HeroToneTokens(
                primary = ColorEngine.withAlpha(ink, 0xF5),
                meta = ColorEngine.withAlpha(ink, 0xC6),
                metaStrong = ColorEngine.withAlpha(ink, 0xFA),
                dotActive = ColorEngine.withAlpha(ink, 0xE2),
                dotIdle = ColorEngine.withAlpha(ink, 0x4C),
                titleShadow = SHADOW_BRIGHT_HERO_TITLE,
                metaShadow = SHADOW_BRIGHT_HERO_META,
                darkInk = true
            )
        }
        val titleTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.16f)
        val metaTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.28f)
        val dotTint = if (tone.accent == 0) 0xFFFFFFFF.toInt() else ColorEngine.luminousHarmonicTint(tone.accent, 0.36f)
        return HeroToneTokens(
            primary = ColorEngine.withAlpha(titleTint, 0xFF),
            meta = ColorEngine.withAlpha(metaTint, 0xC8),
            metaStrong = ColorEngine.withAlpha(titleTint, 0xFF),
            dotActive = ColorEngine.withAlpha(dotTint, 0xF4),
            dotIdle = 0x4CFFFFFF,
            titleShadow = SHADOW_DARK_HERO_TITLE,
            metaShadow = SHADOW_DARK_HERO_META,
            darkInk = false
        )
    }

    fun resolveGridLabels(tone: WallpaperTone): GridLabelToneTokens {
        val darkColor = ColorEngine.withAlpha(ColorEngine.deepHarmonicInk(tone.accent), 0xEE)
        val lightColor = if (tone.accent == 0) 0xF2FFFFFF.toInt()
        else ColorEngine.withAlpha(ColorEngine.luminousHarmonicTint(tone.accent, 0.16f), 0xF4)
        return GridLabelToneTokens(
            brightBottom = tone.isBrightBottom,
            darkColor = darkColor,
            lightColor = lightColor,
            darkShadow = SHADOW_BRIGHT_GRID_LABEL,
            lightShadow = SHADOW_DARK_GRID_LABEL
        )
    }

    fun resolveCaption(tone: WallpaperTone): CaptionToneTokens {
        if (tone.isBrightBottom) {
            val ink = ColorEngine.deepHarmonicInk(tone.accent)
            return CaptionToneTokens(ColorEngine.withAlpha(ink, 0xCC), SHADOW_BRIGHT_CAPTION)
        }
        val tint = if (tone.accent == 0) 0xFFFFFFFF.toInt()
        else ColorEngine.luminousHarmonicTint(tone.accent, 0.22f)
        return CaptionToneTokens(ColorEngine.withAlpha(tint, 0xB8), SHADOW_DARK_CAPTION)
    }

    fun resolveDockDots(tone: WallpaperTone): DockDotsToneTokens {
        if (tone.isBrightBottom) {
            val ink = ColorEngine.deepHarmonicInk(tone.accent)
            return DockDotsToneTokens(
                idle = ColorEngine.withAlpha(ink, 0x48),
                active = ColorEngine.withAlpha(ink, 0xDC)
            )
        }
        return DockDotsToneTokens(idle = 0x4DFFFFFF, active = 0xEBFFFFFF.toInt())
    }

    private fun scaledShadow(base: TextShadowSpec, factor: Float): TextShadowSpec =
        TextShadowSpec(base.radiusDp * factor, base.dyDp, base.color)
}

/**
 * Activity-scoped single-point dispatcher for [DesktopPalette] updates (zero static View refs, zero leaks).
 * Replaces scattered per-consumer fan-out calls in MainActivity across wallpaper and app-ambient transitions.
 */
internal class DesktopToneCoordinator(
    private val headerDefaults: () -> HeaderDefaults,
    private val onHeader: (ClockToneTokens, HeaderToneTokens, Int, Boolean) -> Unit,
    private val onHero: (HeroToneTokens, Boolean) -> Unit,
    private val onGridLabels: (GridLabelToneTokens) -> Unit,
    private val onDockDots: (DockDotsToneTokens) -> Unit
) {
    fun dispatch(tone: WallpaperTone, animate: Boolean) {
        val palette = DesktopToneEngine.resolve(tone, headerDefaults())
        GlassSurface.updateAccent(palette.accent)
        onHeader(palette.clock, palette.header, palette.accent, animate)
        onHero(palette.hero, animate)
        onGridLabels(palette.gridLabel)
        onDockDots(palette.dockDots)
    }

    fun dispatchAppAmbient(appColor: Int, animate: Boolean) {
        if (appColor == 0) return
        dispatch(DesktopToneEngine.ambientToneForApp(appColor), animate)
    }
}
