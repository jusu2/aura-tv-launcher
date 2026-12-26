package com.gathin.tvhome.settings

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.gathin.tvhome.Config
import com.gathin.tvhome.LatestTaskExecutor
import com.gathin.tvhome.OpenOnStart
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import com.gathin.tvhome.wallpaper.UniversalWallpaperEngine
import java.util.Locale
import kotlin.math.abs

/** Shared host contract passed to lazy settings drawer subpage controllers. */
internal interface SettingsPageHost {
    val activity: Activity
    val choices: SharedPreferences
    val initialConfig: Config
    val ioLane: LatestTaskExecutor
    val animations: Boolean
    val reducedMotion: Boolean
    val rtlMenuBar: Boolean

    fun navigateBack(): Boolean
    fun setFooterHint(resId: Int)
    fun notifyChanged(livePreview: Boolean)
    fun refreshAll(animateControls: Boolean)
    fun showSingleChoice(titleRes: Int, labels: Array<String>, checked: Int, onPick: (Int) -> Unit)
    fun openIntent(intent: Intent)
    fun toast(resId: Int, long: Boolean = false)
    fun toast(msg: String, long: Boolean = false)
}

/**
 * Owns the Appearance and Motion drawer subpages, inline D-pad steppers, preset slider dialogs,
 * and shared preference state for layout/visual/motion choices.
 */
internal class AppearanceMotionPages(
    private val host: SettingsPageHost,
    private val onMotionFlagsChanged: (animations: Boolean, reducedMotion: Boolean) -> Unit
) {
    var columns: Int = 0
        private set
    var rowsBelowDock: Int = 0
        private set
    var dockOpacity: Int = 0
        private set
    var animations: Boolean = false
        private set
    var advancedEffects: Boolean = false
        private set
    var cardCornerRadius: Int = 0
        private set
    var cardSpacing: Int = 0
        private set
    var cardFocusScale: Float = 1f
        private set
    var iconStyle: Int = Config.DEFAULT_ICON_STYLE
        private set

    private var appearanceBound = false
    private val columnChoices = arrayOfNulls<TextView>(4)
    private val rowChoices = arrayOfNulls<TextView>(4)
    private val iconStyleChoices = arrayOfNulls<TextView>(4)
    private lateinit var dockTransparencyValue: TextView
    private lateinit var dockTransparencyTrack: InlineStepperTrackView
    private lateinit var cardCornerRadiusValue: TextView
    private lateinit var cardCornerRadiusTrack: InlineStepperTrackView
    private lateinit var cardSpacingValue: TextView
    private lateinit var cardSpacingTrack: InlineStepperTrackView

    private var motionBound = false
    private lateinit var animationsSwitch: GlassSwitchView
    private lateinit var advancedSwitch: GlassSwitchView
    private lateinit var advancedChoice: View
    private lateinit var cardFocusScaleValue: TextView
    private lateinit var cardFocusScaleTrack: InlineStepperTrackView

    fun applyConfig(c: Config) {
        columns = c.columns
        rowsBelowDock = c.rowsBelowDock
        dockOpacity = c.dockOpacity
        animations = c.animations
        advancedEffects = c.animations && c.advancedEffects
        cardCornerRadius = c.cardCornerRadius
        cardSpacing = c.cardSpacing
        cardFocusScale = c.cardFocusScale
        iconStyle = c.iconStyle
    }

    fun appearanceSummary(): String {
        val transparency = 100 - dockOpacity
        val radiusDp = Config.cardCornerRadiusDp(cardCornerRadius)
        return host.activity.getString(R.string.drawer_cat_appearance_summary, columns, transparency, radiusDp)
    }

    fun motionSummary(): String {
        val onOff = host.activity.getString(if (animations) R.string.on else R.string.off)
        return host.activity.getString(R.string.drawer_cat_motion_summary, onOff, cardFocusScale)
    }

    fun bindAppearance(page: View): View {
        appearanceBound = true
        page.findViewById<View>(R.id.backAppearance).setOnClickListener { host.navigateBack() }

        bindChoiceButtons(page, intArrayOf(R.id.columns4, R.id.columns5, R.id.columns6, R.id.columns7),
            columnChoices, 4, Config.KEY_COLUMNS, { columns }) { columns = it }
        bindChoiceButtons(page, intArrayOf(R.id.rows0, R.id.rows1, R.id.rows2, R.id.rows3),
            rowChoices, 0, Config.ROWS_BELOW_DOCK_KEY, { rowsBelowDock }) { rowsBelowDock = it }

        intArrayOf(R.id.iconStyleGlass, R.id.iconStylePlate, R.id.iconStyleBanner, R.id.iconStyleMinimal).forEachIndexed { i, id ->
            val styleVal = ICON_STYLE_VALUES[i]
            iconStyleChoices[i] = page.findViewById<TextView>(id).apply {
                setOnClickListener {
                    if (iconStyle != styleVal) {
                        iconStyle = styleVal
                        host.choices.edit().putInt(Config.KEY_ICON_STYLE, styleVal).apply()
                        host.notifyChanged(true); host.refreshAll(true)
                    }
                }
            }
        }
        if (host.activity.resources.getBoolean(R.bool.rtl_app_grid)) {
            reverseRow(columnChoices); reverseRow(rowChoices); reverseRow(iconStyleChoices)
        }

        dockTransparencyValue = page.findViewById(R.id.dockTransparencyValue)
        dockTransparencyTrack = page.findViewById(R.id.dockTransparencyTrack)
        val dockRow = page.findViewById<View>(R.id.dockTransparencyChoice)
        val applyDockTransparency = { t: Int ->
            val opacity = 100 - t
            if (dockOpacity != opacity) {
                dockOpacity = opacity
                host.choices.edit().putInt(Config.DOCK_OPACITY_KEY, opacity).apply()
                host.notifyChanged(true); host.refreshAll(true)
            }
        }
        bindInlineStepper(dockRow, dockTransparencyTrack, { 100 - dockOpacity }, 5, 0, 100, applyDockTransparency) {
            SliderDialogHelper.show(
                host.activity, host.activity.getString(R.string.dock_transparency_title), 100 - dockOpacity, 1,
                { p -> host.activity.getString(R.string.dock_transparency_value, p) },
                intArrayOf(0, 25, 50, 75, 100), arrayOf("0%", "25%", "50%", "75%", "100%"), applyDockTransparency
            )
        }

        cardCornerRadiusValue = page.findViewById(R.id.cardCornerRadiusValue)
        cardCornerRadiusTrack = page.findViewById(R.id.cardCornerRadiusTrack)
        bindInlineStepper(page.findViewById(R.id.cardCornerRadiusChoice), cardCornerRadiusTrack,
            { cardCornerRadius }, 5, 0, 100, { v ->
                if (cardCornerRadius != v) {
                    cardCornerRadius = v
                    host.choices.edit().putInt(Config.KEY_CARD_RADIUS, v).apply()
                    host.notifyChanged(true); host.refreshAll(true)
                }
            }, ::showCardCornerRadiusPicker)

        cardSpacingValue = page.findViewById(R.id.cardSpacingValue)
        cardSpacingTrack = page.findViewById(R.id.cardSpacingTrack)
        bindInlineStepper(page.findViewById(R.id.cardSpacingChoice), cardSpacingTrack,
            { cardSpacing }, 5, 0, 100, { v ->
                if (cardSpacing != v) {
                    cardSpacing = v
                    host.choices.edit().putInt(Config.KEY_CARD_SPACING, v).apply()
                    host.notifyChanged(false); host.refreshAll(true)
                }
            }, ::showCardSpacingPicker)

        refreshAppearance(false)
        return iconStyleChoices[0] ?: dockRow
    }

    fun bindMotion(page: View): View {
        motionBound = true
        page.findViewById<View>(R.id.backMotion).setOnClickListener { host.navigateBack() }

        animationsSwitch = page.findViewById(R.id.animationsSwitch)
        advancedSwitch = page.findViewById(R.id.advancedSwitch)
        advancedChoice = page.findViewById(R.id.advancedChoice)

        val animationsChoice = page.findViewById<View>(R.id.animationsChoice)
        animationsChoice.setOnClickListener {
            animations = !animations
            if (!animations) advancedEffects = false
            host.choices.edit().putBoolean(Config.KEY_ANIMATIONS, animations).putBoolean(Config.KEY_ADVANCED_EFFECTS, advancedEffects).apply()
            onMotionFlagsChanged(animations, host.reducedMotion)
            host.notifyChanged(false); host.refreshAll(true)
        }

        advancedChoice.setOnClickListener {
            if (advancedEffects) setAdvanced(false)
            else GlassDialogBuilder(host.activity)
                .setTitle(R.string.advanced_effects)
                .setMessage(R.string.advanced_effects_warning)
                .setPositiveButton(R.string.enable) { _, _ -> setAdvanced(true) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        cardFocusScaleValue = page.findViewById(R.id.cardFocusScaleValue)
        cardFocusScaleTrack = page.findViewById(R.id.cardFocusScaleTrack)
        bindInlineStepper(page.findViewById(R.id.cardFocusScaleChoice), cardFocusScaleTrack,
            ::focusScaleProgress, 4, 0, 100, { progress ->
                val nextScale = 1.0f + (progress / 100f) * 0.25f
                if (abs(cardFocusScale - nextScale) >= 0.001f) {
                    cardFocusScale = nextScale
                    host.choices.edit().putFloat(Config.KEY_CARD_FOCUS_SCALE, cardFocusScale).apply()
                    host.notifyChanged(false); host.refreshAll(true)
                }
            }, ::showCardFocusScalePicker)

        refreshMotion(false)
        return animationsChoice
    }

    fun refresh(anim: Boolean) {
        if (appearanceBound) refreshAppearance(anim)
        if (motionBound) refreshMotion(anim)
    }

    private fun refreshAppearance(anim: Boolean) {
        columnChoices.forEachIndexed { i, v -> v?.isSelected = columns == i + 4 }
        rowChoices.forEachIndexed { i, v -> v?.isSelected = rowsBelowDock == i }
        iconStyleChoices.forEachIndexed { i, v -> v?.isSelected = iconStyle == ICON_STYLE_VALUES[i] }

        val transparency = 100 - dockOpacity
        dockTransparencyValue.text = host.activity.getString(R.string.drawer_percent_fmt, transparency)
        dockTransparencyTrack.setProgressFraction(transparency / 100f, anim)

        cardCornerRadiusValue.text = host.activity.getString(R.string.drawer_dp_fmt, Config.cardCornerRadiusDp(cardCornerRadius))
        cardCornerRadiusTrack.setProgressFraction(cardCornerRadius / 100f, anim)

        cardSpacingValue.text = host.activity.getString(R.string.drawer_dp_fmt, Math.round(cardSpacing * 0.4f))
        cardSpacingTrack.setProgressFraction(cardSpacing / 100f, anim)
    }

    private fun refreshMotion(anim: Boolean) {
        animationsSwitch.setChecked(animations, anim)
        advancedSwitch.setChecked(advancedEffects, anim)
        advancedSwitch.isEnabled = animations
        advancedChoice.isEnabled = animations
        advancedChoice.alpha = if (animations) 1f else 0.48f

        cardFocusScaleValue.text = String.format(Locale.US, "%.2fx", cardFocusScale)
        cardFocusScaleTrack.setProgressFraction(focusScaleProgress() / 100f, anim)
    }

    private fun bindChoiceButtons(
        page: View, ids: IntArray, target: Array<TextView?>, base: Int,
        prefKey: String, getter: () -> Int, setter: (Int) -> Unit
    ) {
        ids.forEachIndexed { i, id ->
            val value = i + base
            target[i] = page.findViewById<TextView>(id).apply {
                setOnClickListener {
                    if (getter() == value) return@setOnClickListener
                    setter(value)
                    host.choices.edit().putInt(prefKey, value).apply()
                    host.notifyChanged(false); host.refreshAll(true)
                }
            }
        }
    }

    private fun bindInlineStepper(
        row: View, track: InlineStepperTrackView, getter: () -> Int,
        step: Int, min: Int, max: Int, setter: (Int) -> Unit, openPresetDialog: () -> Unit
    ) {
        row.setOnClickListener { openPresetDialog() }
        row.setOnFocusChangeListener { _, hasFocus ->
            track.setActiveFocus(hasFocus)
            host.setFooterHint(if (hasFocus) R.string.drawer_stepper_hint else R.string.drawer_footer_hint)
        }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
            val increase = if (host.rtlMenuBar) keyCode == KeyEvent.KEYCODE_DPAD_LEFT else keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            val current = getter()
            val next = InlineStepperTrackView.stepValue(current, if (increase) step else -step, min, max)
            if (next != current) {
                MotionFeedback.play(row, if (increase) SoundEffectConstants.NAVIGATION_RIGHT else SoundEffectConstants.NAVIGATION_LEFT)
                setter(next)
            } else if (animations && !host.reducedMotion) {
                Motion.edgeBump(row, if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1, 0, host.reducedMotion)
            }
            true
        }
    }

    private fun setAdvanced(enabled: Boolean) {
        advancedEffects = enabled
        host.choices.edit().putBoolean(Config.KEY_ADVANCED_EFFECTS, enabled).apply()
        host.notifyChanged(false); host.refreshAll(true)
    }

    private fun focusScaleProgress(): Int = Math.round((cardFocusScale - 1.0f) / 0.25f * 100f).coerceIn(0, 100)

    private fun reverseRow(views: Array<TextView?>) {
        val row = views[0]?.parent as? ViewGroup ?: return
        row.removeAllViews()
        for (i in views.indices.reversed()) views[i]?.let(row::addView)
    }

    private fun showCardCornerRadiusPicker() = SliderDialogHelper.showDpOrScale(
        host.activity, host.activity.getString(R.string.card_corner_radius_slider_title), cardCornerRadius,
        host.activity.getString(R.string.slider_prefix_radius), Config.CARD_RADIUS_SCALE, "dp",
        intArrayOf(0, 20, 36, 50, 88),
        arrayOf(
            host.activity.getString(R.string.preset_radius_0), host.activity.getString(R.string.preset_radius_20),
            host.activity.getString(R.string.preset_radius_35), host.activity.getString(R.string.preset_radius_50),
            host.activity.getString(R.string.preset_radius_80)
        )
    ) { progress ->
        cardCornerRadius = progress
        host.choices.edit().putInt(Config.KEY_CARD_RADIUS, progress).apply()
        host.notifyChanged(true); host.refreshAll(true)
    }

    private fun showCardSpacingPicker() = SliderDialogHelper.showDpOrScale(
        host.activity, host.activity.getString(R.string.card_spacing_slider_title), cardSpacing,
        host.activity.getString(R.string.slider_prefix_spacing), 0.4f, "dp",
        intArrayOf(0, 25, 35, 50, 70),
        arrayOf(
            host.activity.getString(R.string.preset_spacing_0), host.activity.getString(R.string.preset_spacing_25),
            host.activity.getString(R.string.preset_spacing_35), host.activity.getString(R.string.preset_spacing_50),
            host.activity.getString(R.string.preset_spacing_70)
        )
    ) { progress ->
        cardSpacing = progress
        host.choices.edit().putInt(Config.KEY_CARD_SPACING, progress).apply()
        host.notifyChanged(false); host.refreshAll(true)
    }

    private fun showCardFocusScalePicker() = SliderDialogHelper.showDpOrScale(
        host.activity, host.activity.getString(R.string.card_focus_scale_slider_title), focusScaleProgress(),
        host.activity.getString(R.string.slider_prefix_scale), -1f, "",
        intArrayOf(0, 20, 32, 48, 80),
        arrayOf("0 (1.0x)", "20 (1.05x)", "32 (1.08x)", "48 (1.12x)", "80 (1.20x)")
    ) { progress ->
        cardFocusScale = 1.0f + (progress / 100f) * 0.25f
        host.choices.edit().putFloat(Config.KEY_CARD_FOCUS_SCALE, cardFocusScale).apply()
        host.notifyChanged(false); host.refreshAll(true)
    }

    companion object {
        private val ICON_STYLE_VALUES = intArrayOf(
            AppCustomizationManager.STYLE_LIQUID_GLASS,
            AppCustomizationManager.STYLE_BRAND_PLATE,
            AppCustomizationManager.STYLE_BANNER_16_9,
            AppCustomizationManager.STYLE_MINIMAL_ICON
        )
        val CHOICE_KEYS = arrayOf(
            Config.KEY_COLUMNS, Config.ROWS_BELOW_DOCK_KEY, Config.KEY_ANIMATIONS, Config.KEY_ADVANCED_EFFECTS,
            Config.WALLPAPER_CHOICE_KEY, Config.DOCK_OPACITY_KEY, UniversalWallpaperEngine.KEY_WALLPAPER_SOURCE,
            Config.KEY_CARD_RADIUS, Config.KEY_CARD_SPACING, Config.KEY_CARD_FOCUS_SCALE,
            Config.KEY_ICON_STYLE, OpenOnStart.KEY
        )
        val RESET_KEYS = CHOICE_KEYS + UniversalWallpaperEngine.KEY_ROTATION_INTERVAL
    }
}
