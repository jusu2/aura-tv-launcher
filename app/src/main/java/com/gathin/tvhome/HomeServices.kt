package com.gathin.tvhome

import com.gathin.tvhome.platform.RemoteKeys
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import java.util.concurrent.atomic.AtomicBoolean

/** Coordinates Home, Settings, Volume, and custom app key routing via AccessibilityService. */
class HomeKeyService : AccessibilityService() {
    private var repairRecord = false
    private var settingsScancodes = IntArray(0)
    private var settingsKeycodes = IntArray(0)
    private var settingsPanel = false
    private var consumeVolumeKeys = false
    private var appKeys: Map<Int, String> = emptyMap()
    private var appScancodes: Map<Int, String> = emptyMap()
    private var holdAppKeys: Map<Int, String> = emptyMap()
    private var holdAppScancodes: Map<Int, String> = emptyMap()
    private var frontAppKeys: Map<Int, String> = emptyMap()
    private var frontAppScancodes: Map<Int, String> = emptyMap()
    private var frontPackage = ""

    private var unlockReceiver: BroadcastReceiver? = null
    private val stockHome = HashSet<String>()
    private var stockHomePackage = ""
    private var automaticHomeRedirect = false
    private var powerOnLiveTv = ""
    private var powerOnUntil = 0L
    private var homeLongPressHome = false
    private var powerOnAlways = false
    private var screenOnReceiver: BroadcastReceiver? = null
    private var gamepads: GamepadPassthrough? = null
    private var standbyExit: BroadcastReceiver? = null
    private var steppingOut = false
    private val handler = Handler(Looper.getMainLooper())
    private val redirectHome = Runnable { openSelectedHome() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        running = this
        settingsScancodes = resources.getIntArray(R.array.settings_key_scancodes)
        val users = getSystemService(UserManager::class.java)
        if (users.isUserUnlocked) { loadConfig(); return }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { stopWaitingForUnlock(); loadConfig() }
        }
        unlockReceiver = r
        registerReceiver(r, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        if (users.isUserUnlocked) { stopWaitingForUnlock(); loadConfig() }
    }

    private fun stopWaitingForUnlock() {
        unlockReceiver?.let { unregisterReceiver(it); unlockReceiver = null }
    }

    override fun onDestroy() {
        if (running === this) running = null
        handler.removeCallbacksAndMessages(null)
        stopWaitingForUnlock()
        screenOnReceiver?.let(::unregisterReceiver)
        disarmStandbyExit()
        gamepads?.stop()
        if (consumeVolumeKeys) VolumeKeys.stop()
        super.onDestroy()
    }

    private fun armStandbyExit() {
        if (standbyExit != null || !GuardKeep.offInStandby(this)) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) leaveForStandby()
            }
        }
        standbyExit = r
        registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_OFF))
        if (getSystemService(PowerManager::class.java)?.isInteractive == false) leaveForStandby()
    }

    private fun disarmStandbyExit() {
        standbyExit?.let { runCatching { unregisterReceiver(it) }; standbyExit = null }
    }

    private fun leaveForStandby() { steppingOut = true; GuardKeep.stepOut(this) }

    private fun loadConfig() {
        val bootHomeHandled = BootHome.startSelected(this, false)
        val config = Config.cached(this) ?: return
        repairRecord = config.restoreKeyServices
        if (repairRecord) ServiceRepair.connected(this, javaClass)
        settingsKeycodes = config.settingsKeycodes
        settingsPanel = config.settingsKeyPanel
        consumeVolumeKeys = config.consumeVolumeKeys
        appKeys = RemoteKeys.parseAppKeys(config.appKeys)
        appScancodes = RemoteKeys.parseAppScancodes(config.appKeys)
        RemoteKeys.applyKeyFilter(this, config.keyFilter)
        homeLongPressHome = config.homeLongPressHome
        frontAppKeys = RemoteKeys.parseFrontAppKeys(config.appKeys)
        frontAppScancodes = RemoteKeys.parseFrontAppScancodes(config.appKeys)
        automaticHomeRedirect = config.stockHomeRedirect.isEmpty()
        updateStockHome(if (automaticHomeRedirect) DefaultHome.redirectPackage(this) else config.stockHomeRedirect)
        val openOnStart = if (config.openOnStartChoice) getSharedPreferences(Config.SETTINGS_NAME, MODE_PRIVATE).getString(OpenOnStart.KEY, "").orEmpty() else ""
        powerOnLiveTv = if (config.powerOnHome && !config.bootToLiveTv && config.liveTvPackage != openOnStart) config.liveTvPackage else ""
        powerOnAlways = config.powerOnHomeAlways && !config.bootToLiveTv && openOnStart.isEmpty()
        if (powerOnLiveTv.isNotEmpty() || powerOnAlways) armPowerOnHome()
        else screenOnReceiver?.let { unregisterReceiver(it); screenOnReceiver = null; powerOnUntil = 0 }
        updateWindowEvents()
        if (!bootHomeHandled && (stockHome.isNotEmpty() || powerOnLiveTv.isNotEmpty())) probeAtBoot()
        armStandbyExit()
        holdAppKeys = RemoteKeys.parseHoldAppKeys(config.appKeys)
        holdAppScancodes = RemoteKeys.parseHoldAppScancodes(config.appKeys)
        if (config.gamepadPassthrough && config.keyFilter && gamepads == null) {
            gamepads = GamepadPassthrough(this).also { it.start() }
        }
    }

    private fun updateStockHome(homePackage: String) {
        if (homePackage == stockHomePackage && stockHome.isNotEmpty()) return
        stockHomePackage = homePackage; stockHome.clear()
        if (homePackage.isEmpty()) return
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(homePackage)
        packageManager.queryIntentActivities(home, PackageManager.MATCH_DISABLED_COMPONENTS)
            .mapNotNullTo(stockHome) { it.activityInfo?.name }
    }

    private fun updateWindowEvents() {
        val info = serviceInfo ?: return
        val before = info.eventTypes
        if (stockHome.isNotEmpty() || powerOnLiveTv.isNotEmpty() || frontAppKeys.isNotEmpty() || frontAppScancodes.isNotEmpty())
            info.eventTypes = info.eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        else info.eventTypes = info.eventTypes and AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED.inv()
        if (before != info.eventTypes) serviceInfo = info
    }

    private fun inFront(keys: Map<Int, String>, front: Map<Int, String>, code: Int): String? {
        val target = keys[code]
        val alt = front[code]
        return if (alt != null && RemoteKeys.inFront(target, frontPackage)) alt else target
    }

    private fun isSettingsKey(ev: KeyEvent): Boolean =
        ev.keyCode == KeyEvent.KEYCODE_SETTINGS || ev.scanCode in settingsScancodes || ev.keyCode in settingsKeycodes

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (powerOnUntil != 0L && event.action == KeyEvent.ACTION_DOWN
            && event.keyCode != KeyEvent.KEYCODE_POWER && event.keyCode != KeyEvent.KEYCODE_WAKEUP
        ) powerOnUntil = 0L
        if (consumeVolumeKeys && VolumeKeys.handle(this, event)) return true
        if (RemoteKeys.handle(this, event, inFront(appScancodes, frontAppScancodes, event.scanCode), holdAppScancodes[event.scanCode])) return true
        if (isSettingsKey(event)) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                val open = if (settingsPanel) Intent(this, QuickSettingsActivity::class.java)
                else SystemSettings.intent(this, Settings.ACTION_SETTINGS)
                try { startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: ActivityNotFoundException) { Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show() }
                catch (_: SecurityException) { Toast.makeText(this, R.string.not_available, Toast.LENGTH_SHORT).show() }
            }
            return true
        }
        if (RemoteKeys.handle(this, event, inFront(appKeys, frontAppKeys, event.keyCode), holdAppKeys[event.keyCode])) return true
        if (event.keyCode == KeyEvent.KEYCODE_HOME && homeLongPressHome) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) openHome()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_HOME && stockHome.isNotEmpty()) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && isShortPress(event.downTime, event.eventTime, ViewConfiguration.getLongPressTimeout().toLong())) {
                handler.removeCallbacks(redirectHome); handler.postDelayed(redirectHome, HOME_KEY_DELAY_MS)
            }
            return false
        }
        if (event.keyCode != KeyEvent.KEYCODE_ALL_APPS) return false
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) openHome()
        return true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (repairRecord && !steppingOut) ServiceRepair.disconnected(this, javaClass)
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if ((frontAppKeys.isNotEmpty() || frontAppScancodes.isNotEmpty()) && event.packageName != null && event.className != null) {
            runCatching {
                val w = ComponentName(event.packageName.toString(), event.className.toString())
                packageManager.getActivityInfo(w, 0); frontPackage = w.packageName
            }
        }
        if (powerOnRedirect(powerOnLiveTv, event.packageName, SystemClock.elapsedRealtime(), powerOnUntil)) { openHome(); return }
        val cls = event.className
        if (cls != null && event.packageName != null && stockHomePackage.contentEquals(event.packageName) && cls.toString() in stockHome) {
            openSelectedHome()
        }
    }

    private fun armPowerOnHome() {
        if (SystemClock.elapsedRealtime() < BOOT_WINDOW_MS) {
            powerOnUntil = BOOT_WINDOW_MS
            if (powerOnAlways) handler.postDelayed(::homeAtPowerOn, POWER_ON_ALWAYS_DELAY_MS)
        }
        if (screenOnReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                powerOnUntil = SystemClock.elapsedRealtime() + SCREEN_ON_WINDOW_MS
                if (powerOnAlways) handler.postDelayed(::homeAtPowerOn, POWER_ON_ALWAYS_DELAY_MS)
            }
        }
        screenOnReceiver = r
        registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_ON))
    }

    private fun homeAtPowerOn() { if (stillArmed(SystemClock.elapsedRealtime(), powerOnUntil)) openHome() }

    private fun probeAtBoot() {
        val boot = Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)
        val prefs = getSharedPreferences(OpenOnStart.BOOT_PREFS, MODE_PRIVATE)
        if (!firstBindAfterBoot(boot, prefs.getInt("probe_boot", -1), SystemClock.elapsedRealtime())) return
        prefs.edit().putInt("probe_boot", boot).apply()
        runCatching { startActivity(Intent(this, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
    }

    private fun openHome() {
        val open = Intent(this, MainActivity::class.java).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try { startActivity(open) } catch (e: Exception) { AuraLog.e("HomeKeyService", "openHome failed", e) }
    }

    private fun openSelectedHome() {
        handler.removeCallbacks(redirectHome)
        if (automaticHomeRedirect && !DefaultHome.holdsRole(this)) return
        openHome()
    }

    override fun onInterrupt() = Unit

    companion object {
        const val SCREEN_ON_WINDOW_MS = 60 * 1000L
        const val POWER_ON_ALWAYS_DELAY_MS = 800L
        const val BOOT_WINDOW_MS = BootHome.WINDOW_MS
        private const val HOME_KEY_DELAY_MS = 250L
        private var running: HomeKeyService? = null

        fun applyStandbyOptIn() {
            val s = running ?: return
            if (GuardKeep.offInStandby(s)) s.armStandbyExit() else s.disarmStandbyExit()
        }
        fun stillArmed(now: Long, armedUntil: Long): Boolean = now < armedUntil
        fun canOpenPowerMenu(): Boolean = running != null
        fun refreshHomeChoice() {
            val s = running ?: return
            if (s.unlockReceiver != null || !s.automaticHomeRedirect) return
            s.updateStockHome(DefaultHome.redirectPackage(s)); s.updateWindowEvents()
        }
        fun redirectsHome(homePackage: String?): Boolean =
            running?.let { it.stockHome.isNotEmpty() && it.stockHomePackage == homePackage } == true
        fun openPowerMenu() { running?.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) }
        fun powerOnRedirect(liveTv: String, pkg: CharSequence?, now: Long, armedUntil: Long): Boolean =
            liveTv.isNotEmpty() && pkg != null && liveTv.contentEquals(pkg) && now < armedUntil
        fun firstBindAfterBoot(boot: Int, lastBoot: Int, uptimeMs: Long): Boolean = BootHome.due(boot, lastBoot, uptimeMs)
        fun isShortPress(downTime: Long, upTime: Long, longPressTimeout: Long): Boolean = upTime - downTime < longPressTimeout
    }
}

/** Maps remote Input keys and custom app keys from any app via AccessibilityService. */
class InputKeyService : AccessibilityService() {
    private var inputKeycodes = IntArray(0)
    private var appKeys: Map<Int, String> = emptyMap()
    private var appScancodes: Map<Int, String> = emptyMap()
    private var holdAppKeys: Map<Int, String> = emptyMap()
    private var holdAppScancodes: Map<Int, String> = emptyMap()
    private var repairRecord = false
    private var consumeVolumeKeys = false
    private var gamepads: GamepadPassthrough? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        val config = Config.cached(this) ?: return
        repairRecord = config.restoreKeyServices
        if (repairRecord) ServiceRepair.connected(this, javaClass)
        inputKeycodes = config.inputKeycodes
        consumeVolumeKeys = config.consumeVolumeKeys
        appKeys = RemoteKeys.parseAppKeys(config.appKeys)
        appScancodes = RemoteKeys.parseAppScancodes(config.appKeys)
        RemoteKeys.applyKeyFilter(this, config.keyFilter)
        holdAppKeys = RemoteKeys.parseHoldAppKeys(config.appKeys)
        holdAppScancodes = RemoteKeys.parseHoldAppScancodes(config.appKeys)
        if (config.gamepadPassthrough && config.keyFilter && gamepads == null) {
            gamepads = GamepadPassthrough(this).also { it.start() }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (consumeVolumeKeys && VolumeKeys.handle(this, event)) return true
        if (RemoteKeys.handle(this, event, appScancodes[event.scanCode], holdAppScancodes[event.scanCode])) return true
        if (RemoteKeys.handle(this, event, appKeys[event.keyCode], holdAppKeys[event.keyCode])) return true
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_TV && code != KeyEvent.KEYCODE_TV_INPUT && code !in inputKeycodes) return false
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            runCatching { startActivity(Intent(ACTION_VIEW_INPUTS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        return true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (repairRecord) ServiceRepair.disconnected(this, javaClass)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        gamepads?.stop()
        if (consumeVolumeKeys) VolumeKeys.stop()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object { private const val ACTION_VIEW_INPUTS = "com.android.tv.action.VIEW_INPUTS" }
}

/** Suspends accessibility key filtering while a physical gamepad is connected. */
class GamepadPassthrough(private val service: AccessibilityService) : InputManager.InputDeviceListener {
    private val input = service.getSystemService(Context.INPUT_SERVICE) as InputManager

    fun start() { input.registerInputDeviceListener(this, null); update() }
    fun stop() = input.unregisterInputDeviceListener(this)

    private fun update() {
        val info = service.serviceInfo ?: return
        val filter = input.inputDeviceIds.none { id ->
            val d = input.getInputDevice(id)
            d != null && !d.isVirtual && isGamepad(d.sources)
        }
        val filtering = (info.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
        if (filter != filtering) {
            info.flags = info.flags xor AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            service.serviceInfo = info
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) = update()
    override fun onInputDeviceRemoved(deviceId: Int) = update()
    override fun onInputDeviceChanged(deviceId: Int) = update()

    companion object {
        fun isGamepad(sources: Int): Boolean =
            (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD &&
                (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }
}

/** Handles consume_volume_keys by swallowing Volume Up/Down and synthesizing hold auto-repeat. */
object VolumeKeys {
    const val REPEAT_DELAY_MS = 500L
    const val REPEAT_INTERVAL_MS = 60L
    private var handler: Handler? = null
    private var step: Runnable? = null

    fun direction(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
        KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
        else -> 0
    }

    fun changesPress(action: Int, repeatCount: Int): Boolean = action != KeyEvent.ACTION_DOWN || repeatCount == 0

    fun handle(context: Context, event: KeyEvent): Boolean {
        val dir = direction(event.keyCode)
        if (dir == 0) return false
        if (!changesPress(event.action, event.repeatCount)) return true
        stop()
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val audio = context.getSystemService(AudioManager::class.java) ?: return true
        val h = handler ?: Handler(Looper.getMainLooper()).also { handler = it }
        val r = object : Runnable {
            override fun run() { audio.adjustVolume(dir, AudioManager.FLAG_SHOW_UI); h.postDelayed(this, REPEAT_INTERVAL_MS) }
        }
        step = r; h.postDelayed(r, REPEAT_DELAY_MS)
        return true
    }

    fun stop() { step?.let { handler?.removeCallbacks(it) }; step = null }
}

/** Keeps HomeKeyService enabled across OEM kills using Direct-Boot-safe Device Protected Storage. */
object GuardKeep {
    const val ACTION = "com.gathin.tvhome.GUARD"
    private const val PREFS = "guard"
    private const val KEY_OFF = "off_in_standby"
    private var screenOn: BroadcastReceiver? = null
    @Volatile private var migrated = false

    private fun guardPrefs(context: Context): android.content.SharedPreferences {
        val deCtx = context.createDeviceProtectedStorageContext()
        if (!migrated && context.getSystemService(UserManager::class.java)?.isUserUnlocked == true) {
            migrated = true
            runCatching { deCtx.moveSharedPreferencesFrom(context, PREFS) }
        }
        return deCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun offInStandby(context: Context): Boolean = guardPrefs(context).getBoolean(KEY_OFF, false)

    fun setOffInStandby(context: Context, off: Boolean) {
        guardPrefs(context).edit().putBoolean(KEY_OFF, off).apply()
    }

    fun ensureHomeKey(context: Context) {
        HomeKeyService.applyStandbyOptIn()
        if (!offInStandby(context)) return
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        if (context.getSystemService(PowerManager::class.java)?.isInteractive == false) {
            watchScreenOn(context.applicationContext); return
        }
        runCatching {
            val mine = ComponentName(context, HomeKeyService::class.java)
            val list = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            val entries = ArrayList<String>()
            var found = false
            if (list != null && list != "null") {
                for (entry in list.split(":")) {
                    if (entry.isEmpty()) continue
                    if (mine == ComponentName.unflattenFromString(entry)) found = true
                    entries.add(entry)
                }
            }
            if (!found) {
                entries.add(mine.flattenToShortString())
                Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, entries.joinToString(":"))
            }
            Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }
    }

    fun stepOut(service: AccessibilityService) {
        watchScreenOn(service.applicationContext); service.disableSelf()
    }

    private fun watchScreenOn(app: Context) {
        if (screenOn != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (screenOn !== this) return
                screenOn = null; runCatching { app.unregisterReceiver(this) }; ensureHomeKey(app)
            }
        }
        screenOn = r; app.registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_ON))
    }
}

/** Restores recorded accessibility key helpers via bounded IO pool without blanking active services. */
object ServiceRepair {
    private const val PREFS = "accessibility_helpers"
    private val repairing = AtomicBoolean(false)

    fun connected(context: Context, service: Class<*>) {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        prefs(context).edit().putBoolean(service.name, true).apply()
    }

    fun disconnected(context: Context, service: Class<*>) {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        prefs(context).edit().remove(service.name).apply()
    }

    fun restore(context: Context) {
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        if (!repairing.compareAndSet(false, true)) return
        val app = context.applicationContext
        AppExecutors.io().execute {
            try {
                runCatching {
                    val cr = app.contentResolver
                    val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    val enabled = list?.split(":")?.mapNotNull(ComponentName::unflattenFromString).orEmpty()
                    val recorded = prefs(app).all.keys.map { ComponentName(app.packageName, it) }
                    if (recorded.isEmpty()) return@runCatching
                    val missing = recorded.any { it !in enabled }
                    val a11yOff = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1
                    if (!missing && !a11yOff) return@runCatching
                    val merged = (enabled.filter { it !in recorded } + recorded).joinToString(":") { it.flattenToShortString() }
                    if (missing) replaceList(cr, list, merged)
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                }
            } finally {
                repairing.set(false)
            }
        }
    }

    private fun replaceList(cr: ContentResolver, expected: String?, updated: String): Boolean {
        val now = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return now == expected.orEmpty() && Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** NotificationListenerService whose rebind revives HomeKeyService after OEM force-stops. */
class GuardRevival : NotificationListenerService() {
    private var unlocked: BroadcastReceiver? = null

    override fun onListenerConnected() {
        val users = getSystemService(UserManager::class.java)
        if (users != null && !users.isUserUnlocked) {
            if (unlocked != null) return
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { stopWaiting(); GuardKeep.ensureHomeKey(this@GuardRevival) }
            }
            unlocked = r
            registerReceiver(r, IntentFilter(Intent.ACTION_USER_UNLOCKED))
            if (users.isUserUnlocked) { stopWaiting(); GuardKeep.ensureHomeKey(this) }
            return
        }
        GuardKeep.ensureHomeKey(this)
    }

    private fun stopWaiting() { unlocked?.let { runCatching { unregisterReceiver(it) }; unlocked = null } }
    override fun onDestroy() { stopWaiting(); super.onDestroy() }
}

/** Broadcast receiver to configure guard_off_in_standby over ADB. */
class GuardConfig : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.hasExtra("guard_off_in_standby")) {
            GuardKeep.setOffInStandby(context, intent.getBooleanExtra("guard_off_in_standby", false))
            GuardKeep.ensureHomeKey(context)
        }
        resultData = "guard_off_in_standby=${GuardKeep.offInStandby(context)}"
    }
}

/** Coordinates accessibility bind and boot broadcasts without reopening an already visited Home. */
object BootHome {
    const val WINDOW_MS = 3 * 60 * 1000L
    private const val SHOWN_BOOT = "home_shown_boot"
    private var recorded = false

    fun due(boot: Int, shownBoot: Int, uptimeMs: Long): Boolean =
        boot >= 0 && boot != shownBoot && uptimeMs in 0 until WINDOW_MS

    fun startSelected(context: Context, quickBoot: Boolean): Boolean {
        val uptime = SystemClock.elapsedRealtime()
        if (!quickBoot && uptime >= WINDOW_MS) return false
        if (context.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return false
        if (!DefaultHome.holdsRole(context) && context.packageName != DefaultHome.resolvedPackage(context)) return false
        if (!quickBoot) {
            val boot = OpenOnStart.boot(context)
            if (boot < 0) return false
            val prefs = context.getSharedPreferences(OpenOnStart.BOOT_PREFS, Context.MODE_PRIVATE)
            if (!due(boot, prefs.getInt(SHOWN_BOOT, -1), uptime)) return true
        }
        return try {
            context.startActivity(
                Intent(context, MainActivity::class.java).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
            Log.i("AuraBoot", "Home requested by ${context.javaClass.simpleName} at ${uptime}ms")
            true
        } catch (e: RuntimeException) {
            Log.w("AuraBoot", "Could not open selected Home", e); false
        }
    }

    fun onHomeCreated(context: Context) {
        if (recorded || SystemClock.elapsedRealtime() >= WINDOW_MS) return
        val boot = OpenOnStart.boot(context)
        if (boot < 0) return
        val prefs = context.getSharedPreferences(OpenOnStart.BOOT_PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(SHOWN_BOOT, -1) != boot) prefs.edit().putInt(SHOWN_BOOT, boot).apply()
        recorded = true
        Log.i("AuraBoot", "Home created at ${SystemClock.elapsedRealtime()}ms")
    }
}

/** Requests Home after boot / quickboot when this launcher is already selected as Home. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == "android.intent.action.QUICKBOOT_POWERON") {
            BootHome.startSelected(context, action == "android.intent.action.QUICKBOOT_POWERON")
        }
    }
}

/** Tracks the app Home opens once after each boot when open_on_start_choice is enabled. */
object OpenOnStart {
    const val KEY = "open_on_start"
    const val BOOT_PREFS = "boot"
    const val BOOT_KEY = "live_tv_boot"

    fun due(boot: Int, handledBoot: Int, pkg: String?, self: String): Boolean =
        boot >= 0 && boot != handledBoot && !pkg.isNullOrEmpty() && pkg != self

    fun boot(ctx: Context): Int = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun skipThisBoot(ctx: Context) {
        ctx.getSharedPreferences(BOOT_PREFS, Context.MODE_PRIVATE).edit().putInt(BOOT_KEY, boot(ctx)).apply()
    }

    fun intent(pm: PackageManager, pkg: String): Intent? =
        pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
}
