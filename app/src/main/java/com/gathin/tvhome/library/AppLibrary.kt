package com.gathin.tvhome.library

import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.cards.Cards
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.ArtworkBudget
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.SystemSettings
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.glass.GlassView
import com.gathin.tvhome.glass.UiFont
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.motion.FocusHighlight
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.LaunchMotion
import com.gathin.tvhome.motion.Motion
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.TextUtils
import android.util.AtomicFile
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.Collator
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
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

    private fun store(context: Context, removed: Boolean) =
        AtomicFile(File(context.filesDir, if (removed) "library_home_removed.txt" else "library_apps.txt"))

    fun load(context: Context): Set<String> = read(store(context, false))
    fun loadRemoved(context: Context): Set<String> = read(store(context, true))

    private fun read(file: AtomicFile): Set<String> = try {
        readStrict(file)
    } catch (e: Exception) {
        Log.w("TvHome.Library", "Could not read shortcuts", e)
        emptySet()
    }

    @Throws(IOException::class)
    private fun readStrict(file: AtomicFile): Set<String> {
        if (!file.baseFile.exists() && !File("${file.baseFile}.bak").exists()) return emptySet()
        file.openRead().use { input ->
            val bytes = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                if (bytes.size() + n > MAX_BYTES) throw IOException("Shortcut file too large")
                bytes.write(buf, 0, n)
            }
            return decode(String(bytes.toByteArray(), StandardCharsets.UTF_8))
        }
    }

    fun save(context: Context, pkg: String, onHome: Boolean): Boolean {
        val additions: Set<String>
        val removed: Set<String>
        try {
            additions = readStrict(store(context, false))
            removed = readStrict(store(context, true))
        } catch (e: Exception) {
            Log.w("TvHome.Library", "Keeping unreadable shortcut choices unchanged", e)
            return false
        }
        if (onHome) {
            if (!write(store(context, false), additions, pkg, true)) return false
            return pkg !in removed || write(store(context, true), removed, pkg, false)
        }
        if (!write(store(context, true), removed, pkg, true)) return false
        if (pkg in additions) write(store(context, false), additions, pkg, false)
        return true
    }

    private fun write(file: AtomicFile, saved: Set<String>, pkg: String, added: Boolean): Boolean {
        var out: FileOutputStream? = null
        return try {
            val bytes = encode(change(saved, pkg, added)).toByteArray(StandardCharsets.UTF_8)
            out = file.startWrite(); out.write(bytes); file.finishWrite(out); true
        } catch (e: Exception) {
            out?.let(file::failWrite)
            Log.w("TvHome.Library", "Could not save shortcut choice", e)
            false
        }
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
    private data class Known(val updated: Long, val label: String, val locale: String)

    private val loader = LatestTaskExecutor("app-library")
    private val main = Handler(Looper.getMainLooper())
    private val icons = HashMap<String, Drawable>()
    private val iconsLoading = HashSet<String>()
    @Volatile private var closed = false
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
            dismissActions(); stopHighlight(); icons.clear(); dismissed.run()
        }
    }

    private lateinit var instructions: TextView
    private var totalApps = 0
    private var allApps: List<ResolveInfo> = emptyList()
    private var apps: List<ResolveInfo> = emptyList()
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
    private val installTimes = HashMap<String, Long>()
    private val labels = HashMap<String, String>()
    private val tvPackages = HashSet<String>()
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
            closed = true; loader.shutdownNow(); main.removeCallbacksAndMessages(null); dismissed.run()
        }
    }

    fun show() = load(true)
    fun refresh() = load(false)

    private fun reveal() {
        popup.showAtLocation(activity.window.decorView, Gravity.CENTER, 0, 0)
        val container = panel.rootView
        (container.layoutParams as? WindowManager.LayoutParams)?.let { lp ->
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            lp.dimAmount = 0.55f
            activity.windowManager.updateViewLayout(container, lp)
        }
        Motion.fadeInPanel(panel, reducedMotion)
    }

    private fun load(reveal: Boolean) {
        if (closed) return
        dismissActions()
        val loadId = loads.start(reveal)
        val pm = activity.packageManager
        val self = activity.packageName
        val locale = activity.resources.configuration.locales.toLanguageTags()
        loader.execute {
            if (closed) return@execute
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val unique = LinkedHashMap<String, ResolveInfo>()
            val tv = HashSet<String>()
            for (cat in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
                for (info in pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0)) {
                    val ai = info.activityInfo ?: continue
                    if (!ai.exported) continue
                    val pkg = ai.packageName
                    if (cat == Intent.CATEGORY_LEANBACK_LAUNCHER) tv.add(pkg)
                    if (pkg != self) unique.putIfAbsent(pkg, info)
                }
            }
            val names = HashMap<String, String>()
            val installed = HashMap<String, Long>()
            val groups = HashMap<String, String>()
            val custMgr = AppCustomizationManager.getInstance(activity)
            val customGroupList = custMgr.customGroups()
            for ((pkg, info) in unique) {
                if (closed) return@execute
                var updated = 0L
                var isGame = false
                try {
                    val pi = pm.getPackageInfo(pkg, 0)
                    installed[pkg] = pi.firstInstallTime; updated = pi.lastUpdateTime
                    val appInfo = pi.applicationInfo
                    @Suppress("DEPRECATION")
                    isGame = appInfo != null && ((appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                        || (Build.VERSION.SDK_INT >= 26 && appInfo.category == ApplicationInfo.CATEGORY_GAME))
                } catch (_: Exception) { installed[pkg] = 0L }
                var known = KNOWN[pkg]
                if (known == null || known.updated != updated || known.locale != locale) {
                    known = Known(updated, loadLabel(pm, info), locale)
                    KNOWN[pkg] = known
                }
                names[pkg] = known.label
                groups[pkg] = AppOrganization.resolveGroup(pkg, known.label, isGame, custMgr.getGroup(pkg))
            }
            KNOWN.keys.retainAll(unique.keys)
            main.post {
                if (closed || !loads.isLatest(loadId)) return@post
                tvPackages.clear(); tvPackages.addAll(tv)
                installTimes.clear(); installTimes.putAll(installed)
                labels.clear(); labels.putAll(names)
                resolvedGroups.clear(); resolvedGroups.putAll(groups)
                customGroups = customGroupList
                fill(ArrayList(unique.values))
                if (loads.takeReveal()) reveal()
            }
        }
    }

    private fun fill(catalogue: MutableList<ResolveInfo>) {
        totalApps = catalogue.size
        val home = catalogue.associate { it.activityInfo.packageName to onHome.test(it.activityInfo.packageName) }
        catalogTime = System.currentTimeMillis()
        val collator = Collator.getInstance()
        catalogue.sortWith { a, b ->
            val pa = a.activityInfo.packageName; val pb = b.activityInfo.packageName
            val ha = home[pa] == true; val hb = home[pb] == true
            if (selectionMode) LibraryApps.compareCatalog(ha, label(a), pa, hb, label(b), pb, collator)
            else {
                val p = LibraryApps.comparePriority(ha, installTimes[pa] ?: 0L, hb, installTimes[pb] ?: 0L, catalogTime)
                if (p != 0) p else collator.compare(label(a), label(b)).let { if (it != 0) it else pa.compareTo(pb) }
            }
        }
        allApps = catalogue
        applyFilters()
        showCatalog()
    }

    private fun applyFilters() {
        apps = allApps.filter { ri ->
            val pkg = ri.activityInfo.packageName
            AppOrganization.matches(
                label = label(ri),
                pkg = pkg,
                resolvedGroup = resolvedGroups[pkg] ?: AppOrganization.GROUP_TOOLS,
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

    private fun label(app: ResolveInfo): String {
        val pkg = app.activityInfo.packageName
        return labels.getOrPut(pkg) { loadLabel(activity.packageManager, app) }
    }

    private fun bindIcon(icon: ImageView, app: ResolveInfo) {
        if (closed) return
        val pkg = app.activityInfo.packageName
        icon.tag = pkg
        val cached = icons[pkg]
        icon.setImageDrawable(cached)
        if (cached != null || !iconsLoading.add(pkg)) return
        val pm = activity.packageManager
        loader.execute {
            if (closed) return@execute
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val bound = maxOf(192, dp(120))
            val loaded = runCatching { ArtworkBudget.capBitmapDrawable(activity.resources, app.loadIcon(pm), bound, bound) }.getOrNull()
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
                .filter { activeGroup.isEmpty() || activeGroup.equals(resolvedGroups[it.activityInfo.packageName], ignoreCase = true) }
                .map { AppOrganization.initialOf(label(it)) }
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
        libraryHighlight = FocusHighlight(shelfLayout, list, glow, animations, reducedMotion, animations && !reducedMotion, false, 20, false, 6f)
        panel.addView(shelfLayout, LinearLayout.LayoutParams(-1, 0, 1f))

        val target = apps.indexOfFirst { it.activityInfo.packageName == selectedPackage }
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

    private fun changeHome(app: ResolveInfo, add: Boolean) {
        if (!LibraryApps.save(activity, app.activityInfo.packageName, add)) {
            Toast.makeText(activity, R.string.library_save_failed, Toast.LENGTH_LONG).show(); return
        }
        if (selectionMode) {
            val pos = apps.indexOf(app)
            val next = if (add) -1 else LibraryApps.nextAfterRemoval(pos, apps.size)
            selectedOffset = if (!add) measureCardOffset(pos) else 0
            selectedPackage = if (next >= 0) apps[next].activityInfo.packageName else app.activityInfo.packageName
            changed.run(); fill(ArrayList(apps)); return
        }
        selectedOffset = 0
        if (add) {
            selectedOffset = measureCardOffset(selectedPosition)
            val next = LibraryApps.nextFocus(selectedPosition, apps.size) { !onHome.test(apps[it].activityInfo.packageName) }
            if (next >= 0) { selectedPackage = apps[next].activityInfo.packageName; selectedPosition = next }
        }
        dismissActions(); changed.run(); refresh()
    }

    private fun open(app: ResolveInfo) {
        val pkg = app.activityInfo.packageName
        val appName = label(app)
        val launchNow = {
            close()
            val intent = Intent(Intent.ACTION_MAIN)
                .setComponent(ComponentName(pkg, app.activityInfo.name))
                .apply {
                    if (pkg in tvPackages) addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
            try { activity.startActivity(intent, LaunchMotion.options(activity, animations, reducedMotion)) }
            catch (_: ActivityNotFoundException) { toastCantOpen(app) }
            catch (_: SecurityException) { toastCantOpen(app) }
        }
        AppPinLock.guardLaunch(activity, pkg, appName, launchNow)
    }

    private fun toastCantOpen(app: ResolveInfo) =
        Toast.makeText(activity, activity.getString(R.string.cant_open, label(app)), Toast.LENGTH_SHORT).show()

    private fun showActions(app: ResolveInfo, anchor: View) {
        dismissActions()
        val pkg = app.activityInfo.packageName
        selectedPackage = pkg
        libraryHighlight?.settle()
        val menuPanel = activity.layoutInflater.inflate(R.layout.popup_inputs, panel, false).also {
            GlassSurface.apply(it, false); FocusMotion.install(it)
        }
        val rows = menuPanel.findViewById<LinearLayout>(R.id.rows)
        val menu = PopupWindow(menuPanel, dp(220), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true; animationStyle = 0; elevation = 0f
            setOnDismissListener { if (actionPopup === this) actionPopup = null; restoreCardFocus() }
        }
        actionPopup = menu
        addAction(rows, R.string.library_open) { open(app) }
        val home = onHome.test(pkg)
        addAction(rows, if (home) R.string.library_remove_shortcut else R.string.library_add_home) { changeHome(app, !home) }
        SystemSettings.appInfo(activity, pkg)?.let { info ->
            addAction(rows, R.string.library_app_info) {
                close()
                try { activity.startActivity(info) }
                catch (_: ActivityNotFoundException) { toastCantOpen(app) }
                catch (_: SecurityException) { toastCantOpen(app) }
            }
        }
        var menuWidth = dp(220)
        for (i in 0 until rows.childCount) {
            val title = rows.getChildAt(i).findViewById<TextView>(R.id.title)
            menuWidth = maxOf(menuWidth, Math.ceil(title.paint.measureText(title.text.toString()).toDouble()).toInt() + dp(58))
            title.ellipsize = TextUtils.TruncateAt.END
        }
        menuWidth = minOf(menuWidth, panel.width - dp(24))
        menu.width = menuWidth
        menuPanel.measure(View.MeasureSpec.makeMeasureSpec(menuWidth, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also(anchor::getLocationOnScreen)
        val pLoc = IntArray(2).also(panel::getLocationOnScreen)
        val screen = Rect(pLoc[0], pLoc[1], pLoc[0] + panel.width, pLoc[1] + panel.height)
        val x = (loc[0] + anchor.width - dp(12)).coerceIn(screen.left + dp(12), maxOf(screen.left + dp(12), screen.right - menuWidth - dp(12)))
        val y = (loc[1] + dp(8)).coerceIn(screen.top + dp(12), maxOf(screen.top + dp(12), screen.bottom - menuPanel.measuredHeight - dp(12)))
        menu.showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.START, x, y)
        Motion.revealPopup(menuPanel, -dp(8).toFloat(), 0f, reducedMotion)
        rows.getChildAt(0).requestFocus()
    }

    private fun addAction(rows: LinearLayout, labelRes: Int, action: () -> Unit) {
        val row = activity.layoutInflater.inflate(R.layout.item_input, rows, false).apply {
            findViewById<TextView>(R.id.title).setText(labelRes)
            isFocusableInTouchMode = true
            findViewById<View>(R.id.icon).visibility = View.GONE
            findViewById<View>(R.id.dot).visibility = View.GONE
            findViewById<View>(R.id.status).visibility = View.GONE
            setOnClickListener { action() }
            setOnKeyListener { v, key, ev ->
                val idx = rows.indexOfChild(v)
                ev.action == KeyEvent.ACTION_DOWN && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                    || (key == KeyEvent.KEYCODE_DPAD_UP && idx == 0) || (key == KeyEvent.KEYCODE_DPAD_DOWN && idx == rows.childCount - 1))
            }
        }
        rows.addView(row)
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
            val pkg = app.activityInfo.packageName
            bindIcon(holder.itemView.findViewById(R.id.icon), app)
            holder.itemView.findViewById<TextView>(R.id.title).apply { text = label(app); ellipsize = TextUtils.TruncateAt.END }
            val home = onHome.test(pkg)
            val recent = !selectionMode && LibraryApps.recent(installTimes[pkg] ?: 0L, catalogTime)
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

    companion object {
        private val KNOWN = ConcurrentHashMap<String, Known>()
        private fun loadLabel(pm: PackageManager, app: ResolveInfo): String =
            runCatching { Cards.cleanLabel(app.loadLabel(pm).toString(), app.activityInfo.packageName) }
                .getOrDefault(app.activityInfo.packageName)
    }
}
