package com.gathin.tvhome.platform

import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.MainActivity
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LightingColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.Toast
import com.gathin.tvhome.core.AppExecutors
import java.util.Locale

import com.gathin.tvhome.Config
import com.gathin.tvhome.InputsRequestActivity
import com.gathin.tvhome.R
import com.gathin.tvhome.SystemSettings


/** Vendor source numbers for passthrough inputs, such as Xiaomi's EXTSRC_PLAY route. */
object InputSources {
    fun mapped(mappings: List<String>?, inputId: String?): Int? {
        if (inputId == null || mappings == null) return null
        val input = inputId.substring(inputId.lastIndexOf('/') + 1)
        for (mapping in mappings) {
            val eq = mapping.indexOf('=')
            if (eq <= 0 || mapping.substring(0, eq).trim() != input) continue
            val value = mapping.substring(eq + 1).trim()
            return if (value == "-") -1 else value.toIntOrNull()
        }
        return null
    }
}

/** Strips Philips "Name&TYPE" suffixes into clean emoji-prefixed labels and drops literal "null". */
object InputNames {
    private val TYPE_SUFFIX = Regex("[A-Z][A-Z0-9_]{2,}")

    fun tidy(raw: CharSequence?): String? {
        val s = raw?.toString()?.trim() ?: return null
        if (s.isEmpty() || s == "null") return null
        val amp = s.lastIndexOf('&')
        if (amp < 0 || !TYPE_SUFFIX.matches(s.substring(amp + 1))) return s
        val name = s.substring(0, amp).trim()
        val t = s.substring(amp + 1).uppercase(Locale.ROOT)
        val icon = when {
            "GAME" in t -> "🎮"
            "COMPUTER" in t || t == "PC" -> "💻"
            "BLU" in t || "DVD" in t || "DISC" in t -> "📀"
            "BOX" in t || "STB" in t || "SAT" in t || "CABLE" in t -> "📡"
            "AUDIO" in t || "SOUND" in t || "AMP" in t -> "🔊"
            "CAM" in t -> "📷"
            else -> null
        }
        return when {
            name.isEmpty() -> icon
            icon == null -> name
            else -> "$icon $name"
        }
    }
}

/** Inputs on Coocaa OS (Skyworth) TVs, which register nothing with TvInputManager. */
object CoocaaSources {
    private val LIST = Uri.parse("content://com.skyworth.tv.provider/system/source_list")
    private val METHOD = Uri.parse("content://com.skyworth.tv.sdk.provider/method")
    private val COLUMNS = arrayOf("sourceName", "sourceIndex", "displayName")

    data class Source(val name: String, val index: Int, val label: String)

    fun list(ctx: Context): List<Source> {
        val out = ArrayList<Source>()
        try {
            ctx.contentResolver.query(LIST, COLUMNS, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val label = c.getString(2)?.takeIf { it.isNotEmpty() } ?: name
                    out.add(Source(name, c.getInt(1), label))
                }
            }
        } catch (_: RuntimeException) { return emptyList() }
        out.sortWith(compareBy<Source> { when (it.name) { "HDMI" -> 0; "AV" -> 1; "VOD" -> 3; else -> 2 } }.thenBy { it.index })
        return out
    }

    fun open(ctx: Context, source: Source): Boolean = try {
        val extras = Bundle().apply { putString("name", source.name); putInt("index", source.index) }
        ctx.contentResolver.call(METHOD, "METHOD_GOTO_SOURCE", null, extras)?.getBoolean("ret") == true
    } catch (_: RuntimeException) { false }
}

/** Owns TV input enumeration (HDMI, CEC, AV, Tuner, Coocaa, OEM source panels) and the Inputs menu. */
internal class InputSourceController(
    private val activity: Activity,
    private val host: Host,
    cfg: Config,
    private val density: Float
) {
    interface Host {
        fun root(): ViewGroup
        fun anchor(underGear: Boolean): View
        fun glassPopup(panel: View, width: Int): PopupWindow
        fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int)
        fun addSeparator(rows: LinearLayout)
        fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable)
        fun open(intent: Intent)
        fun setInputsPillVisible(visible: Boolean)
    }

    private val liveTvPkg = cfg.liveTvPackage
    private val liveTvAction = cfg.liveTvAction
    private val liveTvInputId = cfg.liveTvInputId
    private val inputAction = cfg.inputAction
    private val inputSources = cfg.inputSources
    private val inputUriScheme = cfg.inputUriScheme
    private val sourcePanelService = cfg.sourcePanelService
    private val sourcePanelAction = cfg.sourcePanelAction
    private val sourcePanelExtra = cfg.sourcePanelExtra
    private val coocaaSources = cfg.coocaaSources
    private val topMenu = cfg.topMenu
    private val showInputsMenuRow = cfg.showInputsPill
    private val showInputsPill = cfg.showInputsPill && !cfg.topMenu
    private val probeLane = LatestTaskExecutor.on(AppExecutors.io())

    fun showInputsMenuRow(): Boolean = showInputsMenuRow
    fun close() = probeLane.shutdownNow()

    fun applyViewInputsHandler(on: Boolean) {
        val app = activity.applicationContext
        AppExecutors.io().execute {
            val handler = ComponentName(app, InputsRequestActivity::class.java)
            val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            if (app.packageManager.getComponentEnabledSetting(handler) != want) {
                app.packageManager.setComponentEnabledSetting(handler, want, PackageManager.DONT_KILL_APP)
            }
        }
    }

    fun openInputsIfAsked(intent: Intent?, clearIntent: Runnable): Boolean {
        if (intent == null || MainActivity.ACTION_VIEW_INPUTS != intent.action) return false
        clearIntent.run()
        val anchor = host.anchor(topMenu)
        val openNow = { anchor.post { if (!activity.isFinishing && anchor.visibility == View.VISIBLE) { anchor.requestFocus(); showInputs() } } }
        if (anchor.isLaidOut) { openNow(); return true }
        anchor.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() { anchor.viewTreeObserver.removeOnGlobalLayoutListener(this); openNow() }
        })
        return true
    }

    fun updateInputsButton() {
        if (!showInputsPill) { host.setInputsPillVisible(false); return }
        val app = activity.applicationContext
        probeLane.executeLatest {
            var any = liveTvIntent() != null || sourcePanelService.isNotEmpty() || (coocaaSources && CoocaaSources.list(app).isNotEmpty())
            if (!any) {
                val tim = app.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
                any = tim?.tvInputList?.any { it.isPassthroughInput && !it.isHidden(app) } == true
            }
            AppExecutors.main().post { if (!activity.isFinishing && !activity.isDestroyed) host.setInputsPillVisible(any) }
        }
    }

    fun liveTvIntent(): Intent? {
        if (liveTvPkg.isEmpty()) return null
        val pm = activity.packageManager
        pm.getLeanbackLaunchIntentForPackage(liveTvPkg)?.let { return it }
        if (liveTvAction.isEmpty()) return null
        return Intent(liveTvAction).setPackage(liveTvPkg).takeIf { pm.resolveActivity(it, 0) != null }
    }

    fun openSourcePanel() {
        val i = Intent(sourcePanelAction).apply {
            ComponentName.unflattenFromString(sourcePanelService)?.let(::setComponent)
            val eq = sourcePanelExtra.indexOf('=')
            if (eq > 0) sourcePanelExtra.substring(eq + 1).trim().toIntOrNull()?.let {
                putExtra(sourcePanelExtra.substring(0, eq).trim(), it)
            }
        }
        try {
            if (activity.packageManager.resolveActivity(i, 0) != null) {
                activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return
            }
            activity.startService(i)
        } catch (_: Exception) {
            Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
        }
    }

    fun openInput(inputId: String) {
        val tim = activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager
        val sourceId = runCatching { tim?.getTvInputInfo(inputId)?.parentId }.getOrNull() ?: inputId
        val source = InputSources.mapped(inputSources, sourceId)
        if (source != null && source >= 0 && inputAction.isNotEmpty()) {
            if (tryStart(Intent(inputAction).putExtra("input", source).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) return
        }
        val uri = TvContract.buildChannelUriForPassthroughInput(inputId)
        val view = (if (inputUriScheme.isEmpty()) Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.cursor.item/channel")
        else Intent(Intent.ACTION_VIEW, uri.buildUpon().scheme(inputUriScheme).build())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (liveTvPkg.isNotEmpty() && tryStart(Intent(view).setPackage(liveTvPkg))) return
        if (tryStart(view)) return
        if (inputAction.isEmpty()) Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
        else host.open(Intent(inputAction).setDataAndType(uri, "vnd.android.cursor.item/channel"))
    }

    private fun tryStart(intent: Intent): Boolean = try {
        activity.startActivity(intent); true
    } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    fun showInputs() {
        val coocaa = if (coocaaSources) CoocaaSources.list(activity) else emptyList()
        if (coocaa.isEmpty() && sourcePanelService.isNotEmpty() && liveTvIntent() == null) { openSourcePanel(); return }
        val anchor = host.anchor(topMenu)
        val panel = activity.layoutInflater.inflate(R.layout.popup_inputs, host.root(), false)
        val rows = panel.findViewById<LinearLayout>(R.id.rows)
        val width = maxOf(anchor.width, (150 * density).toInt())
        val popup = host.glassPopup(panel, width)
        val tunerId = populateTvInputs(rows, popup)

        if (rows.childCount == 0) {
            for (s in coocaa) {
                val icon = when (s.name) { "HDMI" -> R.drawable.ic_input; "VOD" -> R.drawable.ic_livetv; else -> R.drawable.ic_av }
                host.addInputRow(rows, popup, icon, s.label, -1) {
                    if (!CoocaaSources.open(activity, s)) Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (rows.childCount == 0 && sourcePanelService.isNotEmpty()) {
            host.addInputRow(rows, popup, R.drawable.ic_input, activity.getString(R.string.inputs), -1, ::openSourcePanel)
        }
        resolveLiveTvRowIntent(tunerId)?.let { live ->
            if (rows.childCount > 0) host.addSeparator(rows)
            host.addInputRow(rows, popup, R.drawable.ic_livetv, activity.getString(R.string.live_tv), -1) { host.open(live) }
        }
        if (rows.childCount == 0) { Toast.makeText(activity, R.string.no_inputs, Toast.LENGTH_SHORT).show(); return }
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf(width, minOf(panel.measuredWidth, (360 * density).toInt()))
        val align = if (activity.resources.getBoolean(R.bool.rtl_menu_bar) != topMenu) Gravity.END else Gravity.START
        host.dropIn(popup, panel, anchor, align)
        rows.getChildAt(0).requestFocus()
    }

    private fun populateTvInputs(rows: LinearLayout, popup: PopupWindow): String? {
        val tim = activity.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return null
        val inputs = ArrayList(tim.tvInputList).apply {
            sortWith { a, b ->
                val ha = a.type == TvInputInfo.TYPE_HDMI; val hb = b.type == TvInputInfo.TYPE_HDMI
                if (ha != hb) if (ha) -1 else 1
                else a.loadLabel(activity).toString().compareTo(b.loadLabel(activity).toString(), ignoreCase = true)
            }
        }
        val inputIds = inputs.mapTo(HashSet()) { it.id }
        val cecDevices = HashMap<String, MutableList<TvInputInfo>>()
        var hdmiPorts = 0; var hdmiConnected = 0
        for (info in inputs) {
            val parent = info.parentId
            if (parent != null && parent in inputIds) {
                if (info.isPassthroughInput && !info.isHidden(activity)) cecDevices.getOrPut(parent) { ArrayList() }.add(info)
                continue
            }
            if (info.isPassthroughInput && info.type == TvInputInfo.TYPE_HDMI) {
                hdmiPorts++
                if (tim.getInputState(info.id) == TvInputManager.INPUT_STATE_CONNECTED) hdmiConnected++
            }
        }
        val hdmiStateBogus = hdmiPorts > 1 && hdmiConnected == hdmiPorts
        var sawNonHdmi = false
        var tunerId: String? = null; var tunerIsHw = false; var tunerIsAnalog = false

        for (info in inputs) {
            if (info.type == TvInputInfo.TYPE_TUNER
                && (info.serviceInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                && (liveTvInputId.isEmpty() || liveTvInputId == info.id)
            ) {
                val hw = info.id.matches(HW_TUNER); val analog = "analog" in info.id.lowercase(Locale.ROOT)
                val better = tunerId == null || (hw && !tunerIsHw) || (hw == tunerIsHw && tunerIsAnalog && !analog)
                    || (hw == tunerIsHw && analog == tunerIsAnalog && info.id < tunerId)
                if (better) { tunerId = info.id; tunerIsHw = hw; tunerIsAnalog = analog }
            }
            if (!info.isPassthroughInput || info.isHidden(activity)) continue
            if (InputSources.mapped(inputSources, info.id) == -1) continue
            if (info.parentId != null && info.parentId in inputIds) continue

            var label = info.loadLabel(activity)?.toString() ?: info.id
            val hdmi = info.type == TvInputInfo.TYPE_HDMI
            if (hdmi && "HDMI" !in label.uppercase(Locale.ROOT)) label = "HDMI $label"
            val custom = InputNames.tidy(info.loadCustomLabel(activity))
            val named = !custom.isNullOrEmpty() && custom != label
            if (!hdmi && rows.childCount > 0 && !sawNonHdmi) host.addSeparator(rows)
            if (!hdmi) sawNonHdmi = true

            val devices = cecDevices[info.id]
            if (devices != null) {
                for (dev in devices) {
                    val name = InputNames.tidy(dev.loadCustomLabel(activity))?.takeIf { it.isNotEmpty() }
                        ?: (if (named) custom else dev.loadLabel(activity))
                    val devLabel = if (name.isNullOrEmpty()) label else "$name · $label"
                    val state = if (hdmiStateBogus) -1 else tim.getInputState(dev.id)
                    host.addInputRow(rows, popup, R.drawable.ic_input, devLabel, state) { openInput(dev.id) }
                }
                continue
            }
            if (named) label = "$custom · $label"
            val state = if (!hdmi || hdmiStateBogus) -1 else tim.getInputState(info.id)
            host.addInputRow(rows, popup, if (hdmi) R.drawable.ic_input else R.drawable.ic_av, label, state) { openInput(info.id) }
        }
        return tunerId
    }

    private fun resolveLiveTvRowIntent(tunerId: String?): Intent? {
        val liveTv = liveTvIntent() ?: return null
        if (tunerId == null) return liveTv
        val configured = liveTvInputId.isNotEmpty()
        val tuned = Intent(Intent.ACTION_VIEW)
            .setDataAndType(
                if (configured) TvContract.buildChannelsUriForInput(tunerId) else TvContract.buildChannelUriForPassthroughInput(tunerId),
                if (configured) TvContract.Channels.CONTENT_TYPE else TvContract.Channels.CONTENT_ITEM_TYPE
            ).setPackage(liveTvPkg)
        return if (tuned.resolveActivity(activity.packageManager) != null) tuned else liveTv
    }

    companion object { private val HW_TUNER = Regex(".*/HW\\d+$") }
}
