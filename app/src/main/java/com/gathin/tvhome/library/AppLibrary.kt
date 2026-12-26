package com.gathin.tvhome.library

import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.ArtworkBudget
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.R
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.core.AtomicFiles
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.GlassOverlays
import com.gathin.tvhome.glass.GlassPopupMenu
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.platform.AppLaunchRouter
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.io.IOException
import java.text.Collator
import java.util.TreeSet
import java.util.function.IntPredicate
import java.util.function.Predicate

/** Tracks the latest app-library catalogue load and ensures pending reveal survives concurrent refreshes. */
class LibraryLoads {
    private var latest = 0
    private var revealPending = false

    fun start(reveal: Boolean): Int { if (reveal) revealPending = true; return ++latest }
    fun isLatest(load: Int): Boolean = load == latest
    fun takeReveal(): Boolean = revealPending.also { revealPending = false }
}

/** Home shortcut choices made from the library, separate from theme defaults and tile ordering. */
object LibraryApps {
    const val MAX_ADDED = 128
    private const val RECENT_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_BYTES = MAX_ADDED * 256

    private fun storeFile(context: Context, removed: Boolean) =
        File(context.filesDir, if (removed) "library_home_removed.txt" else "library_apps.txt")

    fun load(context: Context): Set<String> = read(storeFile(context, false))
    fun loadRemoved(context: Context): Set<String> = read(storeFile(context, true))

    private fun read(file: File): Set<String> = try {
        readStrict(file)
    } catch (e: Exception) {
        Log.w("TvHome.Library", "Could not read shortcuts", e)
        emptySet()
    }

    @Throws(IOException::class)
    private fun readStrict(file: File): Set<String> {
        val raw = AtomicFiles.readText(file, MAX_BYTES) ?: return emptySet()
        return decode(raw)
    }

    fun save(context: Context, pkg: String, onHome: Boolean): Boolean {
        val additions: Set<String>
        val removed: Set<String>
        try {
            additions = readStrict(storeFile(context, false))
            removed = readStrict(storeFile(context, true))
        } catch (e: Exception) {
            Log.w("TvHome.Library", "Keeping unreadable shortcut choices unchanged", e)
            return false
        }
        if (onHome) {
            if (!write(storeFile(context, false), additions, pkg, true)) return false
            return pkg !in removed || write(storeFile(context, true), removed, pkg, false)
        }
        if (!write(storeFile(context, true), removed, pkg, true)) return false
        if (pkg in additions) write(storeFile(context, false), additions, pkg, false)
        return true
    }

    private fun write(file: File, saved: Set<String>, pkg: String, added: Boolean): Boolean {
        if (AtomicFiles.writeText(file, encode(change(saved, pkg, added)))) return true
        Log.w("TvHome.Library", "Could not save shortcut choice")
        return false
    }

        fun visible(tvApp: Boolean, themeHidden: Boolean, explicitlyAdded: Boolean, removedFromHome: Boolean = false): Boolean =
        !removedFromHome && (explicitlyAdded || (tvApp && !themeHidden))

    fun showPill(library: Boolean, button: Boolean, pill: Boolean): Boolean = library && (pill || !button)
    fun okOpens(selection: Boolean, openAll: Boolean, onHome: Boolean): Boolean = !selection && (openAll || onHome)
    fun recent(installedAt: Long, now: Long): Boolean = installedAt in 1..now && now - installedAt <= RECENT_MS

    fun comparePriority(homeA: Boolean, installedA: Long, homeB: Boolean, installedB: Long, now: Long): Int {
        if (homeA != homeB) return if (homeA) 1 else -1
        if (homeA) return 0
        val recentA = recent(installedA, now); val recentB = recent(installedB, now)
        if (recentA != recentB) return if (recentA) -1 else 1
        return if (recentA) installedB.compareTo(installedA) else 0
    }

    fun nextFocus(current: Int, count: Int, missing: IntPredicate): Int {
        if (count <= 0) return -1
        val cur = current.coerceIn(0, count - 1)
        for (step in 1 until count) {
            val candidate = (cur + step) % count
            if (missing.test(candidate)) return candidate
        }
        return if (cur + 1 < count) cur + 1 else maxOf(0, cur - 1)
    }

    fun compareHomeGroup(homeA: Boolean, homeB: Boolean): Int = homeB.compareTo(homeA)

    fun nextAfterRemoval(current: Int, count: Int): Int {
        if (count <= 1) return -1
        val cur = current.coerceIn(0, count - 1)
        return if (cur + 1 < count) cur + 1 else cur - 1
    }

    fun compareCatalog(
        homeA: Boolean, labelA: String, packageA: String,
        homeB: Boolean, labelB: String, packageB: String, collator: Collator
    ): Int {
        val group = compareHomeGroup(homeA, homeB)
        if (group != 0) return group
        val label = collator.compare(labelA, labelB)
        return if (label != 0) label else packageA.compareTo(packageB)
    }

    fun change(saved: Set<String>, pkg: String?, added: Boolean): Set<String> {
        require(validPackage(pkg)) { "Invalid package" }
        val next = HashSet(saved)
        if (added) next.add(pkg!!) else next.remove(pkg!!)
        require(next.size <= MAX_ADDED) { "Too many shortcuts" }
        return next
    }

    fun encode(added: Set<String>): String {
        require(added.size <= MAX_ADDED) { "Too many shortcuts" }
        return buildString {
            for (pkg in TreeSet(added)) {
                require(validPackage(pkg)) { "Invalid package" }
                append(pkg).append('\n')
            }
        }
    }

    fun decode(text: String): Set<String> {
        require(text.length <= MAX_BYTES) { "Shortcut file too large" }
        val result = HashSet<String>()
        var start = 0
        for (i in 0..text.length) {
            if (i < text.length && text[i] != '\n') continue
            if (i == start && i == text.length) break
            val pkg = text.substring(start, i)
            require(validPackage(pkg) && result.add(pkg) && result.size <= MAX_ADDED) { "Invalid shortcut file" }
            start = i + 1
        }
        return result
    }

    fun validPackage(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty() || pkg.length > 255) return false
        var first = true
        for (c in pkg) {
            if (c == '.') { if (first) return false; first = true }
            else {
                val letter = c in 'a'..'z' || c in 'A'..'Z' || c == '_'
                if (!letter && (first || c !in '0'..'9')) return false
                first = false
            }
        }
        return !first
    }
}

/** On-demand installed-app picker. Uses the launcher's glass resources; no backdrop capture or blur. */
class AppLibraryDialog(
    private val activity: Activity,
    private val animations: Boolean,
    private val reducedMotion: Boolean,
    private val selectionMode: Boolean,
    okOpens: Boolean,
    private val onHome: Predicate<String>,
    private val changed: Runnable,
    private val dismissed: Runnable
) {
    private val loader = LatestTaskExecutor("app-library")
    private val main = Handler(Looper.getMainLooper())
    private val icons = HashMap<String, Drawable>()
    private val iconsLoading = HashSet<String>()
    @Volatile private var closed = false
    private var overlayDepthAcquired = false
    private val loads = LibraryLoads()
    private val okOpens = okOpens && !selectionMode
    private val rtl = activity.resources.getBoolean(R.bool.rtl_app_grid)
    private val density = activity.resources.displayMetrics.density
    private val catalogWidth = minOf(dp(800), maxOf(dp(200), activity.window.decorView.width - dp(64)))
    private val panel = LinearLayout(activity).apply {
        layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(12))
        GlassSurface.apply(this, false)
        FocusMotion.install(this)
    }

    val popup = PopupWindow(panel, catalogWidth, dp(280), true).apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        isOutsideTouchable = true
        animationStyle = 0
        setOnDismissListener {
            closed = true; loader.shutdownNow(); main.removeCallbacksAndMessages(null)
            dismissActions(); stopHighlight(); icons.clear()
            (panel.rootView as? ViewGroup)?.let(GlassOverlays::popHost)
            if (overlayDepthAcquired) { overlayDepthAcquired = false; SettingsLiveBridge.releaseOverlay() }
            AppAdapter.recordModalDismiss()
            dismissed.run()
        }
    }

    private lateinit var instructions: TextView
    private var totalApps = 0
    private var allApps: List<AppCatalog.Entry> = emptyList()
    private var apps: List<AppCatalog.Entry> = emptyList()
    private var activeGroup: String = AppOrganization.GROUP_ALL
    private var activeInitial: Char? = null
    private var searchQuery: String = ""
    private var searchBarOpen = false
    private val resolvedGroups = HashMap<String, String>()
    private var customGroups: List<String> = emptyList()
    private var groupRow: LinearLayout? = null
    private var letterRow: LinearLayout? = null
    private var selectedPackage: String? = null
    private var selectedPosition = 0
    private var selectedOffset = 0
    private var catalogTime = 0L
    private var actionPopup: PopupWindow? = null
    private var catalog: RecyclerView? = null
    private var shelf: FrameLayout? = null
    private var highlight: GlassView? = null
    private var libraryHighlight: FocusHighlight? = null

    private fun stopHighlight() {
        libraryHighlight?.close(); libraryHighlight = null; highlight = null
        catalog?.apply { stopScroll(); adapter = null }; catalog = null
    }

    private fun resize(w: Int, h: Int) {
        popup.width = w; popup.height = h
        if (popup.isShowing) popup.update(w, h)
    }

    fun close() {
        dismissActions()
        if (popup.isShowing) popup.dismiss()
        else if (!closed) {
            closed = true; loader.shutdownNow(); main.removeCallbacksAndMessages(null)
            if (overlayDepthAcquired) { overlayDepthAcquired = false; SettingsLiveBridge.releaseOverlay() }
            dismissed.run()
        }
    }

    fun show() = load(true)
    fun refresh() = load(false)

    private fun reveal() {
        popup.showAtLocation(activity.window.decorView, Gravity.CENTER, 0, 0)
        GlassOverlays.applyPopupDim(activity, panel, GlassOverlays.DIM_MODAL)
        (panel.rootView as? ViewGroup)?.let(GlassOverlays::pushHost)
        if (!overlayDepthAcquired) {
            overlayDepthAcquired = true
            SettingsLiveBridge.acquireOverlay()
        }
        Motion.fadeInPanel(panel, reducedMotion)
    }

    private fun load(reveal: Boolean) {
        if (closed) return
        dismissActions()
        val loadId = loads.start(reveal)
        loader.execute {
            if (closed) return@execute
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val snapshot = AppCatalog.query(activity)
            val groups = HashMap<String, String>(snapshot.entries.size)
            val custMgr = AppCustomizationManager.getInstance(activity)
            val customGroupList = custMgr.customGroups()
            for (entry in snapshot.entries) {
                if (closed) return@execute
                groups[entry.pkg] = AppOrganization.resolveGroup(entry.pkg, entry.label, entry.isGame, custMgr.getGroup(entry.pkg))
            }
            main.post {
                if (closed || !loads.isLatest(loadId)) return@post
                resolvedGroups.clear(); resolvedGroups.putAll(groups)
                customGroups = customGroupList
                fill(ArrayList(snapshot.entries))
                if (loads.takeReveal()) reveal()
            }
        }
    }

    private fun fill(catalogue: MutableList<AppCatalog.Entry>) {
        totalApps = catalogue.size
        val home = catalogue.associate { it.pkg to onHome.test(it.pkg) }
        catalogTime = System.currentTimeMillis()
        val collator = Collator.getInstance()
        catalogue.sortWith { a, b ->
            val ha = home[a.pkg] == true; val hb = home[b.pkg] == true
            if (selectionMode) LibraryApps.compareCatalog(ha, a.label, a.pkg, hb, b.label, b.pkg, collator)
            else {
                val p = LibraryApps.comparePriority(ha, a.firstInstallTime, hb, b.firstInstallTime, catalogTime)
                if (p != 0) p else collator.compare(a.label, b.label).let { if (it != 0) it else a.pkg.compareTo(b.pkg) }
            }
        }
        allApps = catalogue
        applyFilters()
        showCatalog()
    }

    private fun applyFilters() {
        apps = allApps.filter { entry ->
            AppOrganization.matches(
                label = entry.label,
                pkg = entry.pkg,
                resolvedGroup = resolvedGroups[entry.pkg] ?: AppOrganization.GROUP_TOOLS,
                activeGroup = activeGroup,
                activeInitial = activeInitial,
                query = searchQuery
            )
        }
    }

    private fun groupChipLabel(group: String): String = when (group) {
        AppOrganization.GROUP_ALL -> activity.getString(R.string.app_group_all)
        AppOrganization.GROUP_MEDIA -> activity.getString(R.string.app_group_media)
        AppOrganization.GROUP_GAMES -> activity.getString(R.string.app_group_games)
        AppOrganization.GROUP_TOOLS -> activity.getString(R.string.app_group_tools)
        else -> group
    }

    private fun makeChip(title: String, selected: Boolean, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = title
        setTextSize(12f)
        setTextColor(activity.getColor(if (selected) R.color.drawer_seg_selected_text else R.color.glass_text))
        setBackgroundResource(R.drawable.drawer_seg_bg)
        isSelected = selected
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setSingleLine(true)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(5), dp(12), dp(5))
        setOnClickListener { onClick() }
    }

    private fun promptKeywordSearch() {
        val input = EditText(activity).apply {
            setSingleLine(true)
            setHint(R.string.library_search_hint)
            setText(searchQuery)
            setSelection(searchQuery.length)
        }
        GlassDialogBuilder(activity)
            .setTitle(R.string.library_search_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                searchQuery = input.text.toString().trim()
                searchBarOpen = searchBarOpen || searchQuery.isNotEmpty()
                selectedPosition = 0; selectedOffset = 0; selectedPackage = null
                applyFilters(); showCatalog()
            }
            .setNeutralButton(R.string.library_filter_clear) { _, _ ->
                searchQuery = ""; activeInitial = null
                selectedPosition = 0; selectedOffset = 0; selectedPackage = null
                applyFilters(); showCatalog()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun bindIcon(icon: ImageView, app: AppCatalog.Entry) {
        if (closed) return
        val pkg = app.pkg
        icon.tag = pkg
        val cached = icons[pkg]
        icon.setImageDrawable(cached)
        if (cached != null || !iconsLoading.add(pkg)) return
        val pm = activity.packageManager
        loader.execute {
            if (closed) return@execute
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val bound = maxOf(192, dp(120))
            val raw = runCatching { pm.getActivityIcon(app.componentName()) }.getOrNull()
                ?: runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
            val loaded = raw?.let { runCatching { ArtworkBudget.capBitmapDrawable(activity.resources, it, bound, bound) }.getOrNull() }
            main.post {
                iconsLoading.remove(pkg)
                if (closed) return@post
                val shown = loaded ?: activity.getDrawable(R.drawable.ic_apps)
                if (shown != null) icons[pkg] = shown
                if (pkg == icon.tag) icon.setImageDrawable(shown)
            }
        }
    }

    private fun hint(home: Boolean): String = if (selectionMode) {
        "${activity.getString(android.R.string.ok)}: ${activity.getString(if (home) R.string.library_remove_shortcut else R.string.library_add_home)}"
    } else activity.getString(if (home || okOpens) R.string.library_hint_open else R.string.library_hint_add)

    private fun showCatalog(focusFilterBar: Boolean = false) {
        stopHighlight()
        val desiredH = dp(if (searchBarOpen) 374 else 332)
        resize(catalogWidth, desiredH)
        panel.removeAllViews()
        groupRow = null; letterRow = null

        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(4), dp(8), dp(2))
            addView(text(activity.getString(R.string.app_library), R.style.TextAppearance_Aura_Title).apply {
                gravity = Gravity.CENTER_VERTICAL; setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, dp(34), 1f))
            val countText = if (apps.size == totalApps) {
                activity.resources.getQuantityString(R.plurals.library_app_count, totalApps, totalApps)
            } else {
                "${apps.size} / $totalApps"
            }
            addView(text(countText, R.style.TextAppearance_Aura_Caption).apply {
                setSingleLine(true)
            }, LinearLayout.LayoutParams(-2, -2))
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, dp(38)))

        // Group chips + Quick Search toggle bar
        val groupsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
        }
        val gRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
        }
        groupRow = gRow
        val groupKeys = ArrayList<String>().apply {
            addAll(AppOrganization.BUILTIN_GROUPS)
            addAll(customGroups)
        }
        var activeGroupView: View? = null
        for (g in groupKeys) {
            val isSel = g == activeGroup
            val chip = makeChip(groupChipLabel(g), isSel) {
                if (activeGroup != g) {
                    activeGroup = g; activeInitial = null
                    selectedPosition = 0; selectedOffset = 0; selectedPackage = null
                    applyFilters(); showCatalog(focusFilterBar = true)
                }
            }
            chip.setOnKeyListener { _, key, ev ->
                if (ev.action == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (letterRow != null && letterRow!!.childCount > 0) letterRow!!.getChildAt(0).requestFocus()
                    else catalog?.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    true
                } else false
            }
            if (isSel) activeGroupView = chip
            gRow.addView(chip, LinearLayout.LayoutParams(-2, dp(30)).apply { marginEnd = dp(6) })
        }
        val searchLabel = if (searchQuery.isNotEmpty()) "🔍 $searchQuery"
        else if (activeInitial != null) "🔍 $activeInitial"
        else activity.getString(R.string.library_search_pill)
        val searchToggle = makeChip(searchLabel, searchBarOpen || searchQuery.isNotEmpty() || activeInitial != null) {
            searchBarOpen = !searchBarOpen
            if (!searchBarOpen && activeInitial != null) {
                activeInitial = null; applyFilters()
            }
            showCatalog(focusFilterBar = true)
        }
        gRow.addView(searchToggle, LinearLayout.LayoutParams(-2, dp(30)).apply { marginEnd = dp(6) })
        groupsScroll.addView(gRow)
        panel.addView(groupsScroll, LinearLayout.LayoutParams(-1, dp(38)))

        // Expandable A-Z / Pinyin Initial Quick Jump Ribbon + Keyword Prompt
        if (searchBarOpen) {
            val lettersScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
            }
            val lRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(2), dp(10), dp(4))
            }
            letterRow = lRow
            val kwBtn = makeChip(
                if (searchQuery.isEmpty()) activity.getString(R.string.library_keyword_pill) else "⌨ $searchQuery ✕",
                searchQuery.isNotEmpty()
            ) { promptKeywordSearch() }
            lRow.addView(kwBtn, LinearLayout.LayoutParams(-2, dp(28)).apply { marginEnd = dp(6) })

            val allInitialBtn = makeChip(activity.getString(R.string.app_group_all), activeInitial == null) {
                if (activeInitial != null) {
                    activeInitial = null; selectedPosition = 0; selectedOffset = 0; selectedPackage = null
                    applyFilters(); showCatalog(focusFilterBar = true)
                }
            }
            lRow.addView(allInitialBtn, LinearLayout.LayoutParams(-2, dp(28)).apply { marginEnd = dp(5) })

            val populated = allApps.asSequence()
                .filter { activeGroup.isEmpty() || activeGroup.equals(resolvedGroups[it.pkg], ignoreCase = true) }
                .map { AppOrganization.initialOf(it.label) }
                .toSortedSet()
            for (ch in populated) {
                val c = makeChip(ch.toString(), activeInitial == ch) {
                    activeInitial = if (activeInitial == ch) null else ch
                    selectedPosition = 0; selectedOffset = 0; selectedPackage = null
                    applyFilters(); showCatalog(focusFilterBar = false)
                }
                c.setOnKeyListener { _, key, ev ->
                    if (ev.action == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_DPAD_DOWN) {
                        catalog?.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus(); true
                    } else false
                }
                lRow.addView(c, LinearLayout.LayoutParams(-2, dp(28)).apply { marginEnd = dp(5) })
            }
            lettersScroll.addView(lRow)
            panel.addView(lettersScroll, LinearLayout.LayoutParams(-1, dp(36)))
        }

        instructions = text(hint(false), R.style.TextAppearance_Aura_Caption).apply {
            setSingleLine(true); ellipsize = TextUtils.TruncateAt.END; setPadding(dp(12), 0, dp(12), dp(4))
        }
        panel.addView(instructions, LinearLayout.LayoutParams(-1, dp(22)))
        panel.isFocusableInTouchMode = apps.isEmpty()
        if (apps.isEmpty()) {
            instructions.visibility = View.GONE
            panel.addView(text(activity.getString(if (allApps.isEmpty()) R.string.library_empty else R.string.library_no_matches), R.style.TextAppearance_Aura_Title).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(12), dp(14), dp(12), dp(8))
            }, LinearLayout.LayoutParams(-1, -2))
            (activeGroupView ?: searchToggle).requestFocus(); return
        }

        val shelfLayout = FrameLayout(activity).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; clipChildren = false }
        shelf = shelfLayout
        val list = RecyclerView(activity).apply {
            layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            layoutManager = object : LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false) {
                override fun isLayoutRTL() = rtl
            }
            itemAnimator = null; overScrollMode = View.OVER_SCROLL_NEVER; clipToPadding = false
            setPadding(dp(10), dp(8), dp(10), dp(8)); adapter = Catalog()
        }
        catalog = list
        shelfLayout.addView(list, FrameLayout.LayoutParams(-1, -1))
        val glow = GlassView(activity, null).apply {
            setRadius(dp(20).toFloat()); alpha = 0f; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        highlight = glow
        shelfLayout.addView(glow, FrameLayout.LayoutParams(dp(144), dp(180)))
        libraryHighlight = FocusHighlight(shelfLayout, list, glow, animations, reducedMotion, animations && !reducedMotion, false, 20, false, 10f)
        panel.addView(shelfLayout, LinearLayout.LayoutParams(-1, 0, 1f))

        val target = apps.indexOfFirst { it.pkg == selectedPackage }
            .let { if (it >= 0) it else minOf(selectedPosition, apps.size - 1) }
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(target, selectedOffset)
        list.post {
            if (catalog != list || !popup.isShowing) return@post
            if (focusFilterBar) (activeGroupView ?: searchToggle).requestFocus()
            else list.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus()
        }
    }

    private fun dismissActions() { actionPopup?.dismiss(); actionPopup = null }

    private fun restoreCardFocus() {
        val list = catalog ?: return
        if (!popup.isShowing) return
        list.post {
            if (catalog != null && popup.isShowing && actionPopup == null) {
                catalog?.findViewHolderForAdapterPosition(selectedPosition)?.itemView?.requestFocus()
            }
        }
    }

    private fun measureCardOffset(pos: Int): Int {
        val list = catalog ?: return 0
        val card = list.findViewHolderForAdapterPosition(pos)?.itemView ?: return 0
        val lp = card.layoutParams as RecyclerView.LayoutParams
        val lm = list.layoutManager ?: return 0
        return if (rtl) list.width - list.paddingRight - lm.getDecoratedRight(card) - lp.rightMargin
        else lm.getDecoratedLeft(card) - lp.leftMargin - list.paddingLeft
    }

    private fun changeHome(app: AppCatalog.Entry, add: Boolean) {
        if (!LibraryApps.save(activity, app.pkg, add)) {
            GlassHud.show(activity, R.string.library_save_failed, long = true); return
        }
        if (selectionMode) {
            val pos = apps.indexOf(app)
            val next = if (add) -1 else LibraryApps.nextAfterRemoval(pos, apps.size)
            selectedOffset = if (!add) measureCardOffset(pos) else 0
            selectedPackage = if (next >= 0) apps[next].pkg else app.pkg
            changed.run(); fill(ArrayList(apps)); return
        }
        selectedOffset = 0
        if (add) {
            selectedOffset = measureCardOffset(selectedPosition)
            val next = LibraryApps.nextFocus(selectedPosition, apps.size) { !onHome.test(apps[it].pkg) }
            if (next >= 0) { selectedPackage = apps[next].pkg; selectedPosition = next }
        }
        dismissActions(); changed.run(); refresh()
    }

    private fun open(app: AppCatalog.Entry) {
        AppLaunchRouter.openPackage(
            context = activity,
            pkg = app.pkg,
            label = app.label,
            explicitComponent = app.componentName(),
            isLeanback = app.isTv,
            animations = animations,
            reducedMotion = reducedMotion,
            onBeforeLaunch = ::close
        )
    }

    private fun showActions(app: AppCatalog.Entry, anchor: View) {
        dismissActions()
        val pkg = app.pkg
        selectedPackage = pkg
        libraryHighlight?.settle()
        val menuPanel = activity.layoutInflater.inflate(R.layout.popup_inputs, panel, false)
        val rows = menuPanel.findViewById<LinearLayout>(R.id.rows)
        var createdMenu: PopupWindow? = null
        createdMenu = GlassPopupMenu.create(menuPanel, dp(220)) {
            if (actionPopup === createdMenu) actionPopup = null
            restoreCardFocus()
        }
        actionPopup = createdMenu
        GlassPopupMenu.addRow(activity, rows, title = activity.getString(R.string.library_open), reducedMotion = reducedMotion) { open(app) }
        val home = onHome.test(pkg)
        GlassPopupMenu.addRow(
            activity, rows,
            title = activity.getString(if (home) R.string.library_remove_shortcut else R.string.library_add_home),
            reducedMotion = reducedMotion
        ) { changeHome(app, !home) }
        SystemSettings.appInfo(activity, pkg)?.let { info ->
            GlassPopupMenu.addRow(activity, rows, title = activity.getString(R.string.library_app_info), reducedMotion = reducedMotion) {
                close()
                AppLaunchRouter.openIntent(activity, info)
            }
        }
        GlassPopupMenu.showAnchored(activity, createdMenu, menuPanel, rows, anchor, panel, density, reducedMotion)
        rows.getChildAt(0).requestFocus()
    }

    private fun text(value: String, appearance: Int) = TextView(activity).apply {
        text = value; setTextAppearance(appearance); letterSpacing = 0.01f; includeFontPadding = false
    }

    private fun dp(value: Int) = Math.round(value * density)

    private inner class Catalog : RecyclerView.Adapter<Row>() {
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Row {
            val row = FrameLayout(activity).apply {
                layoutParams = RecyclerView.LayoutParams(dp(132), dp(170)).apply { setMargins(dp(6), dp(2), dp(6), dp(2)) }
                setPadding(dp(10), dp(12), dp(10), dp(10))
                isFocusableInTouchMode = true; isClickable = true
                setBackgroundResource(R.drawable.settings_choice_bg)
            }
            val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            row.addView(content, FrameLayout.LayoutParams(-1, -1))
            content.addView(ImageView(activity).apply { id = R.id.icon; scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(60), dp(60)))
            content.addView(text("", R.style.TextAppearance_Aura).apply { id = R.id.title; gravity = Gravity.CENTER; maxLines = 2 },
                LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(10) })
            content.addView(text("", R.style.TextAppearance_Aura_Meta).apply { id = R.id.status; gravity = Gravity.CENTER; maxLines = 2 },
                LinearLayout.LayoutParams(-1, -2))
            row.addView(View(activity).apply { id = R.id.dot },
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(2), dp(2), 0) })
            return Row(row)
        }

        override fun onBindViewHolder(holder: Row, position: Int) {
            val app = apps[position]
            val pkg = app.pkg
            bindIcon(holder.itemView.findViewById(R.id.icon), app)
            holder.itemView.findViewById<TextView>(R.id.title).apply { text = app.label; ellipsize = TextUtils.TruncateAt.END }
            val home = onHome.test(pkg)
            val recent = !selectionMode && LibraryApps.recent(app.firstInstallTime, catalogTime)
            holder.itemView.findViewById<TextView>(R.id.status).apply {
                setText(if (home) R.string.library_on_home else if (recent) R.string.library_recent else R.string.library_add_home)
                visibility = if (home || !okOpens) View.VISIBLE else View.INVISIBLE
            }
            holder.itemView.isSelected = home
            holder.itemView.findViewById<View>(R.id.dot).apply {
                val sz = dp(if (home) 18 else 8)
                if (layoutParams.width != sz || layoutParams.height != sz) {
                    layoutParams = layoutParams.apply { width = sz; height = sz }
                }
                setBackgroundResource(if (home) R.drawable.library_check else R.drawable.library_recent_dot)
                visibility = if (home || recent) View.VISIBLE else View.GONE
            }
            holder.itemView.setOnClickListener {
                val onHomeNow = onHome.test(pkg)
                if (LibraryApps.okOpens(selectionMode, okOpens, onHomeNow)) open(app) else changeHome(app, !onHomeNow)
            }
            holder.itemView.setOnLongClickListener(if (selectionMode) null else View.OnLongClickListener { showActions(app, it); true })
            holder.itemView.setOnFocusChangeListener { v, focused ->
                if (!focused) return@setOnFocusChangeListener
                selectedPackage = pkg; instructions.text = hint(onHome.test(pkg))
                v.post { if (v.hasFocus() && catalog != null) libraryHighlight?.focus(v, 1f, 0f) }
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) selectedPosition = idx
            }
            holder.itemView.setOnKeyListener { _, key, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                if (key == KeyEvent.KEYCODE_DPAD_UP) {
                    libraryHighlight?.hide(true)
                    val targetRow = letterRow?.takeIf { it.childCount > 0 } ?: groupRow
                    targetRow?.getChildAt(0)?.requestFocus()
                    return@setOnKeyListener true
                }
                val idx = holder.bindingAdapterPosition
                key == KeyEvent.KEYCODE_DPAD_DOWN
                    || (if (rtl) key == KeyEvent.KEYCODE_DPAD_RIGHT else key == KeyEvent.KEYCODE_DPAD_LEFT) && idx == 0
                    || (if (rtl) key == KeyEvent.KEYCODE_DPAD_LEFT else key == KeyEvent.KEYCODE_DPAD_RIGHT) && idx == apps.size - 1
            }
        }

        override fun getItemCount() = apps.size
    }

    private class Row(view: View) : RecyclerView.ViewHolder(view)
}
