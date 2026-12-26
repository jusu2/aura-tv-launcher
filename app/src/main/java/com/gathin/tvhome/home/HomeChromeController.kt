package com.gathin.tvhome.home

import android.animation.ValueAnimator
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.tv.TvInputManager
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.core.SafeModeGuard
import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion

/**
 * Owns Home screen overlay chrome: desktop depth pushback spring when Settings drawer opens,
 * liquid-glass popups & input/menu rows, Safe Mode recovery banner, and safe external activity launches.
 */
internal class HomeChromeController(
    private val activity: Activity,
    private val handler: Handler,
    private val root: FrameLayout,
    private val desktopStage: FrameLayout,
    private val cfgProvider: () -> Config,
    private val density: Float,
    private val rtlAppGrid: Boolean
) {
    private var openPopup: PopupWindow? = null
    private var depthProgress = 0f
    private var depthSpring: SpringAnimation? = null
    private val depthOpenTask = Runnable { startOverlayDepthSpring(true) }

    fun hasOpenPopup(): Boolean = openPopup != null
    fun setOpenPopup(popup: PopupWindow?) { openPopup = popup }
    fun dismissOpenPopup() { openPopup?.dismiss() }
    fun isDepthOffset(): Boolean = depthProgress > 0.001f

    fun setOverlayDepth(open: Boolean) {
        handler.removeCallbacks(depthOpenTask)
        if (!open) {
            startOverlayDepthSpring(false)
            return
        }
        val cfg = cfgProvider()
        // Stagger cleanly after the 5-frame drawer slide so MainActivity and Settings never contend on the same RenderThread VSync.
        if (cfg.animations && !cfg.reducedMotion && ValueAnimator.areAnimatorsEnabled()) {
            handler.postDelayed(depthOpenTask, 240L)
        } else {
            startOverlayDepthSpring(true)
        }
    }

    private fun startOverlayDepthSpring(open: Boolean) {
        if (activity.isDestroyed || activity.isFinishing) return
        if (open && !SettingsLiveBridge.isOverlayOpen()) return
        val cfg = cfgProvider()
        val target = if (open && cfg.animations && !cfg.reducedMotion) 1f else 0f
        desktopStage.pivotX = desktopStage.width * (if (rtlAppGrid) 0.72f else 0.28f)
        desktopStage.pivotY = desktopStage.height * 0.5f
        if (!cfg.animations || cfg.reducedMotion || !ValueAnimator.areAnimatorsEnabled()) {
            depthSpring?.cancel()
            applyDepthPushback(target)
            return
        }
        val spring = depthSpring ?: SpringAnimation(this, DEPTH_PROP).also { Motion.configureDepthPushback(it); depthSpring = it }
        spring.animateToFinalPosition(target)
    }

    internal fun applyDepthPushback(progress: Float) {
        depthProgress = progress
        val s = Motion.depthScale(progress)
        val shiftX = Motion.depthShiftPx(progress, density, rtlAppGrid)
        desktopStage.scaleX = s
        desktopStage.scaleY = s
        desktopStage.translationX = shiftX
    }

    fun glassPopup(panel: View, width: Int): PopupWindow {
        GlassSurface.apply(panel, false)
        FocusMotion.install(panel)
        return PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true; animationStyle = 0; elevation = 0f
            setOnDismissListener { if (openPopup === this) openPopup = null; AppAdapter.recordModalDismiss() }
            openPopup = this
        }
    }

    fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int) {
        popup.showAsDropDown(anchor, 0, (10 * density).toInt(), gravity)
        Motion.revealPopup(panel, -8 * density, 0f, cfgProvider().reducedMotion)
    }

    fun addSeparator(rows: LinearLayout) {
        val m = (6 * density).toInt(); val h = (12 * density).toInt()
        rows.addView(
            View(activity).apply { setBackgroundColor(0x1FFFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, density.toInt()).apply { setMargins(h, m, h, m) }
        )
    }

    fun addInputRow(rows: LinearLayout, popup: PopupWindow, iconRes: Int, title: String, state: Int, action: Runnable) {
        val row = activity.layoutInflater.inflate(R.layout.item_input, rows, false).apply {
            findViewById<ImageView>(R.id.icon).setImageResource(iconRes)
            findViewById<TextView>(R.id.title).text = title
            val status = findViewById<TextView>(R.id.status)
            val dot = findViewById<View>(R.id.dot)
            when (state) {
                TvInputManager.INPUT_STATE_CONNECTED -> { status.setText(R.string.connected); dot.visibility = View.VISIBLE }
                TvInputManager.INPUT_STATE_DISCONNECTED -> { status.setText(R.string.not_connected); dot.visibility = View.GONE }
                else -> { status.visibility = View.GONE; dot.visibility = View.GONE }
            }
            setOnClickListener { popup.dismiss(); action.run() }
        }
        rows.addView(row)
    }

    fun mountSafeModeBanner() {
        val pill = TextView(activity).apply {
            setText(R.string.safe_mode_banner)
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setBackgroundColor(0xD9B45309.toInt())
            val px = (16 * density).toInt(); val py = (8 * density).toInt()
            setPadding(px, py, px, py)
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true
            setOnClickListener {
                val reason = SafeModeGuard.lastCrashSummary(activity).ifEmpty { "Unknown" }
                GlassDialogBuilder(activity)
                    .setTitle(R.string.safe_mode_dialog_title)
                    .setMessage(activity.getString(R.string.safe_mode_dialog_msg, reason))
                    .setPositiveButton(R.string.safe_mode_reset_action) { _, _ ->
                        SafeModeGuard.resetRiskyConfigAndExit(activity, Config.SETTINGS_NAME, Config.FILE_NAME)
                        Config.invalidateCache()
                        activity.recreate()
                    }
                    .setNeutralButton(R.string.safe_mode_retry_action) { _, _ ->
                        SafeModeGuard.exitSafeMode(activity)
                        Config.invalidateCache()
                        activity.recreate()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        root.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = (14 * density).toInt()
        })
    }

    fun openExternal(i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { activity.startActivity(i) }
        catch (_: ActivityNotFoundException) { Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show() }
        catch (_: SecurityException) { Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show() }
    }

    fun destroy() {
        handler.removeCallbacks(depthOpenTask)
        depthSpring?.cancel()
    }

    companion object {
        private val DEPTH_PROP = object : FloatPropertyCompat<HomeChromeController>("desktopDepth") {
            override fun getValue(c: HomeChromeController) = c.depthProgress
            override fun setValue(c: HomeChromeController, value: Float) = c.applyDepthPushback(value)
        }
    }
}
