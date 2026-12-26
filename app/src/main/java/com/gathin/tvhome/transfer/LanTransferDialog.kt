package com.gathin.tvhome.transfer

import com.gathin.tvhome.glass.GlassSurface
import com.gathin.tvhome.motion.FocusMotion
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.gathin.tvhome.R
import java.io.File

/** Vector Canvas QR View — zero Bitmap allocation, razor-sharp at 4K with ISO 4-module quiet zone. */
internal class QrCodeView(context: Context, private val matrix: QrMatrix.Matrix) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A0F1A.toInt() }
    private val bgRect = RectF()
    private val density = resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = minOf(w, h)
        val ox = (w - side) * 0.5f; val oy = (h - side) * 0.5f
        bgRect.set(ox, oy, ox + side, oy + side)
        canvas.drawRoundRect(bgRect, 14f * density, 14f * density, bgPaint)

        val quiet = 4
        val total = matrix.size + quiet * 2
        val cell = side / total
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (!matrix.get(x, y)) continue
                val l = ox + (x + quiet) * cell
                val t = oy + (y + quiet) * cell
                canvas.drawRect(l, t, l + cell + 0.35f, t + cell + 0.35f, fgPaint)
            }
        }
    }
}

/**
 * Ephemeral Liquid-Glass TV modal hosting [LanTransferServer] and [QrCodeView].
 * Starts the HTTP server only when opened and tears it down unconditionally on dismiss.
 */
internal object LanTransferDialog {
    fun show(
        activity: Activity,
        onWallpaperReceived: (File) -> Unit,
        onConfigReceived: () -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = Math.round(v * d)

        lateinit var statusView: TextView
        var receivedCount = 0

        val server = LanTransferServer(activity, object : LanTransferServer.Listener {
            override fun onWallpaperUploaded(file: File, isVideo: Boolean) {
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    receivedCount++
                    statusView.setTextColor(activity.getColor(R.color.glass_success))
                    statusView.text = activity.getString(R.string.lan_transfer_received_wp, file.name, receivedCount)
                    onWallpaperReceived(file)
                }
            }

            override fun onConfigUploaded(file: File) {
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    receivedCount++
                    statusView.setTextColor(activity.getColor(R.color.glass_success))
                    statusView.text = activity.getString(R.string.lan_transfer_received_cfg, receivedCount)
                    onConfigReceived()
                }
            }

            override fun onStatusError(message: String) {
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    statusView.setTextColor(activity.getColor(R.color.drawer_status_warn))
                    statusView.text = message
                }
            }
        })

        val url = server.start()
        if (url == null) {
            server.close()
            Toast.makeText(activity, R.string.lan_transfer_no_wifi, Toast.LENGTH_LONG).show()
            return
        }

        val qrMatrix = QrMatrix.encode(url)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(24), dp(28), dp(22))
            GlassSurface.apply(this, false)
            FocusMotion.install(this)
        }

        root.addView(TextView(activity).apply {
            setText(R.string.lan_transfer_title)
            setTextAppearance(R.style.TextAppearance_Aura_Title)
        }, LinearLayout.LayoutParams(-2, -2))

        root.addView(TextView(activity).apply {
            setText(R.string.lan_transfer_desc)
            setTextAppearance(R.style.TextAppearance_Aura_Caption)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6); bottomMargin = dp(16) })

        root.addView(QrCodeView(activity, qrMatrix), LinearLayout.LayoutParams(dp(210), dp(210)))

        root.addView(TextView(activity).apply {
            text = url
            setTextColor(activity.getColor(R.color.glass_accent))
            textSize = 15f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })

        statusView = TextView(activity).apply {
            setText(R.string.lan_transfer_waiting)
            setTextAppearance(R.style.TextAppearance_Aura_Caption)
            gravity = Gravity.CENTER
        }
        root.addView(statusView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8); bottomMargin = dp(16) })

        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
            val wrapper = android.widget.FrameLayout(activity).apply {
                addView(root, android.widget.FrameLayout.LayoutParams(dp(460), -2, Gravity.CENTER))
                setOnClickListener { dismiss() }
            }
            root.setOnClickListener { }
            setContentView(wrapper)
            setCancelable(true)
            window?.apply {
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setDimAmount(0.68f)
            }
            setOnDismissListener { server.close() }
        }

        val closeBtn = TextView(activity).apply {
            setText(R.string.lan_transfer_close)
            setTextColor(activity.getColor(R.color.glass_text))
            textSize = 14f
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.drawer_seg_bg)
            setPadding(dp(24), dp(10), dp(24), dp(10))
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(closeBtn, LinearLayout.LayoutParams(-2, -2))
        dialog.show()
        closeBtn.requestFocus()
    }
}
