package com.gathin.tvhome.cards

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import com.gathin.tvhome.core.AppExecutors
import com.gathin.tvhome.core.postIfAlive
import java.util.Calendar
import java.util.Locale
import java.util.function.IntConsumer

import com.gathin.tvhome.Config
import com.gathin.tvhome.R
import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.motion.FocusMotion
import com.gathin.tvhome.motion.Motion

/** Owns module-card approval prompts and the Module Cards management dropdown. */
internal class CardPromptController(
    private val activity: Activity,
    private val host: Host,
    cfg: Config,
    private val density: Float
) {
    interface Host {
        fun root(): ViewGroup
        fun settingsAnchor(): View
        fun glassPopup(panel: View, width: Int): PopupWindow
        fun dropIn(popup: PopupWindow, panel: View, anchor: View, gravity: Int)
        fun reloadApps(animate: Boolean)
        fun restoreFocus()
    }

    private val moduleCards = cfg.moduleCards
    private var cards: List<Cards.Card> = emptyList()
    private var cardPrompt: Dialog? = null
    private var promptsPaused = false

    fun setCards(discovered: List<Cards.Card>?) { cards = discovered ?: emptyList() }
    fun hasModuleCardsAvailable(): Boolean = moduleCards && cards.isNotEmpty() && CardFeature.working()
    fun hasActivePrompt(): Boolean = cardPrompt != null
    fun onResume() { promptsPaused = false }
    fun onPause() { cardPrompt?.dismiss() }

    fun showCardPrompt(tilesReady: Boolean, hasWindowFocus: Boolean, reordering: Boolean) {
        if (!moduleCards || !tilesReady || promptsPaused || cardPrompt != null || !hasWindowFocus
            || activity.isFinishing || reordering || cards.isEmpty() || !CardFeature.working()
        ) return
        CardFeature.run({ showCardPromptNow(); Unit }, Unit)
    }

    fun showModuleCards() {
        if (cards.isEmpty() || !CardFeature.working()) {
            Toast.makeText(activity, R.string.no_module_cards, Toast.LENGTH_SHORT).show(); return
        }
        CardFeature.run({ showModuleCardsNow(); Unit }, Unit)
    }

    private fun showCardPromptNow() {
        val card = Cards.firstPending(cards) ?: return
        val panel = activity.layoutInflater.inflate(R.layout.dialog_card_prompt, host.root(), false)
        val rtl = activity.resources.getBoolean(R.bool.rtl_menu_bar)
        if (rtl) panel.layoutDirection = View.LAYOUT_DIRECTION_RTL
        panel.findViewById<TextView>(R.id.title).text = activity.getString(R.string.card_prompt_title, card.appLabel)
        val bodyRes = when (card.state) {
            Cards.State.RESIGNED -> R.string.card_prompt_resigned
            Cards.State.RELABELLED -> R.string.card_prompt_relabelled
            else -> R.string.card_prompt_body
        }
        panel.findViewById<TextView>(R.id.body).text = activity.getString(bodyRes, card.appLabel)
        panel.findViewById<TextView>(R.id.names).apply {
            if (Cards.fold(card.label) == Cards.fold(card.appLabel)) visibility = View.GONE
            else text = activity.getString(R.string.card_prompt_names, card.label, card.appLabel)
        }
        panel.findViewById<TextView>(R.id.identity).text = activity.getString(R.string.card_prompt_identity, card.pkg, Cards.shortDigest(card.digest))
        val keep = panel.findViewById<TextView>(R.id.btnKeep)
        val show = panel.findViewById<TextView>(R.id.btnShow)
        if (rtl) {
            (keep.parent as LinearLayout).apply { removeAllViews(); addView(show); addView(keep) }
            keep.nextFocusLeftId = R.id.btnShow; keep.nextFocusRightId = R.id.btnKeep
            show.nextFocusLeftId = R.id.btnShow; show.nextFocusRightId = R.id.btnKeep
        }
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            GlassSurface.apply(panel, false); FocusMotion.install(panel)
            setContentView(panel); setCanceledOnTouchOutside(false)
            window?.let {
                it.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                it.setLayout((440 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                it.setDimAmount(0.6f)
            }
        }
        var decided = false
        val choose = View.OnClickListener { v ->
            if (decided) return@OnClickListener
            decided = true; cardPrompt = null; dialog.dismiss()
            decideCardAsync(card, v.id == R.id.btnShow) { host.restoreFocus() }
        }
        keep.setOnClickListener(choose); show.setOnClickListener(choose)
        dialog.setOnCancelListener { choose.onClick(keep) }
        dialog.setOnDismissListener { if (cardPrompt === dialog) cardPrompt = null }
        val keys = View.OnKeyListener { v, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || (code == KeyEvent.KEYCODE_DPAD_LEFT && v.id == if (rtl) R.id.btnShow else R.id.btnKeep)
                || (code == KeyEvent.KEYCODE_DPAD_RIGHT && v.id == if (rtl) R.id.btnKeep else R.id.btnShow)
        }
        keep.setOnKeyListener(keys); show.setOnKeyListener(keys)
        cardPrompt = dialog; dialog.show(); keep.requestFocus()
    }

    private fun decideCardAsync(card: Cards.Card, show: Boolean, afterSave: () -> Unit) {
        val storeFile = Cards.storeFile(activity.applicationContext)
        AppExecutors.diskWrite().execute {
            val saved = CardFeature.run({ Cards.decide(storeFile, card, show) }, false)
            activity.postIfAlive {
                if (!saved) { Toast.makeText(activity, R.string.card_not_saved, Toast.LENGTH_SHORT).show(); promptsPaused = true }
                host.reloadApps(false); afterSave()
            }
        }
    }

    private fun showModuleCardsNow() {
        val anchor = host.settingsAnchor()
        val panel = activity.layoutInflater.inflate(R.layout.popup_cards, host.root(), false)
        val rtl = activity.resources.getBoolean(R.bool.rtl_menu_bar)
        if (rtl) panel.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val rows = panel.findViewById<LinearLayout>(R.id.rows)
        val popup = host.glassPopup(panel, (400 * density).toInt())
        for (card in cards.sortedWith(Cards::byLabel)) {
            val row = activity.layoutInflater.inflate(R.layout.item_card_row, rows, false).apply {
                tag = card.pkg
                val titleView = findViewById<TextView>(R.id.title).apply { text = card.label }
                if (rtl) {
                    val heading = titleView.parent as LinearLayout
                    val status = findViewById<View>(R.id.state)
                    heading.removeView(status); heading.addView(status, 0)
                }
                findViewById<TextView>(R.id.app).apply {
                    if (Cards.fold(card.label) == Cards.fold(card.appLabel)) visibility = View.GONE
                    else text = activity.getString(R.string.card_app_name, card.appLabel)
                }
                findViewById<TextView>(R.id.pkg).text = card.pkg
                findViewById<TextView>(R.id.digest).text = Cards.longDigest(card.digest)
                setOnClickListener {
                    CardFeature.run({
                        val now = cards.firstOrNull { it.pkg == card.pkg } ?: return@run Unit
                        decideCardAsync(now, now.state != Cards.State.SHOWN) { updateCardStates(rows) }
                        Unit
                    }, Unit)
                }
            }
            rows.addView(row)
        }
        updateCardStates(rows)
        panel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val at = IntArray(2).also(anchor::getLocationInWindow)
        val room = host.root().height - (at[1] + anchor.height) - (34 * density).toInt()
        popup.height = minOf(panel.measuredHeight, maxOf(room, (120 * density).toInt()))
        host.dropIn(popup, panel, anchor, if (rtl) Gravity.START else Gravity.END)
        rows.getChildAt(0).requestFocus()
    }

    private fun updateCardStates(rows: LinearLayout) {
        val drawn = Cards.shown(cards)
        for (i in 0 until rows.childCount) {
            val row = rows.getChildAt(i)
            val card = (row.tag as? String)?.let { pkg -> cards.firstOrNull { it.pkg == pkg } }
            row.findViewById<TextView>(R.id.state).text = card?.let { c ->
                activity.getString(when (c.state) {
                    Cards.State.SHOWN -> if (c in drawn) R.string.card_state_shown else R.string.card_state_over_limit
                    Cards.State.HIDDEN -> R.string.card_state_hidden
                    Cards.State.RESIGNED -> R.string.card_state_new_key
                    Cards.State.RELABELLED -> R.string.card_state_new_label
                    else -> R.string.card_state_new
                })
            }.orEmpty()
        }
    }
}
