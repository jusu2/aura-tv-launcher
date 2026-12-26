package com.gathin.tvhome.glass

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.tv.TvInputManager
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.gathin.tvhome.AppAdapter
import com.gathin.tvhome.R
import com.gathin.tvhome.SettingsLiveBridge
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import java.lang.ref.WeakReference

/**
 * Single source of truth for Aura TV's floating visual overlays:
 * - Standardized 2-tier scrim dim tokens ([DIM_LIGHT], [DIM_MODAL])
 * - Ref-counted desktop depth pushback linkage via [SettingsLiveBridge]
 * - Zero-permission, zero-queue obsidian glass pill HUD ([GlassHud])
 * - Unified liquid-glass popup & menu row builder ([GlassPopupMenu])
 */
internal object GlassOverlays {
    /** Light ambient scrim for compact alerts and quick panels. */
    const val DIM_LIGHT = 0.42f
    /** Deep immersive scrim for full-focus modals (App Library, App Edit, PIN Lock, LAN Transfer, Card Prompt). */
    const val DIM_MODAL = 0.64f

    private val hostStack = ArrayList<WeakReference<ViewGroup>>(4)

    fun pushHost(container: ViewGroup) {
        pruneHosts()
        if (hostStack.none { it.get() === container }) hostStack.add(WeakReference(container))
    }

    fun popHost(container: ViewGroup) {
        val it = hostStack.iterator()
        while (it.hasNext()) {
            val v = it.next().get()
            if (v == null || v === container) it.remove()
        }
    }

    /** Returns the topmost live overlay container (Dialog / fullscreen PopupWindow) so [GlassHud] renders above it. */
    fun topHost(): ViewGroup? {
        pruneHosts()
        for (i in hostStack.size - 1 downTo 0) {
            val v = hostStack[i].get()
            if (v != null && v.isAttachedToWindow) return v
        }
        return null
    }

    private fun pruneHosts() {
        val it = hostStack.iterator()
        while (it.hasNext()) {
            val v = it.next().get()
            if (v == null) it.remove()
        }
    }

    /**
     * Applies unified modal dimming, optional keep-screen-on, HUD host tracking, desktop depth pushback,
     * and post-dismiss anti-bleed cooldown to any full-focus [Dialog].
     */
    fun configureModalDialog(
        dialog: Dialog,
        keepScreenOn: Boolean = false,
        linkDesktopDepth: Boolean = true,
        onDismiss: (() -> Unit)? = null
    ) {
        dialog.window?.apply {
            var flags = WindowManager.LayoutParams.FLAG_DIM_BEHIND
            if (keepScreenOn) flags = flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            addFlags(flags)
            setDimAmount(DIM_MODAL)
        }
        var acquired = false
        dialog.setOnShowListener {
            (dialog.window?.decorView as? ViewGroup)?.let(::pushHost)
            if (linkDesktopDepth && !acquired) {
                acquired = true
                SettingsLiveBridge.acquireOverlay()
            }
        }
        dialog.setOnDismissListener {
            (dialog.window?.decorView as? ViewGroup)?.let(::popHost)
            if (acquired) {
                acquired = false
                SettingsLiveBridge.releaseOverlay()
            }
            AppAdapter.recordModalDismiss()
            onDismiss?.invoke()
        }
    }

    /** Applies unified window dim to a [PopupWindow] root container (e.g. App Library). */
    fun applyPopupDim(activity: Activity, panel: View, dimAmount: Float = DIM_MODAL) {
        val container = panel.rootView
        (container.layoutParams as? WindowManager.LayoutParams)?.let { lp ->
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            lp.dimAmount = dimAmount
            activity.windowManager.updateViewLayout(container, lp)
        }
    }
}

/**
 * Zero-permission, zero-allocation-on-reuse obsidian glass pill HUD replacing fragmented system Toasts.
 *
 * - Renders inside the topmost active overlay (`Dialog` / fullscreen `PopupWindow`) or `Activity` content root
 *   so notifications never appear behind dialogs and never get replaced by garish OEM white Toast boxes.
 * - Replaces any active message immediately in place (zero Toast queue lag).
 * - Gracefully falls back to system [Toast] only for non-Activity / background Service contexts.
 */
internal object GlassHud {
    private const val SHORT_MS = 2_200L
    private const val LONG_MS = 3_800L
    private val main = AppExecutors.main()

    fun show(context: Context, resId: Int, long: Boolean = false) =
        show(context, context.getString(resId), long)

    fun show(context: Context, message: CharSequence, long: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { show(context, message, long) }
            return
        }
        val host = resolveHost(context)
        if (host == null) {
            Toast.makeText(context.applicationContext, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            return
        }
        val pill = obtainPill(host)
        val hideTask = (pill.getTag(R.id.glass_hud_view) as? Runnable) ?: Runnable {
            pill.animate().cancel()
            pill.animate()
                .alpha(0f)
                .translationY(-6f * pill.resources.displayMetrics.density)
                .setDuration(180L)
                .setInterpolator(Motion.DECEL_CRISP)
                .withEndAction { pill.visibility = View.GONE }
                .start()
        }.also { pill.setTag(R.id.glass_hud_view, it) }

        pill.removeCallbacks(hideTask)
        pill.animate().cancel()
        pill.text = message
        pill.bringToFront()
        val d = pill.resources.displayMetrics.density
        if (pill.visibility != View.VISIBLE || pill.alpha < 0.9f) {
            pill.visibility = View.VISIBLE
            pill.alpha = 0f
            pill.translationY = -10f * d
            pill.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(160L)
                .setInterpolator(Motion.DECEL_CRISP)
                .start()
        } else {
            pill.alpha = 1f
            pill.translationY = 0f
        }
        pill.postDelayed(hideTask, if (long) LONG_MS else SHORT_MS)
    }

    private fun resolveHost(context: Context): ViewGroup? {
        val activity = context as? Activity
        if (activity == null || activity.isFinishing || activity.isDestroyed) return null
        val top = GlassOverlays.topHost()
        if (top != null && top is FrameLayout) return top
        return activity.findViewById<ViewGroup>(android.R.id.content)
    }

    private fun obtainPill(host: ViewGroup): TextView {
        (host.findViewById<View>(R.id.glass_hud_view) as? TextView)?.let { return it }
        val ctx = host.context
        val d = ctx.resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * d
            setColor(0xE8101622.toInt())
            setStroke(maxOf(1, Math.round(1f * d)), 0x42FFFFFF)
        }
        val pill = TextView(ctx).apply {
            id = R.id.glass_hud_view
            background = bg
            typeface = UiFont.get(ctx)
            setTextColor(0xFFF5F8FC.toInt())
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            val px = Math.round(22f * d); val py = Math.round(11f * d)
            setPadding(px, py, px, py)
            elevation = 16f * d
            isFocusable = false
            isClickable = false
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = Math.round(28f * d)
            marginStart = Math.round(48f * d)
            marginEnd = Math.round(48f * d)
        }
        host.addView(pill, lp)
        return pill
    }
}

/**
 * Single reusable liquid-glass popup & `item_input` row factory eliminating duplicated
 * `PopupWindow` / row inflation / measurement boilerplate across Home, AppLibrary, and QuickSettings.
 */
internal object GlassPopupMenu {

    fun create(panel: View, width: Int, onDismiss: (() -> Unit)? = null): PopupWindow {
        GlassSurface.apply(panel, false)
        FocusMotion.install(panel)
        return PopupWindow(panel, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            animationStyle = 0
            elevation = 0f
            setOnDismissListener {
                AppAdapter.recordModalDismiss()
                onDismiss?.invoke()
            }
        }
    }

    fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int, density: Float, reducedMotion: Boolean) {
        popup.showAsDropDown(anchor, 0, Math.round(10f * density), gravity)
        Motion.revealPopup(panel, -8f * density, 0f, reducedMotion)
    }

    /** Measures content width, clamps inside `boundsView`, and displays anchored beside `anchor`. */
    fun showAnchored(
        activity: Activity,
        popup: PopupWindow,
        panel: View,
        rows: LinearLayout,
        anchor: View,
        boundsView: View,
        density: Float,
        reducedMotion: Boolean,
        minWidthDp: Int = 220
    ) {
        fun dp(v: Int) = Math.round(v * density)
        var menuWidth = dp(minWidthDp)
        for (i in 0 until rows.childCount) {
            val title = rows.getChildAt(i).findViewById<TextView>(R.id.title) ?: continue
            menuWidth = maxOf(menuWidth, Math.ceil(title.paint.measureText(title.text.toString()).toDouble()).toInt() + dp(58))
            title.ellipsize = TextUtils.TruncateAt.END
        }
        menuWidth = minOf(menuWidth, maxOf(dp(minWidthDp), boundsView.width - dp(24)))
        popup.width = menuWidth
        panel.measure(View.MeasureSpec.makeMeasureSpec(menuWidth, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2).also(anchor::getLocationOnScreen)
        val pLoc = IntArray(2).also(boundsView::getLocationOnScreen)
        val screen = Rect(pLoc[0], pLoc[1], pLoc[0] + boundsView.width, pLoc[1] + boundsView.height)
        val x = (loc[0] + anchor.width - dp(12)).coerceIn(screen.left + dp(12), maxOf(screen.left + dp(12), screen.right - menuWidth - dp(12)))
        val y = (loc[1] + dp(8)).coerceIn(screen.top + dp(12), maxOf(screen.top + dp(12), screen.bottom - panel.measuredHeight - dp(12)))
        popup.showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.START, x, y)
        Motion.revealPopup(panel, -dp(8).toFloat(), 0f, reducedMotion)
    }

    fun addSeparator(activity: Activity, rows: LinearLayout, density: Float) {
        val m = Math.round(6f * density); val h = Math.round(12f * density)
        rows.addView(
            View(activity).apply { setBackgroundColor(0x1FFFFFFF) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, density.toInt())).apply { setMargins(h, m, h, m) }
        )
    }

    /** Inflates a standardized `item_input` row with confirm-key anti-bleed, boundary edge-bump, and sound. */
    fun addRow(
        activity: Activity,
        rows: LinearLayout,
        iconRes: Int = 0,
        title: CharSequence,
        statusText: CharSequence? = null,
        showConnectedDot: Boolean = false,
        tintIcon: Boolean = false,
        reducedMotion: Boolean = false,
        onActivate: Runnable
    ): View {
        val row = activity.layoutInflater.inflate(R.layout.item_input, rows, false).apply {
            isFocusableInTouchMode = true
            val iconView = findViewById<ImageView>(R.id.icon)
            if (iconRes != 0) {
                iconView.setImageResource(iconRes)
                iconView.imageTintList = if (tintIcon) ColorStateList.valueOf(activity.getColor(R.color.glass_text_rest)) else null
                iconView.visibility = View.VISIBLE
            } else {
                iconView.visibility = View.GONE
            }
            findViewById<TextView>(R.id.title).text = title
            val status = findViewById<TextView>(R.id.status)
            if (!statusText.isNullOrEmpty()) {
                status.text = statusText
                status.visibility = View.VISIBLE
            } else {
                status.visibility = View.GONE
            }
            findViewById<View>(R.id.dot).visibility = if (showConnectedDot) View.VISIBLE else View.GONE
        }
        MotionFeedback.bindMenuRowKeys(row, rows, reducedMotion, clampHorizontal = true, onActivate = onActivate)
        rows.addView(row)
        return row
    }

    fun addInputStateRow(
        activity: Activity,
        rows: LinearLayout,
        popup: PopupWindow,
        iconRes: Int,
        title: String,
        state: Int,
        reducedMotion: Boolean,
        action: Runnable
    ): View {
        val statusText = when (state) {
            TvInputManager.INPUT_STATE_CONNECTED -> activity.getString(R.string.connected)
            TvInputManager.INPUT_STATE_DISCONNECTED -> activity.getString(R.string.not_connected)
            else -> null
        }
        return addRow(
            activity = activity,
            rows = rows,
            iconRes = iconRes,
            title = title,
            statusText = statusText,
            showConnectedDot = state == TvInputManager.INPUT_STATE_CONNECTED,
            reducedMotion = reducedMotion
        ) {
            popup.dismiss()
            action.run()
        }
    }
}
