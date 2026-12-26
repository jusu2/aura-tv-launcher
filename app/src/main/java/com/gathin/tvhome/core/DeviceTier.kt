package com.gathin.tvhome.core

import android.app.ActivityManager
import android.content.Context

/**
 * Automatic hardware capability classification for zero-configuration smooth 60fps across
 * fragmented TV boxes (from 1 GB low-RAM sticks to 4 GB flagship Android TVs).
 */
object DeviceTier {
    enum class Tier { LOW, STANDARD, HIGH }

    const val LOW_RAM_THRESHOLD_MB = 1536L
    const val HIGH_RAM_THRESHOLD_MB = 3072L

    @Volatile private var cachedTier: Tier? = null

    /** Pure hardware tier classifier for unit tests and runtime detection. */
    fun classify(totalRamMb: Long, isLowRamDevice: Boolean, cpuCores: Int): Tier = when {
        isLowRamDevice || (totalRamMb in 1..LOW_RAM_THRESHOLD_MB) -> Tier.LOW
        totalRamMb >= HIGH_RAM_THRESHOLD_MB && cpuCores >= 4 -> Tier.HIGH
        else -> Tier.STANDARD
    }

    fun detect(context: Context): Tier {
        cachedTier?.let { return it }
        val tier = try {
            val am = context.applicationContext.getSystemService(ActivityManager::class.java)
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalMb = memInfo.totalMem / (1024L * 1024L)
            val lowRam = am?.isLowRamDevice == true
            val cores = Runtime.getRuntime().availableProcessors()
            classify(totalMb, lowRam, cores)
        } catch (_: Throwable) {
            Tier.STANDARD
        }
        cachedTier = tier
        return tier
    }

    fun isLowTier(context: Context): Boolean = detect(context) == Tier.LOW
}
