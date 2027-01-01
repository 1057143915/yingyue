// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * Tiny non-touchable HUD shown over the home screen when the wallpaper switches videos.
 * Uses the overlay permission (granted) because Android 12+ blocks background-app toasts.
 * Falls back to a normal Toast when overlay permission is missing.
 */
class HudOverlay(private val context: Context) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var attached = false
    private val hideRunnable = Runnable { detach() }

    private val windowManager: WindowManager?
        get() = try {
            appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        } catch (_: Throwable) {
            null
        }

    fun show(text: String, durationMs: Long = 1200L) {
        if (!Settings.canDrawOverlays(appContext)) {
            try {
                Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
            return
        }
        try {
            val wm = windowManager ?: return
            val tv = view ?: TextView(appContext).apply {
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                val padH = AppUtils.dp(appContext, 16)
                val padV = AppUtils.dp(appContext, 8)
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    cornerRadius = AppUtils.dp(appContext, 18).toFloat()
                    setColor(0xCC111814.toInt())
                    setStroke(AppUtils.dp(appContext, 1), 0x663CDC84)
                }
                elevation = AppUtils.dp(appContext, 6).toFloat()
            }.also { view = it }
            tv.text = text
            if (!attached) {
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = AppUtils.dp(appContext, 150)
                }
                wm.addView(tv, lp)
                attached = true
            }
            handler.removeCallbacks(hideRunnable)
            handler.postDelayed(hideRunnable, durationMs)
        } catch (_: Throwable) {
            try {
                Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun detach() {
        if (!attached) return
        attached = false
        try {
            view?.let { windowManager?.removeView(it) }
        } catch (_: Throwable) {
        }
    }

    fun destroy() {
        handler.removeCallbacks(hideRunnable)
        detach()
        view = null
    }
}
