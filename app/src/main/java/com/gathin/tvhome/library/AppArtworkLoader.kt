package com.gathin.tvhome.library

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import com.gathin.tvhome.ArtworkBudget
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.icons.AppCustomizationManager

/**
 * Single source of truth for loading and memory-capping TV banners and application icons
 * across the Home grid, tile edit dialog preview, App Library, and Top Bar shortcuts.
 */
internal object AppArtworkLoader {

    data class TileArtwork(
        val banner: Drawable?,
        val icon: Drawable?,
        val accent: Int,
        val backdropColors: IntArray?
    )

    /** Accepts widescreen TV banners (aspect >= 1.4) and scalable vector drawables without intrinsic size. */
    fun isBannerShaped(width: Int, height: Int): Boolean =
        width <= 0 || height <= 0 || width >= height * 1.4f

    fun loadBundledBanner(context: Context, name: String?): Drawable? {
        if (name == null || !name.startsWith("banner_")) return null
        val id = context.resources.getIdentifier(name, "drawable", context.packageName)
        return if (id != 0) context.getDrawable(id) else null
    }

    fun loadActivityBanner(context: Context, pm: PackageManager, ri: ResolveInfo): Drawable? {
        val ai = ri.activityInfo ?: return null
        val id = if (ai.banner != 0) ai.banner else ai.applicationInfo.banner
        var banner: Drawable? = if (id != 0) runCatching {
            val density = maxOf(DisplayMetrics.DENSITY_XHIGH, context.resources.displayMetrics.densityDpi)
            pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(id, density, null)
        }.getOrNull() else null
        if (banner == null) banner = runCatching { ai.loadBanner(pm) }.getOrNull()
        return banner?.takeIf { isBannerShaped(it.intrinsicWidth, it.intrinsicHeight) }
    }

    fun loadHighResIcon(context: Context, pm: PackageManager, ri: ResolveInfo): Drawable? {
        val ai = ri.activityInfo ?: return null
        val iconRes = if (ai.icon != 0) ai.icon else ai.applicationInfo.icon
        if (iconRes != 0) {
            val loaded = runCatching {
                val dpi = maxOf(DisplayMetrics.DENSITY_XXHIGH, context.resources.displayMetrics.densityDpi)
                pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(iconRes, dpi, null)
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return runCatching { ri.loadIcon(pm) }.getOrNull()
    }

    /** Loads a square app icon capped strictly to [maxPx] for App Library cards and Top Bar shortcuts. */
    fun loadCappedAppIcon(
        context: Context,
        pm: PackageManager,
        component: ComponentName?,
        pkg: String,
        maxPx: Int
    ): Drawable? {
        val raw = component?.let { runCatching { pm.getActivityIcon(it) }.getOrNull() }
            ?: runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
        return raw?.let { runCatching { ArtworkBudget.capBitmapDrawable(context.resources, it, maxPx, maxPx) }.getOrNull() }
    }

    /**
     * Unified artwork pipeline shared by Home tiles and the App Edit live preview:
     * Custom image -> Bundled banner -> Native TV 16:9 banner -> High-res icon + Rust harmonic plate.
     */
    fun loadTileArtwork(
        context: Context,
        pm: PackageManager,
        pkg: String,
        resolveInfo: ResolveInfo?,
        bundledBannerName: String? = null,
        allowBanner: Boolean = true,
        bannerMaxW: Int,
        bannerMaxH: Int,
        iconMax: Int,
        fixedAccent: Int = 0,
        iconShare: Float = 0.62f
    ): TileArtwork {
        var banner: Drawable? = AppCustomizationManager.getInstance(context)
            .getCustomDrawable(pkg, bannerMaxW, bannerMaxH)
        var icon: Drawable? = null

        if (banner == null && allowBanner) {
            val rawBanner = loadBundledBanner(context, bundledBannerName)
                ?: resolveInfo?.let { loadActivityBanner(context, pm, it) }
            banner = ArtworkBudget.capBitmapDrawable(context.resources, rawBanner, bannerMaxW, bannerMaxH)
        }

        if (banner == null) {
            val rawIcon = resolveInfo?.let { loadHighResIcon(context, pm, it) }
                ?: runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
            icon = ArtworkBudget.capBitmapDrawable(context.resources, rawIcon, iconMax, iconMax)
        }

        val accent = if (fixedAccent != 0) fixedAccent
        else if (banner == null) ColorEngine.extractDominantColor(icon)
        else ColorEngine.extractVividColor(banner)

        val plate = if (banner == null) {
            ColorEngine.buildTileBackdrop(
                icon,
                if (accent != 0) accent else ColorEngine.DEFAULT_BANNER_FALLBACK,
                iconShare
            )
        } else null

        return TileArtwork(banner, icon, accent, plate)
    }
}
