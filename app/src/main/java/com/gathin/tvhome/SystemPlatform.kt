package com.gathin.tvhome

import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.GlassPopupMenu
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.library.AppPinLock
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.platform.AppLaunchRouter
import com.gathin.tvhome.wallpaper.WallpaperCaptions
import android.app.Activity
import android.app.role.RoleManager
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import java.util.function.BiFunction

/** Translucent floating Quick Settings panel opened by the remote Settings button when settings_key_panel is on. */
class QuickSettingsActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_quick_settings)
        val rows = findViewById<LinearLayout>(R.id.panel).also { GlassSurface.apply(it, false); FocusMotion.install(it) }
        if (resources.getBoolean(R.bool.rtl_menu_bar)) {
            val lp = rows.layoutParams as FrameLayout.LayoutParams
            val inset = lp.marginEnd
            lp.gravity = Gravity.TOP or Gravity.LEFT
            lp.marginEnd = 0; lp.setMargins(inset, lp.topMargin, 0, lp.bottomMargin)
            rows.layoutParams = lp
        }
        findViewById<View>(R.id.scrim).setOnClickListener { finish() }
        addRow(rows, R.drawable.ic_settings, R.string.tv_settings, 0, SystemSettings.intent(this, Settings.ACTION_SETTINGS))
        addRow(rows, R.drawable.ic_picture, R.string.quick_picture, 0, SystemSettings.intent(this, Settings.ACTION_DISPLAY_SETTINGS))
        addRow(rows, R.drawable.ic_wifi, R.string.quick_network, 0, SystemSettings.intent(this, Settings.ACTION_WIFI_SETTINGS))
        addRow(rows, R.drawable.ic_apps, R.string.quick_apps, R.string.quick_apps_hint, SystemSettings.intent(this, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS))
        addRow(rows, R.drawable.ic_home_settings, R.string.launcher_settings, 0, Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_LAUNCHER_SETTINGS))
        rows.getChildAt(0).requestFocus()
    }

    override fun onNewIntent(intent: Intent?) { super.onNewIntent(intent); finish() }
    override fun onPause() { super.onPause(); finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }

    private fun addRow(rows: LinearLayout, icon: Int, title: Int, status: Int, target: Intent) {
        val reduced = Config.cached(this)?.reducedMotion ?: false
        GlassPopupMenu.addRow(
            activity = this,
            rows = rows,
            iconRes = icon,
            title = getString(title),
            statusText = if (status != 0) getString(status) else null,
            reducedMotion = reduced
        ) {
            AppLaunchRouter.openIntent(this@QuickSettingsActivity, target)
            finish()
        }
    }
}

/** ContentProvider allowing ADB/theme.sh (WRITE_SECURE_SETTINGS) to write allowed theme files on scoped-storage TVs. */
class ThemeProvider : ContentProvider() {
    @Throws(FileNotFoundException::class)
    private fun file(uri: Uri): File {
        val path = ThemeFiles.path(uri.pathSegments)
        val dir = context?.let(Config::dir)
        if (dir == null || path == null) throw FileNotFoundException(uri.toString())
        val f = File(dir, path)
        val parent = f.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw FileNotFoundException(uri.toString())
        return f
    }

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(
        file(uri),
        if ("w" in mode) ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
        else ParcelFileDescriptor.MODE_READ_ONLY
    )

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
        val dir = context?.let(Config::dir)
        if (dir != null && ThemeFiles.isCollection(uri.pathSegments)) {
            return File(dir, ThemeFiles.WALLPAPERS).listFiles { _, name -> ThemeFiles.collectionImage(name) }
                ?.count { it.delete() } ?: 0
        }
        return try { if (file(uri).delete()) 1 else 0 } catch (_: FileNotFoundException) { 0 }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** Standard settings intent resolution with vendor fallback for OEM/China/Fire OS TVs. */
object SystemSettings {
    fun intent(context: Context, action: String): Intent {
        val standard = Intent(action)
        val resolved = context.packageManager.resolveActivity(standard, PackageManager.MATCH_DEFAULT_ONLY)
        if (resolved != null && "CTSDummy" !in resolved.activityInfo.name) return standard
        return vendorIntent(context) ?: standard
    }

    fun vendorIntent(context: Context): Intent? {
        val pm = context.packageManager
        for (value in context.resources.getStringArray(R.array.settings_fallback_components)) {
            val comp = ComponentName.unflattenFromString(value) ?: continue
            if (runCatching { pm.getPackageInfo(comp.packageName, 0) }.isSuccess) return Intent().setComponent(comp)
        }
        return null
    }

    fun appInfo(context: Context, pkg: String): Intent? =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            .takeIf { context.packageManager.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY) != null }
}

/** Resolves HOME role vs active HOME handler on Android TV / Google TV. */
object DefaultHome {
    fun holdsRole(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val roles = context.getSystemService(RoleManager::class.java)
        return roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) && roles.isRoleHeld(RoleManager.ROLE_HOME)
    }

    fun resolvedPackage(context: Context): String {
        val home = context.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
        )
        return home?.activityInfo?.packageName.orEmpty()
    }

    fun redirectPackage(holdsRole: Boolean, ownPackage: String, resolvedPackage: String): String =
        if (holdsRole && resolvedPackage != ownPackage && resolvedPackage != "android") resolvedPackage else ""

    fun redirectPackage(context: Context): String =
        redirectPackage(holdsRole(context), context.packageName, resolvedPackage(context))

    fun selectionIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = context.getSystemService(RoleManager::class.java)
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) && !roles.isRoleHeld(RoleManager.ROLE_HOME)) {
                return roles.createRequestRoleIntent(RoleManager.ROLE_HOME)
            }
        }
        return Intent(Settings.ACTION_HOME_SETTINGS)
    }
}

/** Lets the user switch default HOME through system UI without privileged permissions. */
class HomeSettingsActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) return
        @Suppress("DEPRECATION")
        try { startActivityForResult(DefaultHome.selectionIntent(this), 1) }
        catch (_: Exception) {
            try { startActivityForResult(Intent(Settings.ACTION_HOME_SETTINGS), 1) }
            catch (_: Exception) { GlassHud.show(applicationContext, R.string.not_available, long = true); finish() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        HomeKeyService.refreshHomeChoice(); finish()
    }
}

/** Whitelist of theme file paths exposed by ThemeProvider. */
object ThemeFiles {
    const val WALLPAPERS = "wallpapers"
    private val IMAGE = Regex("[A-Za-z0-9_.-]+\\.(jpg|jpeg|png|webp)", RegexOption.IGNORE_CASE)

    fun path(segments: List<String>?): String? = when {
        segments == null -> null
        segments.size == 1 -> segments[0].takeIf { it == Config.FILE_NAME || it == "wallpaper.jpg" || it == "theme_revision" }
        segments.size == 2 && segments[0] == WALLPAPERS && (collectionImage(segments[1]) || segments[1] == WallpaperCaptions.FILE_NAME) ->
            "$WALLPAPERS/${segments[1]}"
        else -> null
    }

    fun isCollection(segments: List<String>?): Boolean = segments?.size == 1 && segments[0] == WALLPAPERS
    fun collectionImage(name: String?): Boolean = name != null && !name.startsWith(".") && IMAGE.matches(name)
}

/** Applies configured per-launcher locale tag without modifying system language. */
object LauncherLocale {
    private val TAG = Regex("[a-z]{2,3}(-[A-Za-z0-9]{2,8})?")

    fun parse(tag: String?): Locale? {
        val t = tag?.trim() ?: return null
        return if (TAG.matches(t)) Locale.forLanguageTag(t) else null
    }

    fun wrap(base: Context): Context {
        val locale = parse(Config.cached(base)?.locale) ?: return base
        Locale.setDefault(locale)
        return base.createConfigurationContext(Configuration(base.resources.configuration).apply { setLocale(locale) })
    }
}

/** Handles market://launch?id=<package> deep links from Android TV Remote via unified [AppLaunchRouter]. */
class AppLaunchActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pkg = intent?.data?.getQueryParameter("id")?.trim().orEmpty()
        if (pkg.isEmpty()) { finish(); return }
        val cfg = Config.cached(this)
        val needsPin = AppPinLock.hasPin(this) && AppCustomizationManager.getInstance(this).isLocked(pkg)
        if (!needsPin) {
            AppLaunchRouter.openPackage(
                context = this, pkg = pkg, launchActions = cfg?.launchActions,
                animations = cfg?.animations ?: true, reducedMotion = cfg?.reducedMotion ?: false,
                enforcePinLock = false
            )
            finish()
            return
        }
        AppLaunchRouter.openPackage(
            context = this, pkg = pkg, launchActions = cfg?.launchActions,
            animations = cfg?.animations ?: true, reducedMotion = cfg?.reducedMotion ?: false,
            enforcePinLock = true, onBeforeLaunch = { finish() }, onPinCancelled = { finish() }
        )
    }
}

/** Bridges com.android.tv.action.VIEW_INPUTS to MainActivity's Inputs menu. */
class InputsRequestActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(LauncherLocale.wrap(base))
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_VIEW_INPUTS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

/** Invisible activity opened once at boot by HomeKeyService to elicit a foreground window event. */
class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.post { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
    }
}

/** Releases visual caches only when Home is off-screen under memory trim pressure. */
object MemoryTrimPolicy {
    fun shouldRelease(level: Int, homeStarted: Boolean): Boolean =
        !homeStarted && (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
            || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
}

/** Selects a configured package-scoped launch action only when it resolves. */
object LaunchActions {
    fun <T> select(pkg: String, actions: Map<String, String>, fallback: T, resolver: BiFunction<String, String, T>): T {
        val action = actions[pkg] ?: return fallback
        return resolver.apply(pkg, action) ?: fallback
    }
}

/** Tracks and formats when each app was last opened from Home. */
object LastOpened {
    private const val PREFS = "last_opened"

    fun record(ctx: Context, pkg: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(pkg, System.currentTimeMillis()).apply()

    fun get(ctx: Context, pkg: String?): Long =
        if (pkg == null) 0L else ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(pkg, 0L)

    fun describe(ctx: Context, whenMs: Long): String {
        val now = System.currentTimeMillis()
        val clamped = minOf(whenMs, now - DateUtils.MINUTE_IN_MILLIS)
        if (now - clamped < DateUtils.HOUR_IN_MILLIS) {
            return DateUtils.getRelativeTimeSpanString(clamped, now, DateUtils.MINUTE_IN_MILLIS).toString()
        }
        var day = DateUtils.getRelativeTimeSpanString(clamped, now, DateUtils.DAY_IN_MILLIS).toString()
        if (Locale.getDefault().language == "en" && (day.startsWith("Yesterday") || day.startsWith("Today"))) {
            day = day[0].lowercaseChar() + day.substring(1)
        }
        return "$day, ${DateUtils.formatDateTime(ctx, clamped, DateUtils.FORMAT_SHOW_TIME)}"
    }
}
