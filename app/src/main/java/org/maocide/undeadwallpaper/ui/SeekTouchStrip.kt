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
    private var screenHeight = 0
    private var density = 1f
    private var dragging = false
    private var lastFraction = 0f

    fun show(offsetDp: Int) {
        if (wm == null) return
        density = appContext.resources.displayMetrics.density
        screenWidth = appContext.resources.displayMetrics.widthPixels
        screenHeight = appContext.resources.displayMetrics.heightPixels
        if (attached && root != null && params != null) {
            updateLayout(offsetDp)
            return
        }
        try {
            val (left, right, heightPx, bottomOffset) = computeGeometry(offsetDp) ?: return
            val view = FrameLayout(appContext).apply {
                // Nearly transparent (not fully 0) so MIUI always treats the window as touchable.
                setBackgroundColor(0x01000000)
                isClickable = true
                setOnTouchListener { _, ev -> handleTouch(ev) }
            }
            val lp = WindowManager.LayoutParams(
                (right - left).toInt().coerceAtLeast(1),
                heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                x = left.toInt()
                y = bottomOffset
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

    /** Geometry of the visible track only, so taps outside the track are never intercepted. */
    private fun computeGeometry(offsetDp: Int): TrackGeometry? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val pct = getWidthPercent().coerceIn(50, 100)
        val barWidth = (screenWidth * pct / 100f).coerceAtLeast(120f)
        val barLeft = (screenWidth - barWidth) / 2f
        val trackLeft = barLeft + barWidth * (150f / 1024f)
        val trackRight = barLeft + barWidth * (874f / 1024f)
        if (trackRight <= trackLeft) return null
        val heightPx = (44f * density).toInt().coerceAtLeast(1)
        // Track center sits slightly above the bitmap bottom (centerY = 154/190 of bitmap height).
        val barBottomFromBottom = offsetDp * density
        val trackCenterFromBottom = barBottomFromBottom - barWidth * (36f / 1024f)
        val bottomOffset = (trackCenterFromBottom - heightPx / 2f).toInt().coerceAtLeast(0)
        return TrackGeometry(trackLeft, trackRight, heightPx, bottomOffset)
    }

    private data class TrackGeometry(
        val left: Float,
        val right: Float,
        val heightPx: Int,
        val bottomOffset: Int
    )

    private fun updateLayout(offsetDp: Int) {
        val lp = params ?: return
        val (left, right, heightPx, bottomOffset) = computeGeometry(offsetDp) ?: return
        val newWidth = (right - left).toInt().coerceAtLeast(1)
        if (lp.x != left.toInt() || lp.y != bottomOffset || lp.width != newWidth || lp.height != heightPx) {
            lp.x = left.toInt()
            lp.y = bottomOffset
            lp.width = newWidth
            lp.height = heightPx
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

    /** Maps raw X onto the visual track (150..874 of the 1024-wide bar bitmap). */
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
