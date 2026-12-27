package com.gathin.tvhome

import com.gathin.tvhome.cards.Cards
import com.gathin.tvhome.glass.ColorEngine
import com.gathin.tvhome.glass.TileRimDrawable
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.library.LibraryApps
import com.gathin.tvhome.motion.LaunchMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.TileMotion
import com.gathin.tvhome.platform.AppLaunchRouter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.icons.TileArtworkEngine

/**
 * App tiles adapter: pinned dock (favourites + optional empty slots), approved module cards,
 * and alphabetical app grid with DiffUtil updates, artwork preservation, and per-tile spring motion.
 */
open class AppAdapter internal constructor(
    private val ctx: Context,
    private val listener: TileListener,
    private val dockSize: Int,
    cfg: Config
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface TileListener {
        fun onTileFocused(position: Int, card: View)
        fun onTileArtworkLoaded(position: Int)
        fun onTileVerticalKey(position: Int, keyCode: Int): Boolean
        fun onLibraryRequested()
        fun onLibraryFocused()
        fun onTileLongPress(position: Int, card: View)
        fun onLibraryUp()
    }

    class Entry {
        val kind: Int
        val label: String
        val component: ComponentName?
        val pkg: String
        val key: String
        var banner: Drawable?
        var icon: Drawable?
        var artworkSource: ResolveInfo? = null
        var artworkStyle: Int = 0
        var effectiveStyle: Int = TileArtworkEngine.STYLE_LIQUID_GLASS
        var iconScale: Int = TileArtworkEngine.ICON_SCALE_STANDARD
        var artworkState = ArtworkLoadState(true)
        var fixedAccent: Int
        val name: String
        var ambient: Int
        var backdrop: IntArray? = null
        var backdropDrawable: Drawable? = null

        constructor(label: String, component: ComponentName, banner: Drawable?, icon: Drawable?) :
            this(APP, label, component, banner, icon, null, 0)

        constructor(kind: Int, label: String, component: ComponentName, banner: Drawable?, icon: Drawable?, caption: String?, accent: Int) {
            this.kind = kind; this.label = label; this.component = component
            this.pkg = component.packageName; this.key = component.flattenToShortString()
            this.banner = banner; this.icon = icon
            this.name = if (caption == null) label else "$label · $caption"
            this.ambient = accent; this.fixedAccent = accent
        }

        /** Pure JVM test constructor without Android ComponentName. */
        constructor(kind: Int, label: String, pkg: String, key: String, accent: Int) {
            this.kind = kind; this.label = label; this.component = null
            this.pkg = pkg; this.key = key; this.banner = null; this.icon = null
            this.name = label; this.ambient = accent; this.fixedAccent = accent
        }

        companion object {
            const val APP = 0
            const val HOME_SETTINGS = 1
            const val CARD = 2
            const val EMPTY = 3
        }
    }

    class Snapshot(val entries: List<Entry>, val leanbackPackages: Set<String>)

    private val rowsBelowDock = cfg.rowsBelowDock
    private val dockTitle = cfg.dockTitle
    private val dockRow = cfg.dockRow
    private val singleRow = cfg.singleRow
    private val pagedDock = cfg.dockRow && !cfg.singleRow && cfg.rowsBelowDock == 0
    private val restNameAlpha = if (cfg.alwaysShowNames) 0.75f else 0f
    private val cinematic = cfg.cinematicHome
    private val favouriteRanks = HashMap<String, Int>().apply { cfg.dockApps.forEachIndexed { i, p -> putIfAbsent(p, i) } }
    private val fillDock = cfg.fillDock
    private val hidden = HashSet(cfg.hiddenApps)
    private val libraryPreload = HashSet(cfg.libraryApps)
    private val animations = cfg.animations
    private val advancedEffects = cfg.animations && cfg.advancedEffects
    private val showHomeSettings = cfg.showHomeSettingsShortcut
    private val showLibrary = LibraryApps.showPill(cfg.appLibrary, cfg.libraryButton, cfg.showLibraryPill)
    private val reducedMotion = cfg.reducedMotion
    private val focusOvershoot = cfg.focusOvershoot
    private val launchActions = cfg.launchActions
    private val tileMenu = cfg.tileMenu
    private val appLabels = cfg.appLabels
    private val appBanners = cfg.appBanners
    private val uniformTiles = cfg.uniformTiles
    private var globalIconStyle = cfg.iconStyle
    private var cardCornerRadius = Config.cardCornerRadiusDp(cfg.cardCornerRadius)
    private val cardSpacing = cfg.cardSpacing
    private val cardFocusScale = cfg.cardFocusScale
    private val dockBand = cfg.dockBand
    private val dockBandAll = cfg.dockBandAll
    private var dockOpacity = cfg.dockOpacity
    private var gridBottomBright = false
    private var gridLightLabelColor = 0xF2FFFFFF.toInt()
    private var gridDarkLabelColor = 0xEE141820.toInt()
    private val rtlAppGrid = ctx.resources.getBoolean(R.bool.rtl_app_grid)

    private var savedRanks: Map<String, Int> = emptyMap()
    private var savedDocked = -1
    private var reordering = false
    private var docked = 0
    private var emptySlots = 0
    private var leanbackPackages: Set<String> = HashSet()
    private val items = ArrayList<Entry>()
    private val tileIds = StableTileIds()
    private val fallbackIcon: Drawable? by lazy(LazyThreadSafetyMode.NONE) { ctx.getDrawable(R.drawable.ic_apps) }
    private val artworkMain = AppExecutors.main()
    @Volatile private var artworkGeneration = 0
    @Volatile private var artworkClosed = false
    @Volatile private var tileTargetW = 0
    @Volatile private var tileTargetH = 0
    private var attachedGrid: RecyclerView? = null
    private var lastMotionFocus = -1
    private val refreshMotion = Runnable { updateTileMotion(true) }

    init { setHasStableIds(true) }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) { attachedGrid = recyclerView }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        settleTileMotion(); lastMotionFocus = -1
        recyclerView.removeCallbacks(refreshMotion); attachedGrid = null
    }

    private fun isDockStyled(pos: Int) = dockRow && pos >= 0 && (singleRow || pagedDock || pos < dockSize)

    private fun updateTileMotion(animate: Boolean) {
        val grid = attachedGrid ?: return
        grid.removeCallbacks(refreshMotion)
        val focused = grid.focusedChild
        var pos = if (focused == null) -1 else grid.getChildAdapterPosition(focused)
        if (isLibraryAt(pos)) pos = -1
        val focusedDock = isDockStyled(pos)
        var dirX = 0; var dirY = 0
        val shouldImpulse = animate && pos >= 0 && lastMotionFocus >= 0 && pos != lastMotionFocus
        if (shouldImpulse) {
            if (singleRow) {
                val cmp = (pos - lastMotionFocus).compareTo(0)
                dirX = if (rtlAppGrid) -cmp else cmp
            } else {
                val cmp = ((pos % dockSize) - (lastMotionFocus % dockSize)).compareTo(0)
                dirX = if (rtlAppGrid) -cmp else cmp
                dirY = (pos / dockSize).compareTo(lastMotionFocus / dockSize)
            }
        }
        lastMotionFocus = pos
        for (i in 0 until grid.childCount) {
            val tile = grid.getChildViewHolder(grid.getChildAt(i)) as? Holder ?: continue
            val motion = tile.tileMotion ?: continue
            if (!tile.springMotionEnabled) continue
            val tp = tile.bindingAdapterPosition
            val sameRow = !pagedDock || (pos >= 0 && tp >= 0 && tp / dockSize == pos / dockSize)
            val weight = when {
                tp < 0 || tile.card.visibility != View.VISIBLE -> 0f
                isDockStyled(tp) && focusedDock && sameRow -> TileMotion.influence(tp, pos)
                tp == pos -> 1f
                else -> 0f
            }
            motion.moveTo(weight, animate)
            if (shouldImpulse && tp == pos) motion.impulse(dirX, dirY, true)
        }
    }

    fun settleTileMotion() {
        val grid = attachedGrid ?: return
        grid.removeCallbacks(refreshMotion)
        for (i in 0 until grid.childCount) {
            (grid.getChildViewHolder(grid.getChildAt(i)) as? Holder)?.tileMotion?.settle()
        }
    }

    /** Tactile rubber-band rebound when a D-pad key hits a dead-end boundary of the grid. */
    fun bumpTile(position: Int, dirX: Int, dirY: Int) {
        if (!animations || reducedMotion || (dirX == 0 && dirY == 0)) return
        val holder = attachedGrid?.findViewHolderForAdapterPosition(position) as? Holder ?: return
        if (holder.springMotionEnabled && holder.tileMotion != null) {
            holder.tileMotion?.bump(dirX, dirY, true)
        } else {
            Motion.edgeBump(holder.card, dirX, dirY, false)
        }
    }

    fun focusLift(position: Int): Float =
        if (isDockStyled(position) && advancedEffects && !reducedMotion) TileMotion.DOCK_LIFT_DP * ctx.resources.displayMetrics.density else 0f

    fun setCardCornerRadius(radiusDp: Int) {
        if (cardCornerRadius == radiusDp) return
        cardCornerRadius = radiusDp
        val grid = attachedGrid ?: return
        for (i in 0 until grid.childCount) {
            (grid.getChildViewHolder(grid.getChildAt(i)) as? Holder)?.setCardCornerRadius(radiusDp)
        }
    }

    fun setGlobalIconStyle(style: Int) {
        globalIconStyle = style
    }

    fun setDockOpacity(opacity: Int) {
        val clamped = opacity.coerceIn(0, 100)
        if (dockOpacity == clamped) return
        dockOpacity = clamped
        syncVisibleLabelTones()
    }

    internal fun applyWallpaperTone(tone: com.gathin.tvhome.glass.WallpaperTone) {
        val bright = tone.isBrightBottom
        val darkInk = ColorEngine.withAlpha(ColorEngine.deepHarmonicInk(tone.accent), 0xEE)
        val lightInk = if (tone.accent == 0) 0xF2FFFFFF.toInt()
        else ColorEngine.withAlpha(ColorEngine.luminousHarmonicTint(tone.accent, 0.16f), 0xF4)
        if (gridBottomBright == bright && gridDarkLabelColor == darkInk && gridLightLabelColor == lightInk) return
        gridBottomBright = bright
        gridDarkLabelColor = darkInk
        gridLightLabelColor = lightInk
        syncVisibleLabelTones()
    }

    private fun labelSitsOverDarkDock(pos: Int): Boolean =
        dockBand && dockOpacity >= 38 && isDockStyled(pos) && (!singleRow || dockBandAll || pos < dockSize)

    private fun applyHolderLabelTone(h: Holder, pos: Int) {
        val d = ctx.resources.displayMetrics.density
        val useDarkInk = gridBottomBright && !labelSitsOverDarkDock(pos)
        val color = if (useDarkInk) gridDarkLabelColor else gridLightLabelColor
        if (h.name.currentTextColor != color) h.name.setTextColor(color)
        if (useDarkInk) h.name.setShadowLayer(4f * d, 0f, 1f * d, 0x80FFFFFF.toInt())
        else h.name.setShadowLayer(4.5f * d, 0f, 1.2f * d, 0x96000000.toInt())
    }

    private fun syncVisibleLabelTones() {
        val grid = attachedGrid ?: return
        for (i in 0 until grid.childCount) {
            val h = grid.getChildViewHolder(grid.getChildAt(i)) as? Holder ?: continue
            val pos = h.bindingAdapterPosition
            if (pos >= 0 && !isLibraryAt(pos)) applyHolderLabelTone(h, pos)
        }
    }

    fun currentCardCornerRadiusDp(): Int = cardCornerRadius
    fun currentGlobalIconStyle(): Int = globalIconStyle

    fun prepare(cards: List<Cards.Card>, leanback: List<ResolveInfo>): Snapshot {
        val pm = ctx.packageManager
        val found = ArrayList(leanback)
        val tvPackages = found.mapNotNullTo(HashSet()) { it.activityInfo?.packageName }
        val added = HashSet(LibraryApps.load(ctx)).apply { addAll(libraryPreload) }
        val removed = LibraryApps.loadRemoved(ctx)
        if (added.isNotEmpty()) {
            val seenTv = HashSet(tvPackages)
            for (ri in pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg in added && seenTv.add(pkg)) found.add(ri)
            }
        }
        val cardByPkg = cards.associateBy { it.pkg }
        val fresh = ArrayList<Entry>()
        val custMgr = AppCustomizationManager.getInstance(ctx)
        val seen = HashSet<String>()
        for (ri in found) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName
            if (pkg == ctx.packageName || !ai.exported || custMgr.isHidden(pkg)
                || !LibraryApps.visible(pkg in tvPackages, pkg in hidden, pkg in added, pkg in removed)
            ) continue
            val component = ComponentName(pkg, ai.name)
            val card = cardByPkg[pkg]
            if (card != null && card.component != component) continue
            val baseLabel = card?.label ?: Cards.cleanLabel(appLabels[pkg] ?: ri.loadLabel(pm).toString(), pkg)
            val label = custMgr.getLabel(pkg, baseLabel) ?: baseLabel
            if (!seen.add("$pkg\n$label")) continue
            val customAccent = custMgr.getCustomAccent(pkg)
            val entry = if (card != null) Entry(Entry.CARD, label, component, null, null, card.caption, if (customAccent != 0) customAccent else card.accent)
            else Entry(Entry.APP, label, component, null, null, null, customAccent)
            entry.artworkSource = ri
            entry.artworkStyle = custMgr.getDisplayStyle(pkg)
            entry.effectiveStyle = TileArtworkEngine.resolveStyle(globalIconStyle, entry.artworkStyle, uniformTiles)
            entry.iconScale = custMgr.getIconScale(pkg)
            entry.artworkState = ArtworkLoadState(false)
            fresh.add(entry)
        }
        if (showHomeSettings && pm.resolveActivity(Intent(Settings.ACTION_HOME_SETTINGS), 0) != null) {
            fresh.add(Entry(Entry.HOME_SETTINGS, ctx.getString(R.string.home_settings),
                ComponentName(ctx, HomeSettingsActivity::class.java), null, ctx.getDrawable(R.drawable.ic_home_settings), null, 0))
        }
        return Snapshot(fresh, tvPackages)
    }

    fun apply(snapshot: Snapshot) {
        artworkGeneration++; lastMotionFocus = -1
        leanbackPackages = snapshot.leanbackPackages
        preserveArtwork(items, snapshot.entries)
        replaceLayout(ArrayList(snapshot.entries))
    }

    fun rebuildLayout() = replaceLayout(items.filterTo(ArrayList(items.size)) { it.kind != Entry.EMPTY })

    private fun replaceLayout(fresh: MutableList<Entry>) {
        val settings = if (fresh.isNotEmpty() && fresh.last().kind == Entry.HOME_SETTINGS) fresh.removeAt(fresh.lastIndex) else null
        fresh.sortWith { a, b ->
            val saved = Order.compare(savedRanks, a.key, b.key)
            if (saved != 0) return@sortWith saved
            val fa = favouriteRanks[a.pkg] ?: -1; val fb = favouriteRanks[b.pkg] ?: -1
            if (fa >= 0 || fb >= 0) return@sortWith when { fa < 0 -> 1; fb < 0 -> -1; else -> fa.compareTo(fb) }
            val ca = a.kind == Entry.CARD; val cb = b.kind == Entry.CARD
            if (ca != cb) if (ca) -1 else 1 else a.label.compareTo(b.label, ignoreCase = true)
        }
        if (settings != null) fresh.add(settings)
        docked = 0
        while (docked < fresh.size && isDocked(fresh[docked])) docked++
        emptySlots = if (dockRow && !reordering) DockSlots.empty(docked, dockSize, fresh.size, fillDock) else 0
        for (i in 0 until emptySlots) {
            fresh.add(docked + i, Entry(Entry.EMPTY, "", ComponentName(ctx, "empty-dock-slot-$i"), null, null, null, 0))
        }
        val previous = ArrayList(items)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = previous.size + if (showLibrary) 1 else 0
            override fun getNewListSize() = fresh.size + if (showLibrary) 1 else 0
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val ol = showLibrary && o == previous.size; val nl = showLibrary && n == fresh.size
                return if (ol || nl) ol == nl else previous[o].key == fresh[n].key
            }
            override fun areContentsTheSame(o: Int, n: Int): Boolean {
                val ol = showLibrary && o == previous.size; val nl = showLibrary && n == fresh.size
                if (ol || nl) return ol == nl
                return isDockStyled(o) == isDockStyled(n) && sameTileContent(previous[o], fresh[n])
            }
        }, true)
        items.clear(); items.addAll(fresh)
        diff.dispatchUpdatesTo(this)
    }

    private fun bundledBanner(name: String?): Drawable? {
        if (name == null || !name.startsWith("banner_")) return null
        val id = ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
        return if (id != 0) ctx.getDrawable(id) else null
    }

    private fun loadBanner(pm: PackageManager, ri: ResolveInfo): Drawable? {
        val ai = ri.activityInfo
        val id = if (ai.banner != 0) ai.banner else ai.applicationInfo.banner
        var banner: Drawable? = if (id != 0) runCatching {
            val density = maxOf(DisplayMetrics.DENSITY_XHIGH, ctx.resources.displayMetrics.densityDpi)
            pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(id, density, null)
        }.getOrNull() else null
        if (banner == null) banner = ai.loadBanner(pm)
        return banner?.takeIf { isBannerShaped(it.intrinsicWidth, it.intrinsicHeight) }
    }

    fun clear() {
        artworkGeneration++; lastMotionFocus = -1
        val count = items.size
        if (count > 0) { items.clear(); notifyItemRangeRemoved(0, count) }
    }
    fun close() { settleTileMotion(); artworkClosed = true; artworkGeneration++ }

    private fun loadArtwork(entry: Entry) {
        if (artworkClosed || !entry.artworkState.begin()) return
        val gen = artworkGeneration
        AppExecutors.decode().execute {
            if (artworkClosed || gen != artworkGeneration) return@execute
            if (!entry.artworkState.wanted()) {
                artworkMain.post { if (!artworkClosed && gen == artworkGeneration && entry.artworkState.skipped()) loadArtwork(entry) }
                return@execute
            }
            var banner: Drawable? = null; var icon: Drawable? = null
            var color = entry.fixedAccent; var surface: Drawable? = null
            try {
                val pm = ctx.packageManager
                val effStyle = entry.effectiveStyle
                val iconFirst = TileArtworkEngine.usesIconComposition(effStyle) && entry.kind != Entry.CARD
                val bannerMax = ArtworkBudget.bannerBounds(tileTargetW, tileTargetH, cardFocusScale)
                val iconMax = ArtworkBudget.iconBound(tileTargetH, cardFocusScale)
                val custom = AppCustomizationManager.getInstance(ctx).getCustomDrawable(entry.pkg, bannerMax[0], bannerMax[1])

                val minimalPuck = effStyle == TileArtworkEngine.STYLE_MINIMAL_ICON && entry.kind != Entry.CARD
                if (custom != null) {
                    if (!iconFirst) banner = custom
                    else icon = TileArtworkEngine.shapeCuratedIcon(ctx.resources, custom, iconMax, minimalPuck, entry.fixedAccent)
                } else if (!iconFirst) {
                    banner = bundledBanner(appBanners[entry.pkg]) ?: entry.artworkSource?.let { loadBanner(pm, it) }
                    banner = ArtworkBudget.capBitmapDrawable(ctx.resources, banner, bannerMax[0], bannerMax[1])
                }

                if (banner == null) {
                    val rawIcon = custom ?: entry.artworkSource?.let {
                        TileArtworkEngine.loadHighResIcon(pm, it, ctx.resources.displayMetrics.densityDpi)
                    }
                    icon = TileArtworkEngine.shapeCuratedIcon(ctx.resources, rawIcon, iconMax, minimalPuck, entry.fixedAccent)
                        ?: ArtworkBudget.capBitmapDrawable(ctx.resources, rawIcon, iconMax, iconMax)
                }

                if (color == 0) {
                    color = TileArtworkEngine.extractBrandAccent(icon, banner)
                }

                if (banner == null) {
                    val surfaceStyle = if (effStyle == TileArtworkEngine.STYLE_BANNER_16_9) {
                        TileArtworkEngine.STYLE_BRAND_PLATE
                    } else effStyle
                    surface = TileArtworkEngine.buildCardSurface(surfaceStyle, color, ctx.resources.displayMetrics.density)
                }
            } catch (e: Throwable) {
                if (e is Error && e !is OutOfMemoryError) throw e
                Log.w("AppAdapter", "Unable to load artwork for ${entry.pkg}", e)
            }
            artworkMain.post {
                if (artworkClosed || gen != artworkGeneration) return@post
                val pos = items.indexOf(entry)
                if (pos < 0) return@post
                entry.banner = banner; entry.icon = icon; entry.ambient = color
                entry.backdrop = null; entry.backdropDrawable = surface
                entry.artworkSource = null; entry.artworkState.completed()
                notifyItemChanged(pos, ARTWORK_CHANGED)
                listener.onTileArtworkLoaded(pos)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        if (viewType == 1) {
            val row = LayoutInflater.from(ctx).inflate(R.layout.row_app_library, parent, false)
            row.findViewById<View>(R.id.btnLibrary).apply {
                setOnClickListener { listener.onLibraryRequested() }
                setOnFocusChangeListener { _, f -> if (f) listener.onLibraryFocused() }
                setOnKeyListener { v, key, ev ->
                    if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    if (key == KeyEvent.KEYCODE_DPAD_UP) { listener.onLibraryUp(); return@setOnKeyListener true }
                    val dx = when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> -1
                        KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                        else -> 0
                    }
                    val dy = if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else 0
                    if (dx != 0 || dy != 0) {
                        if (animations) Motion.edgeBump(v, dx, dy, reducedMotion)
                        return@setOnKeyListener true
                    }
                    false
                }
            }
            return object : RecyclerView.ViewHolder(row) {}
        }
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        val density = parent.resources.displayMetrics.density
        val width = if (parent.width > 0) parent.width else parent.measuredWidth
        val inner = width - parent.paddingLeft - parent.paddingRight
        val spacingDp = Math.round(cardSpacing * 0.4f)
        val w = tileWidthPx(inner, parent.height, dockSize, rowsBelowDock, dockTitle, dockRow, density, spacingDp, cardFocusScale)
        val h = tileHeightPx(w)
        tileTargetW = w; tileTargetH = h

        v.findViewById<View>(R.id.card).apply { layoutParams = layoutParams.apply { this.width = w; height = h } }
        v.findViewById<View>(R.id.name).apply {
            layoutParams = (layoutParams as ViewGroup.MarginLayoutParams).apply {
                this.width = w; topMargin = h + Math.round((if (dockRow) 7 else 4) * density)
            }
        }
        val padH = Math.round((effectiveSpacingDp(spacingDp, dockSize) * 0.5f) * density)
        val padV = Math.round((if (dockRow) 8 else 4) * density)
        v.setPadding(padH, padV, padH, padV)
        if (singleRow) v.layoutParams.width = inner / dockSize
        if (uniformTiles) {
            v.findViewById<View>(R.id.icon).apply {
                layoutParams = (layoutParams as FrameLayout.LayoutParams).apply {
                    val s = Math.round(h * ICON_SHARE); this.width = s; height = s; bottomMargin = 0
                }
            }
        } else if (h < Math.round(DESIGN_H_DP * density)) {
            val scale = h / (DESIGN_H_DP * density)
            v.findViewById<View>(R.id.icon).apply {
                layoutParams = (layoutParams as FrameLayout.LayoutParams).apply {
                    val s = Math.round(48f * density * scale); this.width = s; height = s; bottomMargin = Math.round(14f * density * scale)
                }
            }
            v.findViewById<View>(R.id.label).apply { setPadding(paddingLeft, paddingTop, paddingRight, Math.round(4f * density)) }
        }
        return Holder(v, listener, this, animations, advancedEffects, reducedMotion, restNameAlpha, focusOvershoot, cardCornerRadius, cardFocusScale).apply {
            tileFocusChanged = Runnable {
                val grid = attachedGrid ?: return@Runnable
                if (card.isFocused) updateTileMotion(true)
                else { grid.removeCallbacks(refreshMotion); grid.postOnAnimation(refreshMotion) }
            }
            card.setOnHoverListener { view, ev ->
                if (ev.isFromSource(InputDevice.SOURCE_MOUSE)
                    && (ev.actionMasked == MotionEvent.ACTION_HOVER_ENTER || ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE)
                    && !view.isFocused && view.isFocusable
                ) view.requestFocusFromTouch()
                false
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (isLibraryAt(position)) return
        val h = holder as Holder
        val e = items[position]
        h.card.animate().cancel(); h.tileMotion?.reset()
        val dockKind = isDockStyled(position)
        h.setCardCornerRadius(cardCornerRadius)
        h.springMotionEnabled = e.kind != Entry.EMPTY && advancedEffects && !reducedMotion
        if (h.springMotionEnabled) {
            val existing = h.tileMotion
            if (existing == null) h.tileMotion = TileMotion(h.card, h.banner, h.icon, cardFocusScale, ctx.resources.displayMetrics.density, focusOvershoot, dockKind, h.tileRim)
            else existing.setDock(dockKind)
        } else {
            h.card.rotationX = 0f; h.card.rotationY = 0f
            h.banner.translationX = 0f; h.banner.translationY = 0f
            h.icon.translationX = 0f; h.icon.translationY = 0f
        }
        if (h.boundEntry !== e) { setArtworkInterest(h, false); h.boundEntry = e }
        if (e.kind == Entry.EMPTY) {
            h.tileRim.alpha = 0
            h.card.visibility = View.INVISIBLE; h.card.isFocusable = false; h.card.isClickable = false; h.card.isLongClickable = false
            h.name.visibility = View.INVISIBLE; h.banner.setImageDrawable(null); h.icon.setImageDrawable(null)
            return
        }
        h.tileRim.alpha = 255
        setArtworkInterest(h, true); loadArtwork(e)
        h.card.visibility = View.VISIBLE; h.card.isFocusable = true; h.card.isClickable = true; h.card.isLongClickable = true
        h.name.text = e.name; h.card.contentDescription = e.name
        applyHolderLabelTone(h, position)
        h.name.visibility = if (dockKind && restNameAlpha == 0f) View.INVISIBLE else View.VISIBLE
        val focused = h.card.isFocused
        h.tileRim.setFocusAmount(if (focused) 1f else 0f)
        h.name.alpha = if (focused) 1f else restNameAlpha
        val fs = if (focused && animations) focusScale() else 1f
        h.card.scaleX = fs; h.card.scaleY = fs; h.card.translationY = 0f
        h.card.translationZ = if (focused && advancedEffects) 8f * ctx.resources.displayMetrics.density else 0f
        val bs = if (advancedEffects) 1.035f else 1f
        h.banner.scaleX = bs; h.banner.scaleY = bs
        bindArtwork(h, e)
        if (h.springMotionEnabled) {
            h.tileMotion?.moveTo(if (focused) 1f else 0f, false)
            attachedGrid?.let { it.removeCallbacks(refreshMotion); it.postOnAnimation(refreshMotion) }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: List<Any>) {
        if (payloads.isNotEmpty() && ARTWORK_CHANGED in payloads && holder is Holder
            && !isLibraryAt(position) && holder.boundEntry === items[position]
        ) bindArtwork(holder, items[position])
        else onBindViewHolder(holder, position)
    }

    private fun onHolderLongClick(h: Holder, v: View) {
        val e = h.boundEntry?.takeIf { it.kind != Entry.EMPTY } ?: return
        if (tileMenu) {
            val pos = h.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) listener.onTileLongPress(pos, v)
            return
        }
        runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${e.pkg}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun bindArtwork(h: Holder, e: Entry) {
        val effStyle = e.effectiveStyle
        val isMinimal = effStyle == TileArtworkEngine.STYLE_MINIMAL_ICON && e.banner == null
        val cardH = h.card.layoutParams.height.takeIf { it > 0 } ?: tileTargetH.takeIf { it > 0 }
            ?: Math.round(DESIGN_H_DP * ctx.resources.displayMetrics.density)
        val puckBody = if (isMinimal) TileArtworkEngine.minimalPuckBodyPx(cardH, e.iconScale) else 0

        h.tileRim.alpha = 255
        h.tileRim.setMinimalPuckBodyPx(puckBody)
        h.tileRim.setAccentTint(if (e.fixedAccent != 0) e.fixedAccent else e.ambient)
        h.card.setTag(R.id.tile_focus_puck_px, puckBody)
        h.card.clipToOutline = !isMinimal

        if (e.banner != null && effStyle == TileArtworkEngine.STYLE_BANNER_16_9) {
            @Suppress("DEPRECATION")
            h.card.background = if (e.banner!!.opacity == PixelFormat.OPAQUE) null else h.cardBackground
            h.banner.setImageDrawable(e.banner); h.banner.visibility = View.VISIBLE
            h.icon.visibility = View.GONE; h.label.visibility = View.GONE
            return
        }

        h.banner.setImageDrawable(null); h.banner.visibility = View.GONE
        h.label.visibility = View.GONE

        if (isMinimal) {
            // macOS Sequoia Floating Squircle Puck: frameless 1:1 medallion with concentric focus ring locking.
            h.card.background = null
            val iconPx = TileArtworkEngine.iconBoxSizePx(cardH, e.iconScale, TileArtworkEngine.STYLE_MINIMAL_ICON)
            (h.icon.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.width != iconPx || lp.height != iconPx || lp.bottomMargin != 0 || lp.gravity != android.view.Gravity.CENTER) {
                    lp.width = iconPx; lp.height = iconPx; lp.bottomMargin = 0; lp.gravity = android.view.Gravity.CENTER
                    h.icon.layoutParams = lp
                }
            }
            h.icon.setImageDrawable(e.icon ?: fallbackIcon)
            h.icon.visibility = View.VISIBLE
            return
        }

        // Sculptural centered emblem over visionOS Frosted Crystal or Apple TV+ Studio Poster
        val surfaceStyle = if (effStyle == TileArtworkEngine.STYLE_BANNER_16_9) TileArtworkEngine.STYLE_BRAND_PLATE else effStyle
        val surface = e.backdropDrawable ?: TileArtworkEngine.buildCardSurface(
            surfaceStyle,
            if (e.fixedAccent != 0) e.fixedAccent else e.ambient,
            ctx.resources.displayMetrics.density
        ).also { e.backdropDrawable = it }
        h.card.background = surface ?: h.cardBackground

        val iconPx = TileArtworkEngine.iconBoxSizePx(cardH, e.iconScale, surfaceStyle)
        (h.icon.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != iconPx || lp.height != iconPx || lp.bottomMargin != 0 || lp.gravity != android.view.Gravity.CENTER) {
                lp.width = iconPx; lp.height = iconPx; lp.bottomMargin = 0; lp.gravity = android.view.Gravity.CENTER
                h.icon.layoutParams = lp
            }
        }
        h.icon.setImageDrawable(e.icon ?: fallbackIcon)
        h.icon.visibility = View.VISIBLE
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is Holder) {
            attachedGrid?.let { it.removeCallbacks(refreshMotion); it.postOnAnimation(refreshMotion) }
            holder.boundEntry?.let { setArtworkInterest(holder, true); loadArtwork(it) }
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is Holder) { setArtworkInterest(holder, false); holder.tileMotion?.reset() }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is Holder) {
            setArtworkInterest(holder, false); holder.tileMotion?.reset()
            holder.card.animate().cancel(); holder.name.animate().cancel(); holder.boundEntry = null
        }
        super.onViewRecycled(holder)
    }

    private fun launch(e: Entry, anchor: View?) {
        if (isInModalCooldown()) return
        if (e.kind == Entry.HOME_SETTINGS) {
            AppLaunchRouter.openIntent(ctx, Intent(ctx, HomeSettingsActivity::class.java))
            return
        }
        AppLaunchRouter.openPackage(
            context = ctx,
            pkg = e.pkg,
            label = e.label,
            explicitComponent = e.component,
            isLeanback = e.pkg in leanbackPackages,
            anchor = anchor,
            launchActions = launchActions,
            animations = animations,
            reducedMotion = reducedMotion,
            recordLastOpened = cinematic,
            enforcePinLock = e.kind == Entry.APP || e.kind == Entry.CARD
        )
    }

    override fun getItemCount(): Int = items.size + if (showLibrary) 1 else 0
    fun appCount(): Int = items.size
    fun isLibraryAt(position: Int): Boolean = showLibrary && position == items.size
    override fun getItemViewType(position: Int): Int = if (isLibraryAt(position)) 1 else 0
    fun containsPackage(pkg: String): Boolean = items.any { it.pkg == pkg }
    override fun getItemId(position: Int): Long = if (isLibraryAt(position)) Long.MIN_VALUE else tileIds.id(items[position].key)
    fun setSavedOrder(ranks: Map<String, Int>, docked: Int) { savedRanks = ranks; savedDocked = docked }
    private fun isDocked(e: Entry): Boolean = if (savedDocked < 0) e.pkg in favouriteRanks else (savedRanks[e.key] ?: Int.MAX_VALUE) < savedDocked
    fun setReordering(on: Boolean) { reordering = on }
    fun hasEmptySlots(): Boolean = emptySlots > 0
    fun movableCount(): Int = if (items.isNotEmpty() && items.last().kind == Entry.HOME_SETTINGS) items.size - 1 else items.size
    fun movableKeys(): List<String> = (0 until movableCount()).mapNotNull { i -> items[i].takeIf { it.kind != Entry.EMPTY }?.key }

    fun move(from: Int, to: Int) {
        if (from == to || from !in 0 until movableCount() || to !in 0 until movableCount()) return
        items.add(to, items.removeAt(from))
        notifyItemMoved(from, to)
        if (from < dockSize || to < dockSize) {
            val lo = minOf(from, to); val hi = maxOf(from, to)
            notifyItemRangeChanged(lo, hi - lo + 1)
        }
    }

    fun keyAt(position: Int): String? = items.getOrNull(position)?.key
    fun positionOf(key: String?): Int = if (key == null) -1 else items.indexOfFirst { it.key == key }
    fun dockFilled(): Int = if (emptySlots > 0) docked else dockSize
    fun focusablePosition(position: Int): Int = DockSlots.focusable(position, docked, emptySlots)
    fun labelAt(position: Int): String = items.getOrNull(position)?.label.orEmpty()
    fun packageAt(position: Int): String? = items.getOrNull(position)?.pkg
    fun artworkAt(position: Int): Drawable? = items.getOrNull(position)?.let { it.banner ?: it.icon }
    fun focusScale(): Float = if (!animations) 1f else cardFocusScale

    fun ambientColorAt(position: Int): Int {
        val e = items.getOrNull(position) ?: return 0xFF444444.toInt()
        if (e.ambient == 0) {
            if (!e.artworkState.ready()) return 0xFF444444.toInt()
            e.ambient = if (uniformTiles && e.banner == null) ColorEngine.extractDominantColor(e.icon)
            else ColorEngine.extractVividColor(e.banner ?: e.icon)
        }
        return e.ambient
    }

    class Holder(
        v: View, listener: TileListener?, owner: AppAdapter,
        private val animations: Boolean, private val advancedEffects: Boolean,
        private val reducedMotion: Boolean, private val restNameAlpha: Float,
        private val overshoot: Boolean, private var cardCornerRadius: Int,
        private val cardFocusScale: Float
    ) : RecyclerView.ViewHolder(v) {
        var boundEntry: Entry? = null
        var artworkInterested = false
        val card: View = v.findViewById(R.id.card)
        val cardBackground: Drawable? = card.background
        internal val tileRim = TileRimDrawable(v.resources.displayMetrics.density, cardCornerRadius)
        val banner: ImageView = v.findViewById(R.id.banner)
        val icon: ImageView = v.findViewById(R.id.icon)
        val label: TextView = v.findViewById(R.id.label)
        val name: TextView = v.findViewById(R.id.name)
        var springMotionEnabled = false
        var tileMotion: TileMotion? = null
        var tileFocusChanged: Runnable? = null

        fun setCardCornerRadius(radiusDp: Int) {
            if (cardCornerRadius != radiusDp) {
                cardCornerRadius = radiusDp
                tileRim.setCornerRadiusDp(radiusDp)
                card.invalidateOutline()
            }
        }

        init {
            val density = v.resources.displayMetrics.density
            card.foreground = tileRim
            card.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) =
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadius(view.width, density, cardCornerRadius))
            }
            card.clipToOutline = true
            if (advancedEffects) card.cameraDistance = 8000f * density
            card.setOnClickListener { v -> boundEntry?.takeIf { it.kind != Entry.EMPTY }?.let { owner.launch(it, v) } }
            card.setOnLongClickListener { view ->
                val e = boundEntry?.takeIf { it.kind != Entry.EMPTY } ?: return@setOnLongClickListener false
                owner.onHolderLongClick(this, view); true
            }
            card.setOnKeyListener { view, code, ev ->
                if (LaunchMotion.confirmKey(code)) {
                    if (animations && (ev.action == KeyEvent.ACTION_UP || ev.repeatCount == 0)) {
                        val down = ev.action == KeyEvent.ACTION_DOWN
                        if (springMotionEnabled && tileMotion != null) tileMotion?.moveTo(if (down) 0.65f else 1f, true)
                        else LaunchMotion.press(view, down, if (view.isFocused) cardFocusScale else 1f, reducedMotion)
                    }
                    return@setOnKeyListener false
                }
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                if (code != KeyEvent.KEYCODE_DPAD_UP && code != KeyEvent.KEYCODE_DPAD_DOWN && code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
                val pos = bindingAdapterPosition
                listener != null && pos != RecyclerView.NO_POSITION && listener.onTileVerticalKey(pos, code)
            }
            card.setOnFocusChangeListener { view, focused ->
                view.animate().cancel(); banner.animate().cancel(); icon.animate().cancel(); name.animate().cancel()
                val s = if (focused && animations) cardFocusScale else 1f
                when {
                    springMotionEnabled && tileMotion != null -> {
                        tileFocusChanged?.run()
                        name.animate().alpha(if (focused) 1f else restNameAlpha).translationY(0f).setDuration(Motion.FOCUS_FADE_IN_MS.toLong()).start()
                    }
                    !animations -> {
                        view.scaleX = 1f; view.scaleY = 1f; view.translationY = 0f; view.translationZ = 0f
                        banner.scaleX = 1f; banner.scaleY = 1f; icon.scaleX = 1f; icon.scaleY = 1f
                        tileRim.setFocusAmount(if (focused) 1f else 0f)
                        name.alpha = if (focused) 1f else restNameAlpha; name.translationY = 0f
                    }
                    reducedMotion -> {
                        tileRim.setFocusAmount(if (focused) 1f else 0f)
                        view.animate().scaleX(s).scaleY(s).translationY(0f).translationZ(if (focused) 8f * density else 0f)
                            .setDuration((if (focused) Motion.REDUCED_MS else Motion.TILE_REDUCED_OUT_MS).toLong())
                            .setInterpolator(Motion.DECEL_SOFT).start()
                        name.alpha = if (focused) 1f else restNameAlpha; name.translationY = 0f
                    }
                    else -> {
                        val dur = (if (focused) Motion.TILE_FOCUS_IN_MS else Motion.TILE_FOCUS_OUT_MS).toLong()
                        tileRim.setFocusAmount(if (focused) 1f else 0f)
                        view.translationZ = if (focused) 8f * density else 0f
                        view.animate().scaleX(s).scaleY(s).translationY(0f)
                            .setDuration(dur).setInterpolator(Motion.DECEL_STRONG).start()
                        name.animate().alpha(if (focused) 1f else restNameAlpha).translationY(0f).setDuration(dur).start()
                    }
                }
                val pos = bindingAdapterPosition
                if (focused && listener != null && pos != RecyclerView.NO_POSITION) listener.onTileFocused(pos, view)
            }
        }
    }

    companion object {
        const val FOCUS_SCALE = 1.10f
        const val DESIGN_W_DP = 180f
        const val DESIGN_H_DP = 101f
        const val COMPACT_ITEM_EXTRA_DP = 32f
        const val COMPACT_BOTTOM_ROOM_DP = 16f
        const val ITEM_EXTRA_DP = 45f
        const val DOCK_EXTRA_DP = 18f
        const val BOTTOM_ROOM_DP = 30f
        const val TITLE_ROOM_DP = 104f
        const val TOP_ROOM_DP = 12f
        const val MIN_HEIGHT_FIT = 0.85f
        private const val ICON_SHARE = 0.62f
        private val ARTWORK_CHANGED = Any()
        private const val MODAL_COOLDOWN_MS = 450L
        private var lastModalDismissTime = 0L

        fun recordModalDismiss() { lastModalDismissTime = SystemClock.uptimeMillis() }
        fun isInModalCooldown(): Boolean = SystemClock.uptimeMillis() - lastModalDismissTime < MODAL_COOLDOWN_MS

        fun designTileWidthDp(columns: Int): Float = when {
            columns <= 3 -> 280f; columns == 4 -> 230f; columns == 5 -> 185f; else -> 152f
        }

        fun effectiveSpacingDp(spacingDp: Int, columns: Int): Float {
            if (columns <= 4 || spacingDp <= 0) return maxOf(0f, spacingDp.toFloat())
            val scale = when (columns) { 5 -> 0.85f; 6 -> 0.72f; else -> 0.62f }
            return maxOf(minOf(spacingDp.toFloat(), 6f), spacingDp * scale)
        }

                fun tileWidthPx(innerWidthPx: Int, columns: Int, density: Float, spacingDp: Int = 14, focusScale: Float = FOCUS_SCALE): Int {
            val design = Math.round(designTileWidthDp(columns) * density)
            if (innerWidthPx <= 0 || columns <= 0) return design
            val cell = innerWidthPx / columns.toFloat()
            val gapPx = effectiveSpacingDp(spacingDp, columns) * density
            val reserve = if (focusScale > 1f) (focusScale + 1f) * 0.5f else 1f
            return maxOf(Math.round(80 * density), minOf(design, ((cell - gapPx) / reserve).toInt()))
        }

                fun tileWidthPx(
            innerWidthPx: Int, gridHeightPx: Int, columns: Int, rowsBelowDock: Int, dockTitle: Boolean,
            dockRow: Boolean, density: Float, spacingDp: Int = 14, focusScale: Float = FOCUS_SCALE
        ): Int {
            val w = tileWidthPx(innerWidthPx, columns, density, spacingDp, focusScale)
            if (gridHeightPx <= 0 || rowsBelowDock <= 0) return w
            val reserved = (if (dockRow) DOCK_EXTRA_DP + BOTTOM_ROOM_DP + if (dockTitle) TITLE_ROOM_DP else 0f
            else TOP_ROOM_DP + COMPACT_BOTTOM_ROOM_DP) * density
            val tileH = (gridHeightPx - reserved) / (rowsBelowDock + 1) - (if (dockRow) ITEM_EXTRA_DP else COMPACT_ITEM_EXTRA_DP) * density
            val byHeight = Math.round(tileH * DESIGN_W_DP / DESIGN_H_DP)
            return maxOf(maxOf(Math.round(80 * density), Math.round(w * MIN_HEIGHT_FIT)), minOf(w, byHeight))
        }

        fun tileHeightPx(tileWidthPx: Int): Int = Math.round(tileWidthPx * DESIGN_H_DP / DESIGN_W_DP)
        fun itemHeightPx(tileHeightPx: Int, density: Float): Int = itemHeightPx(tileHeightPx, true, density)
        fun itemHeightPx(tileHeightPx: Int, dockRow: Boolean, density: Float): Int =
            tileHeightPx + Math.round((if (dockRow) ITEM_EXTRA_DP else COMPACT_ITEM_EXTRA_DP) * density)

        fun preserveArtwork(previous: List<Entry>?, next: List<Entry>?) {
            if (previous.isNullOrEmpty() || next.isNullOrEmpty()) return
            val byKey = HashMap<String, Entry>(previous.size * 2)
            for (e in previous) if (e.kind != Entry.EMPTY && e.artworkState.ready()) byKey[e.key] = e
            if (byKey.isEmpty()) return
            for (e in next) {
                if (e.kind == Entry.EMPTY || e.artworkState.ready()) continue
                val old = byKey[e.key] ?: continue
                if (old.kind == e.kind && old.artworkStyle == e.artworkStyle && old.effectiveStyle == e.effectiveStyle
                    && old.fixedAccent == e.fixedAccent && old.iconScale == e.iconScale
                ) {
                    e.banner = old.banner; e.icon = old.icon; e.ambient = old.ambient
                    e.backdrop = old.backdrop; e.backdropDrawable = old.backdropDrawable
                    e.artworkState = ArtworkLoadState(true)
                }
            }
        }

        fun sameTileContent(a: Entry, b: Entry): Boolean =
            a.kind == b.kind && a.label == b.label && a.name == b.name && a.artworkStyle == b.artworkStyle
                && a.effectiveStyle == b.effectiveStyle && a.iconScale == b.iconScale
                && a.fixedAccent == b.fixedAccent && a.ambient == b.ambient && a.banner === b.banner && a.icon === b.icon

        fun isBannerShaped(width: Int, height: Int): Boolean = width <= 0 || height <= 0 || width >= height * 1.4f

        fun cornerRadius(tileWidthPx: Int, density: Float, cornerRadiusDp: Int = 22): Float {
            val scaled = cornerRadiusDp.coerceAtLeast(0) * density * minOf(1f, tileWidthPx / (DESIGN_W_DP * density))
            // Natural geometric cap: half the tile height gives a true smooth pill capsule at 100%.
            return if (tileWidthPx > 0) minOf(scaled, tileHeightPx(tileWidthPx) * 0.5f) else scaled
        }

        private fun setArtworkInterest(holder: Holder, interested: Boolean) {
            val e = holder.boundEntry ?: return
            if (holder.artworkInterested == interested) return
            holder.artworkInterested = interested
            if (interested) e.artworkState.acquire() else e.artworkState.release()
        }
    }
}
