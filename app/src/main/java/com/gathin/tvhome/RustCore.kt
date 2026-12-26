package com.gathin.tvhome

import android.graphics.Bitmap

/**
 * Zero-EGL, zero-thread, zero-copy JNI bridge to `libaura_engine.so` (pure Rust native core).
 * Offloads Aura's real hot paths directly onto native ARM machine code:
 * - Zero-copy in-place `AndroidBitmap_lockPixels` image filters (`DockBackdrop`, `HeroArt`, `OpticalGlass`).
 * - Zero-copy native `Bitmap` color & icon-plate analysis (`ColorEngine`).
 * - Single-call POSIX `/proc` + `cpuidle` + `statvfs` system telemetry (`SystemStatsMonitor`).
 * - Native `f64` astronomical & lunisolar math (`Lunar`, `Sun`).
 *
 * Gracefully falls back to pure-Kotlin implementations on desktop JVM unit tests or rare unsupported ABIs.
 */
internal object RustCore {
    const val CPU_MODE_NONE = 0L
    const val CPU_MODE_PROC_STAT = 1L
    const val CPU_MODE_CPUIDLE = 2L

    val available: Boolean = try {
        System.loadLibrary("aura_engine")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun blurBitmapInPlace(bitmap: Bitmap, radius: Int): Boolean =
        available && nativeBlurBitmapInPlace(bitmap, radius)

    fun heroArtInPlace(bitmap: Bitmap, saturation: Float): Boolean =
        available && nativeHeroArtInPlace(bitmap, saturation)

    fun fillMicroGrainInPlace(bitmap: Bitmap): Boolean =
        available && nativeFillMicroGrainInPlace(bitmap)

    fun extractWallpaperAccent(bitmap: Bitmap): Int? =
        if (available) nativeExtractWallpaperAccent(bitmap) else null

    fun extractDominantColor(bitmap: Bitmap, size: Int): Int? =
        if (available) nativeExtractDominantColor(bitmap, size) else null

    fun extractVividColor(bitmap: Bitmap, size: Int): Int? =
        if (available) nativeExtractVividColor(bitmap, size) else null

    /** Packs `(topArgb << 32) | (bottomArgb & 0xFFFFFFFF)` or returns `0L` if no uniform plate exists. */
    fun extractIconPlatePacked(bitmap: Bitmap, iconShare: Float): Long? =
        if (available) nativeExtractIconPlate(bitmap, iconShare) else null

    fun sampleSystemStats(dataPath: String, skipProcStat: Boolean, out: LongArray): Boolean =
        available && out.size >= 5 && nativeSampleSystemStats(dataPath, skipProcStat, out)

    fun lunarFromSolar(dd: Int, mm: Int, yy: Int, tz: Double): IntArray? {
        if (!available) return null
        val p = nativeLunarFromSolar(dd, mm, yy, tz)
        return intArrayOf(
            (p and 0xFFL).toInt(),
            ((p ushr 8) and 0xFFL).toInt(),
            ((p ushr 16) and 0xFFFF_FFFFL).toInt(),
            ((p ushr 48) and 0xFFL).toInt()
        )
    }

    fun sunRiseSet(dayOfYear: Int, latitude: Double, longitude: Double, tzOffsetMin: Int): Pair<Boolean, IntArray?> {
        if (!available) return Pair(false, null)
        val p = nativeSunRiseSet(dayOfYear, latitude, longitude, tzOffsetMin)
        if (p == Long.MIN_VALUE) return Pair(true, null)
        return Pair(true, intArrayOf((p ushr 32).toInt(), (p and 0xFFFF_FFFFL).toInt()))
    }

    @JvmStatic external fun nativeBlurBitmapInPlace(bitmap: Bitmap, radius: Int): Boolean
    @JvmStatic external fun nativeHeroArtInPlace(bitmap: Bitmap, saturation: Float): Boolean
    @JvmStatic external fun nativeFillMicroGrainInPlace(bitmap: Bitmap): Boolean
    @JvmStatic external fun nativeExtractWallpaperAccent(bitmap: Bitmap): Int
    @JvmStatic external fun nativeExtractDominantColor(bitmap: Bitmap, size: Int): Int
    @JvmStatic external fun nativeExtractVividColor(bitmap: Bitmap, size: Int): Int
    @JvmStatic external fun nativeExtractIconPlate(bitmap: Bitmap, iconShare: Float): Long
    @JvmStatic external fun nativeSampleSystemStats(dataPath: String, skipProcStat: Boolean, outLongs: LongArray): Boolean
    @JvmStatic external fun nativeLunarFromSolar(dd: Int, mm: Int, yy: Int, tz: Double): Long
    @JvmStatic external fun nativeSunRiseSet(dayOfYear: Int, latitude: Double, longitude: Double, tzOffsetMin: Int): Long
}
