package com.gathin.tvhome.library

import com.gathin.tvhome.glass.GlassDialogBuilder
import com.gathin.tvhome.glass.GlassHud
import com.gathin.tvhome.glass.GlassOverlays
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.icons.AppCustomizationManager
import com.gathin.tvhome.motion.Motion
import com.gathin.tvhome.motion.MotionFeedback
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gathin.tvhome.R
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 10-foot TV-native 4-step D-Pad Direction PIN Lock (↑ ↓ ← →).
 * Works eyes-free on every TV remote (including remotes without numeric keypads like Chromecast),
 * stores only salted SHA-256 digests, and adds zero overhead when an app is unlocked.
 */
object AppPinLock {
    private const val PREFS = "aura_app_lock"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_HASH = "pin_hash"
    const val PIN_LENGTH = 4

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasPin(context: Context): Boolean = !prefs(context).getString(KEY_HASH, null).isNullOrEmpty()

    fun isAppLocked(context: Context, pkg: String): Boolean =
        hasPin(context) && AppCustomizationManager.getInstance(context).isLocked(pkg)

    fun setPin(context: Context, sequence: String): Boolean {
        if (!isValidSequence(sequence)) return false
        val salt = ByteArray(12).apply { SecureRandom().nextBytes(this) }
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val hash = hashPin(salt, sequence)
        prefs(context).edit().putString(KEY_SALT, salt).putString(KEY_HASH, hash).apply()
        return true
    }

    fun verifyPin(context: Context, sequence: String): Boolean {
        if (!isValidSequence(sequence)) return false
        val sp = prefs(context)
        val salt = sp.getString(KEY_SALT, null) ?: return false
        val stored = sp.getString(KEY_HASH, null) ?: return false
        return constantTimeEquals(stored, hashPin(salt, sequence))
    }

    fun clearPin(context: Context) {
        prefs(context).edit().remove(KEY_SALT).remove(KEY_HASH).apply()
        AppCustomizationManager.getInstance(context).clearAllLocks()
    }

    fun isValidSequence(seq: String): Boolean =
        seq.length == PIN_LENGTH && seq.all { it == 'U' || it == 'D' || it == 'L' || it == 'R' }

    fun keyCodeToStep(keyCode: Int): Char? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> 'U'
        KeyEvent.KEYCODE_DPAD_DOWN -> 'D'
        KeyEvent.KEYCODE_DPAD_LEFT -> 'L'
        KeyEvent.KEYCODE_DPAD_RIGHT -> 'R'
        else -> null
    }

    fun stepSymbol(step: Char): String = when (step) {
        'U' -> "↑"
        'D' -> "↓"
        'L' -> "←"
        'R' -> "→"
        else -> "•"
    }

    fun hashPin(salt: String, sequence: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$salt:$sequence".toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    /** Single launch guard shared by Home grid and App Library. Zero overhead when unlocked. */
    fun guardLaunch(
        activity: Activity,
        pkg: String,
        appLabel: String,
        onUnlocked: () -> Unit,
        onCancelled: (() -> Unit)? = null
    ) {
        if (!isAppLocked(activity, pkg)) {
            onUnlocked()
            return
        }
        showPinModal(
            activity = activity,
            title = activity.getString(R.string.pin_unlock_title, appLabel),
            subtitle = activity.getString(R.string.pin_enter_hint),
            verifyAgainstStored = true,
            onCancelled = onCancelled,
            onCompleted = { onUnlocked() }
        )
    }

    /** Configures a new 4-step D-Pad PIN (enter twice to confirm) or verifies existing PIN first. */
    fun showConfigurePin(activity: Activity, onChanged: () -> Unit) {
        if (!hasPin(activity)) {
            promptCreateNewPin(activity, onChanged)
            return
        }
        showPinModal(
            activity = activity,
            title = activity.getString(R.string.pin_verify_current_title),
            subtitle = activity.getString(R.string.pin_enter_hint),
            verifyAgainstStored = true
        ) {
            GlassDialogBuilder(activity)
                .setTitle(R.string.app_lock_title)
                .setItems(
                    arrayOf(
                        activity.getString(R.string.pin_change_action),
                        activity.getString(R.string.pin_disable_action)
                    )
                ) { _, which ->
                    if (which == 0) promptCreateNewPin(activity, onChanged)
                    else {
                        clearPin(activity)
                        GlassHud.show(activity, R.string.pin_disabled_toast)
                        onChanged()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** Toggles lock for a single app from the tile customization dialog. */
    fun toggleAppLock(activity: Activity, pkg: String, onChanged: (Boolean) -> Unit) {
        val mgr = AppCustomizationManager.getInstance(activity)
        val currentlyLocked = mgr.isLocked(pkg) && hasPin(activity)
        if (!hasPin(activity)) {
            promptCreateNewPin(activity) {
                mgr.setLocked(pkg, true)
                onChanged(true)
            }
            return
        }
        if (currentlyLocked) {
            showPinModal(
                activity = activity,
                title = activity.getString(R.string.pin_verify_current_title),
                subtitle = activity.getString(R.string.pin_enter_hint),
                verifyAgainstStored = true
            ) {
                mgr.setLocked(pkg, false)
                onChanged(false)
            }
        } else {
            mgr.setLocked(pkg, true)
            onChanged(true)
        }
    }

    private fun promptCreateNewPin(activity: Activity, onSaved: () -> Unit) {
        showPinModal(
            activity = activity,
            title = activity.getString(R.string.pin_create_title),
            subtitle = activity.getString(R.string.pin_create_hint),
            verifyAgainstStored = false
        ) { first ->
            showPinModal(
                activity = activity,
                title = activity.getString(R.string.pin_confirm_title),
                subtitle = activity.getString(R.string.pin_confirm_hint),
                verifyAgainstStored = false,
                expectedSequence = first
            ) { confirmed ->
                setPin(activity, confirmed)
                GlassHud.show(activity, R.string.pin_saved_toast)
                onSaved()
            }
        }
    }

    private fun showPinModal(
        activity: Activity,
        title: String,
        subtitle: String,
        verifyAgainstStored: Boolean,
        expectedSequence: String? = null,
        onCancelled: (() -> Unit)? = null,
        onCompleted: (String) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = Math.round(v * d)
        val entered = StringBuilder(PIN_LENGTH)
        val slots = arrayOfNulls<TextView>(PIN_LENGTH)

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(30), dp(26), dp(30), dp(24))
            isFocusable = true
            isFocusableInTouchMode = true
            GlassSurface.apply(this, false)
        }

        panel.addView(TextView(activity).apply {
            text = title
            setTextAppearance(R.style.TextAppearance_Aura_Title)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2))

        val subView = TextView(activity).apply {
            text = subtitle
            setTextAppearance(R.style.TextAppearance_Aura_Caption)
            gravity = Gravity.CENTER
        }
        panel.addView(subView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8); bottomMargin = dp(20) })

        val dotsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (i in 0 until PIN_LENGTH) {
            val slot = TextView(activity).apply {
                gravity = Gravity.CENTER
                textSize = 22f
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = 14f * d
                    setColor(0x22FFFFFF)
                    setStroke(dp(1), 0x44FFFFFF)
                }
            }
            slots[i] = slot
            dotsRow.addView(slot, LinearLayout.LayoutParams(dp(56), dp(56)).apply {
                marginStart = dp(8); marginEnd = dp(8)
            })
        }
        panel.addView(dotsRow, LinearLayout.LayoutParams(-2, -2))

        panel.addView(TextView(activity).apply {
            setText(R.string.pin_controls_footer)
            setTextAppearance(R.style.TextAppearance_Aura_Meta)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })

        fun syncSlots() {
            for (i in 0 until PIN_LENGTH) {
                val tv = slots[i] ?: continue
                val filled = i < entered.length
                tv.text = if (filled) {
                    if (verifyAgainstStored) "●" else stepSymbol(entered[i])
                } else ""
                (tv.background as? GradientDrawable)?.apply {
                    setColor(if (filled) 0x4438BDF8 else 0x1FFFFFFF)
                    setStroke(dp(if (filled) 2 else 1), if (filled) 0xFF7DD3FC.toInt() else 0x44FFFFFF)
                }
            }
        }

        var completed = false
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
            val wrap = FrameLayout(activity).apply {
                addView(panel, FrameLayout.LayoutParams(dp(420), -2, Gravity.CENTER))
                setOnClickListener { dismiss() }
            }
            panel.setOnClickListener { }
            setContentView(wrap)
            setCancelable(true)
            GlassOverlays.configureModalDialog(this) {
                if (!completed) onCancelled?.invoke()
            }
        }

        panel.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                dialog.dismiss()
                return@setOnKeyListener true
            }
            if (keyCode == KeyEvent.KEYCODE_DEL && entered.isNotEmpty()) {
                entered.deleteCharAt(entered.length - 1)
                syncSlots()
                return@setOnKeyListener true
            }
            val step = keyCodeToStep(keyCode) ?: return@setOnKeyListener false
            MotionFeedback.play(panel, SoundEffectConstants.CLICK)
            if (entered.length < PIN_LENGTH) {
                entered.append(step)
                syncSlots()
            }
            if (entered.length == PIN_LENGTH) {
                val seq = entered.toString()
                val ok = when {
                    verifyAgainstStored -> verifyPin(activity, seq)
                    expectedSequence != null -> seq == expectedSequence
                    else -> true
                }
                if (ok) {
                    completed = true
                    dialog.dismiss()
                    onCompleted(seq)
                } else {
                    entered.setLength(0)
                    syncSlots()
                    subView.setTextColor(activity.getColor(R.color.drawer_status_warn))
                    subView.setText(if (expectedSequence != null) R.string.pin_mismatch_error else R.string.pin_wrong_error)
                    Motion.edgeBump(dotsRow, 1, 0, false)
                }
            }
            true
        }

        dialog.show()
        panel.requestFocus()
    }
}
