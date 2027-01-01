// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Invisible touch strip used with the in-wallpaper (方案二) progress bar. The bar is drawn inside
 * the wallpaper GL layer; this transparent strip sits over the track area and maps finger X
 * directly to a 0..1 position (tap or drag to seek), matching the visual track of
 * ProgressBarLayer (bitmap track spans 150..874 of 1024).
 */
class SeekTouchStrip(
    context: Context,
    private val getWidthPercent: () -> Int = { 80 },
    private val onDragStart: () -> Unit,
    private val onDragFraction: (Float) -> Unit,
    private val onDragEnd: (Float) -> Unit
) {
    private val appContext = context.applicationContext
    private val wm: WindowManager? = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private var attached = false
    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var screenWidth = 0
    private var density = 1f
    private var dragging = false
    private var lastFraction = 0f

    fun show(offsetDp: Int) {
        if (wm == null) return
        if (attached) {
            updateLayout(offsetDp)
            return
        }
        try {
            density = appContext.resources.displayMetrics.density
            screenWidth = appContext.resources.displayMetrics.widthPixels
            val widthPx = (screenWidth - (8 * density)).toInt().coerceAtLeast(200)
            val heightPx = (48 * density).toInt()
            val view = FrameLayout(appContext).apply {
                // Nearly transparent (not fully 0) so MIUI always treats the window as touchable.
                setBackgroundColor(0x01000000)
                isClickable = true
                setOnTouchListener { _, ev -> handleTouch(ev) }
            }
            val lp = WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = ((offsetDp - 10).coerceAtLeast(2) * density).toInt()
            }
            wm.addView(view, lp)
            root = view
            params = lp
            attached = true
            dragging = false
        } catch (_: Throwable) {
            attached = false
        }
    }

    private fun updateLayout(offsetDp: Int) {
        val lp = params ?: return
        val newY = ((offsetDp - 10).coerceAtLeast(2) * density).toInt()
        if (lp.y != newY) {
            lp.y = newY
            try { root?.let { wm?.updateViewLayout(it, lp) } } catch (_: Throwable) {}
        }
    }

    fun hide() {
        if (attached) {
            attached = false
            dragging = false
            try {
                val v = root
                if (v != null) {
                    v.visibility = View.GONE
                    try { wm?.removeViewImmediate(v) } catch (_: Throwable) { wm?.removeView(v) }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun destroy() {
        hide()
        root = null
        params = null
    }

    /** Maps raw X onto the visual track (150..874 of the 1024-wide bar bitmap, 80dp side margin). */
    private fun fractionForX(rawX: Float): Float {
        if (screenWidth <= 0 || density <= 0f) return 0f
        val pct = getWidthPercent().coerceIn(50, 100)
        val barWidth = (screenWidth * pct / 100f).coerceAtLeast(120f)
        val barLeft = (screenWidth - barWidth) / 2f
        val trackLeft = barLeft + barWidth * (150f / 1024f)
        val trackRight = barLeft + barWidth * (874f / 1024f)
        if (trackRight <= trackLeft) return 0f
        return ((rawX - trackLeft) / (trackRight - trackLeft)).coerceIn(0f, 1f)
    }

    private fun handleTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                val frac = fractionForX(ev.rawX)
                lastFraction = frac
                try { onDragStart() } catch (_: Throwable) {}
                try { onDragFraction(frac) } catch (_: Throwable) {}
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return true
                val frac = fractionForX(ev.rawX)
                lastFraction = frac
                try { onDragFraction(frac) } catch (_: Throwable) {}
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    val frac = fractionForX(ev.rawX)
                    lastFraction = frac
                    try { onDragEnd(frac) } catch (_: Throwable) {}
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    try { onDragEnd(lastFraction) } catch (_: Throwable) {}
                }
                return true
            }
        }
        return false
    }
}
