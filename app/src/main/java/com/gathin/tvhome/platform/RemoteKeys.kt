package com.gathin.tvhome.platform
import com.gathin.tvhome.ClockActivity
import com.gathin.tvhome.HomeKeyService
import com.gathin.tvhome.InputKeyService
import com.gathin.tvhome.MainActivity
import com.gathin.tvhome.SystemSettings
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.tv.TvContract
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import java.util.function.Consumer
import java.util.function.ToIntFunction
import java.util.regex.Pattern

/** Remote button mapping & hold/tap press deduplication shared across HomeKeyService & InputKeyService. */
internal object RemoteKeys {
    const val HOLD_MS = 500L
    const val INPUTS = "inputs"
    private val NUMERIC_KEY = Pattern.compile("[0-9]{1,6}")
    private val KEYCODE_KEY = Pattern.compile("KEYCODE_[A-Z0-9_]+")
    private var presses: Presses? = null

    fun parseAppKeys(entries: Array<String>) = parseAppKeys(entries.asList(), KeyEvent::keyCodeFromString)
    fun parseAppKeys(entries: Iterable<String>) = parseAppKeys(entries, KeyEvent::keyCodeFromString)

    fun parseAppKeys(entries: Iterable<String?>, names: ToIntFunction<String>): Map<Int, String> = HashMap<Int, String>().apply {
        for (entry in entries) {
            val parts = entry?.split(":", limit = 2) ?: continue
            if (parts.size != 2 || parts[1].trim().isEmpty()) continue
            val key = parts[0].trim()
            val code = when {
                NUMERIC_KEY.matcher(key).matches() -> key.toInt()
                KEYCODE_KEY.matcher(key).matches() -> names.applyAsInt(key)
                else -> 0
            }
            if (code > 0) put(code, parts[1].trim())
        }
    }

    fun parseHoldAppKeys(entries: Array<String>) = parseHoldAppKeys(entries.asList(), KeyEvent::keyCodeFromString)
    fun parseHoldAppKeys(entries: Iterable<String?>) = parseHoldAppKeys(entries, KeyEvent::keyCodeFromString)
    fun parseHoldAppKeys(entries: Iterable<String?>, names: ToIntFunction<String>) = parseAppKeys(prefixed(entries, "hold:"), names)
    fun parseFrontAppKeys(entries: Iterable<String?>) = parseFrontAppKeys(entries, KeyEvent::keyCodeFromString)
    fun parseFrontAppKeys(entries: Iterable<String?>, names: ToIntFunction<String>) = parseAppKeys(prefixed(entries, "front:"), names)
    fun parseFrontAppScancodes(entries: Iterable<String?>) = parseAppScancodes(prefixed(entries, "front:"))
    fun parseHoldAppScancodes(entries: Iterable<String?>) = parseAppScancodes(prefixed(entries, "hold:"))

    fun parseAppScancodes(entries: Iterable<String?>): Map<Int, String> = HashMap<Int, String>().apply {
        for (entry in entries) {
            val parts = entry?.split(":", limit = 3) ?: continue
            if (parts.size != 3 || parts[0].trim() != "scan" || parts[2].trim().isEmpty()) continue
            val code = parts[1].trim()
            if (NUMERIC_KEY.matcher(code).matches()) code.toInt().takeIf { it > 0 }?.let { put(it, parts[2].trim()) }
        }
    }

    private fun prefixed(entries: Iterable<String?>, prefix: String) =
        entries.mapNotNull { it?.trim()?.takeIf { t -> t.startsWith(prefix) }?.substring(prefix.length)?.trim() }

    fun applyKeyFilter(service: AccessibilityService, keyFilter: Boolean) {
        if (keyFilter) return
        val info = service.serviceInfo ?: return
        info.flags = info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        service.serviceInfo = info
    }

    fun guidePackage(target: String?): String? =
        target?.takeIf { it.startsWith("guide:") }?.substring(6)?.trim()?.takeIf { it.isNotEmpty() }

    fun inputId(target: String?): String? =
        target?.takeIf { it.startsWith("input:") }?.substring(6)?.trim()?.takeIf { it.isNotEmpty() }

    fun inFront(target: String?, front: String?): Boolean {
        if (target == null || front.isNullOrEmpty()) return false
        val slash = target.indexOf('/')
        return (if (slash < 0) target else target.substring(0, slash)) == front
    }

    fun target(app: String?, holdApp: String?, heldMs: Long) =
        if (heldMs >= HOLD_MS && holdApp != null) holdApp else app

    fun globalAction(target: String, sdk: Int): Int = when (target) {
        "back" -> AccessibilityService.GLOBAL_ACTION_BACK
        "home" -> AccessibilityService.GLOBAL_ACTION_HOME
        "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
        "sleep" -> if (sdk >= 28) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else 0
        else -> 0
    }

    fun isAction(target: String) =
        target in setOf("back", "home", "recents", "mute", "sleep", "screensaver", "settings", "wifi")

    fun isActivity(target: String?) = target != null && inputId(target) == null && target.indexOf('/') > 0

    fun handle(ctx: Context, event: KeyEvent, app: String?, holdApp: String?): Boolean {
        if (app == null && holdApp == null) return false
        val p = presses ?: Presses(object : Presses.Timer {
            private val h = Handler(Looper.getMainLooper())
            override fun post(hold: Runnable, delayMs: Long) { h.postDelayed(hold, delayMs) }
            override fun cancel(hold: Runnable) { h.removeCallbacks(hold) }
        }).also { presses = it }
        val btn = "${event.deviceId}:${event.keyCode}:${event.scanCode}"
        when (event.action) {
            KeyEvent.ACTION_DOWN -> p.down(btn, event.eventTime, event.repeatCount, holdApp) { launch(ctx, it) }
            KeyEvent.ACTION_UP -> p.up(btn, event.eventTime, event.downTime, event.isCanceled, app, holdApp) { launch(ctx, it) }
        }
        return true
    }

    internal class Presses(private val timer: Timer) {
        interface Timer { fun post(hold: Runnable, delayMs: Long); fun cancel(hold: Runnable) }
        private class Press { var downAt = -1L; var upAt = -1L; var fired = false; var hold: Runnable? = null }
        private val buttons = HashMap<String, Press>()

        fun down(button: String, eventTime: Long, repeatCount: Int, holdApp: String?, open: Consumer<String>) {
            if (repeatCount != 0) return
            val press = buttons.getOrPut(button, ::Press)
            if (press.downAt == eventTime) return
            press.hold?.let(timer::cancel)
            press.downAt = eventTime; press.fired = false; press.hold = null
            if (holdApp == null) return
            press.hold = Runnable { press.hold = null; press.fired = true; open.accept(holdApp) }
                .also { timer.post(it, HOLD_MS) }
        }

        fun up(button: String, eventTime: Long, downTime: Long, canceled: Boolean, app: String?, holdApp: String?, open: Consumer<String?>) {
            val press = buttons.getOrPut(button, ::Press)
            if (press.upAt == eventTime) return
            val sawDown = press.downAt > press.upAt
            press.upAt = eventTime
            press.hold?.let(timer::cancel); press.hold = null
            if (canceled || (sawDown && press.fired)) return
            open.accept(target(app, holdApp, eventTime - if (sawDown) press.downAt else downTime))
        }
    }

    fun launch(ctx: Context, pkg: String?) {
        if (pkg == null || runAction(ctx, pkg)) return
        if (pkg == INPUTS) { start(ctx, Intent(ctx, MainActivity::class.java).setAction(MainActivity.ACTION_VIEW_INPUTS)); return }
        guidePackage(pkg)?.let {
            start(ctx, Intent(Intent.ACTION_VIEW).setDataAndType(TvContract.Programs.CONTENT_URI, "vnd.android.cursor.dir/program").setPackage(it))
            return
        }
        inputId(pkg)?.let {
            start(ctx, Intent(Intent.ACTION_VIEW).setDataAndType(TvContract.buildChannelUriForPassthroughInput(it), "vnd.android.cursor.item/channel"))
            return
        }
        if (isActivity(pkg)) {
            ComponentName.unflattenFromString(pkg)?.let { start(ctx, Intent().setComponent(it)) }
            return
        }
        val cfg = com.gathin.tvhome.Config.cached(ctx)
        AppLaunchRouter.openPackage(
            context = ctx,
            pkg = pkg,
            launchActions = cfg?.launchActions,
            animations = cfg?.animations ?: true,
            reducedMotion = cfg?.reducedMotion ?: false,
            recordLastOpened = true,
            enforcePinLock = ctx is android.app.Activity
        )
    }

    private fun runAction(ctx: Context, target: String): Boolean {
        if (!isAction(target)) return false
        val global = globalAction(target, Build.VERSION.SDK_INT)
        if (global != 0) { (ctx as? AccessibilityService)?.performGlobalAction(global); return true }
        when (target) {
            "mute" -> ctx.getSystemService(AudioManager::class.java)
                ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            "screensaver" -> {
                var dream = Intent(Intent.ACTION_MAIN).setClassName("com.android.systemui", "com.android.systemui.Somnambulator")
                if (ctx.packageManager.resolveActivity(dream, 0) == null) dream = Intent(ctx, ClockActivity::class.java)
                start(ctx, dream)
            }
            "settings" -> start(ctx, SystemSettings.intent(ctx, Settings.ACTION_SETTINGS))
            "wifi" -> start(ctx, SystemSettings.intent(ctx, Settings.ACTION_WIFI_SETTINGS))
        }
        return true
    }

    private fun start(ctx: Context, intent: Intent) {
        AppLaunchRouter.openIntent(ctx, intent, unavailableRes = 0)
    }
}
