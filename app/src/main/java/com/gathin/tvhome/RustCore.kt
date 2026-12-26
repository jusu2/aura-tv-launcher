package com.gathin.tvhome

import com.gathin.tvhome.wallpaper.DockBackdrop
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.HeroArt
import com.gathin.tvhome.glass.OpticalGlass
import com.gathin.tvhome.platform.SystemStatsMonitor
import android.graphics.Bitmap

/**
 * Single Source of Truth JNI bridge to `libaura_engine.so` (pure Rust native core).
 * Zero EGL contexts, zero extra threads, zero pixel-array copies:
 * - In-place `AndroidBitmap_lockPixels` image filters (`DockBackdrop`, `HeroArt`, `OpticalGlass`).
 * - Zero-copy native `Bitmap` (`RGBA_8888` & `RGB_565`) color & icon-plate analysis (`ColorEngine`).
 * - Single-call POSIX `/proc` + `cpuidle` + `statvfs` system telemetry (`SystemStatsMonitor`).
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

    @JvmStatic external fun nativeBlurBitmapInPlace(bitmap: Bitmap, radius: Int): Boolean
    @JvmStatic external fun nativeHeroArtInPlace(bitmap: Bitmap, saturation: Float): Boolean
    @JvmStatic external fun nativeFillMicroGrainInPlace(bitmap: Bitmap): Boolean
    @JvmStatic external fun nativeExtractWallpaperAccent(bitmap: Bitmap): Int
    @JvmStatic external fun nativeExtractDominantColor(bitmap: Bitmap, size: Int): Int
    @JvmStatic external fun nativeExtractVividColor(bitmap: Bitmap, size: Int): Int
    @JvmStatic external fun nativeExtractIconPlate(bitmap: Bitmap, iconShare: Float): Long
    @JvmStatic external fun nativeSampleSystemStats(dataPath: String, skipProcStat: Boolean, outLongs: LongArray): Boolean
}
