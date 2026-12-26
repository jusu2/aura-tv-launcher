package com.gathin.tvhome.settings

import com.gathin.tvhome.Config
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
/**
 * Classifies launcher Config diffs into NONE, HOT_RELOAD, or RECREATE.
 * Structural equality is derived automatically from Config's data-class fields so adding any new
 * Config field can never silently skip recreation.
 */
internal data class SettingsDiff(
    val action: Action,
    val wallpaperChanged: Boolean,
    val dockOpacityChanged: Boolean,
    val cardCornerRadiusChanged: Boolean,
    val iconStyleChanged: Boolean = false
) {
    enum class Action { NONE, HOT_RELOAD, RECREATE }

    companion object {
        private val NONE_DIFF = SettingsDiff(Action.NONE, false, false, false, false)
        private val RECREATE_DIFF = SettingsDiff(Action.RECREATE, true, true, true, true)

        fun compare(prev: Config?, next: Config?): SettingsDiff {
            if (prev == null || next == null) return RECREATE_DIFF
            if (prev === next || prev.structuralEquals(next)) return NONE_DIFF
            val normalizedPrev = prev.copy(
                wallpaperEnabled = next.wallpaperEnabled,
                wallpaperSource = next.wallpaperSource,
                wallpaperRotationMinutes = next.wallpaperRotationMinutes,
                wallpaperDim = next.wallpaperDim,
                wallpaperOrder = next.wallpaperOrder,
                wallpaperCaptions = next.wallpaperCaptions,
                wallpaper = next.wallpaper,
                wallpapers = next.wallpapers,
                wallpaperMoods = next.wallpaperMoods,
                dockOpacity = next.dockOpacity,
                cardCornerRadius = next.cardCornerRadius,
                iconStyle = next.iconStyle
            )
            if (!normalizedPrev.structuralEquals(next)) return RECREATE_DIFF
            val wallpaperChanged = prev.wallpaperEnabled != next.wallpaperEnabled
                || prev.wallpaperSource != next.wallpaperSource
                || prev.wallpaperRotationMinutes != next.wallpaperRotationMinutes
                || prev.wallpaperDim != next.wallpaperDim
                || prev.wallpaperOrder != next.wallpaperOrder
                || prev.wallpaperCaptions != next.wallpaperCaptions
                || prev.wallpaper != next.wallpaper
                || prev.wallpapers != next.wallpapers
            val dockOpacityChanged = prev.dockOpacity != next.dockOpacity
            val radiusChanged = prev.cardCornerRadius != next.cardCornerRadius
            val iconStyleChanged = prev.iconStyle != next.iconStyle
            return if (!wallpaperChanged && !dockOpacityChanged && !radiusChanged && !iconStyleChanged) NONE_DIFF
            else SettingsDiff(Action.HOT_RELOAD, wallpaperChanged, dockOpacityChanged, radiusChanged, iconStyleChanged)
        }
    }
}
