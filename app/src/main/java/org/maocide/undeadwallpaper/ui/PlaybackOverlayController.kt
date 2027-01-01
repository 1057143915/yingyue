// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bottom "dock" style floating playback progress bar (TYPE_APPLICATION_OVERLAY).
 * Shows the current video's time and a draggable SeekBar. Dragging pauses playback, releasing
 * seeks to the chosen position and resumes. Shown only while the wallpaper is visible and settled
 * on the home screen; removed otherwise (no background polling).
 */
class PlaybackOverlayController(
    context: Context,
    private val scope: CoroutineScope,
    private val getPosition: suspend () -> Long,
    private val getDuration: suspend () -> Long,
    private val onSeek: (Long) -> Unit,
    private val onDragState: (Boolean) -> Unit
) {
    private val appContext = context.applicationContext
    private val wm: WindowManager? = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var attached = false
    private var dragging = false
    private var lastWidthPct = 80
    private var lastAlphaPct = 100
    private var durationMs = 0L
    private var ticker: Job? = null
    private val updating = AtomicBoolean(false)

    private var root: LinearLayout? = null
    private var timeNow: TextView? = null
    private var timeTotal: TextView? = null
    private var seekBar: SeekBar? = null
    private var params: WindowManager.LayoutParams? = null

    fun show(offsetDp: Int, widthPct: Int = 80, alphaPct: Int = 100) {
        if (!Settings.canDrawOverlays(appContext) || wm == null) return
        lastWidthPct = widthPct.coerceIn(50, 100)
        lastAlphaPct = alphaPct.coerceIn(30, 100)
        if (attached) {
            updateOffset(offsetDp)
            return
        }
        try {
            val view = buildView()
            val screenWidth = appContext.resources.displayMetrics.widthPixels
            val density = appContext.resources.displayMetrics.density
            val widthPx = (screenWidth * lastWidthPct / 100f).toInt().coerceAtLeast(200)
            val heightPx = (30 * density).toInt()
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
                y = (offsetDp.coerceIn(16, 400) * density).toInt()
            }
            view.alpha = lastAlphaPct / 100f
            root = view
            params = lp
            wm.addView(view, lp)
            attached = true
            dragging = false
            startTicker()
        } catch (_: Throwable) {
            attached = false
        }
    }

    private fun updateOffset(offsetDp: Int) {
        val lp = params ?: return
        val dm = appContext.resources.displayMetrics
        val newY = (offsetDp.coerceIn(16, 400) * dm.density).toInt()
        val newW = (dm.widthPixels * lastWidthPct / 100f).toInt().coerceAtLeast(200)
        var changed = false
        if (lp.y != newY) { lp.y = newY; changed = true }
        if (lp.width != newW) { lp.width = newW; changed = true }
        root?.alpha = lastAlphaPct / 100f
        if (changed) {
            try {
                root?.let { wm?.updateViewLayout(it, lp) }
            } catch (_: Throwable) {
            }
        }
    }

    fun hide() {
        ticker?.cancel()
        ticker = null
        if (attached) {
            attached = false
            dragging = false
            try {
                val v = root
                if (v != null) {
                    // Hide synchronously so no stale overlay frame ("ghost") lingers over apps.
                    v.visibility = View.GONE
                    try {
                        wm?.removeViewImmediate(v)
                    } catch (_: Throwable) {
                        wm?.removeView(v)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun destroy() {
        hide()
        root = null
        params = null
        timeNow = null
        timeTotal = null
        seekBar = null
    }

    private fun dp(v: Int): Int =
        (v * appContext.resources.displayMetrics.density + 0.5f).toInt()

    private fun buildView(): LinearLayout {
        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = null
            setPadding(dp(4), 0, dp(4), 0)
        }
        timeNow = TextView(appContext).apply {
            text = "0:00"
            textSize = 9f
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(2f, 0f, 1f, Color.BLACK)
        }
        timeTotal = TextView(appContext).apply {
            text = "0:00"
            textSize = 9f
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(2f, 0f, 1f, Color.BLACK)
        }
        seekBar = SeekBar(appContext).apply {
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(0xFF3CDC84.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0x99FFFFFF.toInt())
            thumbTintList = ColorStateList.valueOf(0xFF3CDC84.toInt())
            background = null
            splitTrack = false
            layoutParams = LinearLayout.LayoutParams(0, dp(26), 1f).apply {
                setMargins(dp(6), 0, dp(6), 0)
            }
        }
        row.addView(timeNow)
        row.addView(seekBar)
        row.addView(timeTotal)

        seekBar?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && dragging && durationMs > 0L) {
                    timeNow?.text = fmt(progress.toLong() * durationMs / 1000L)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                if (durationMs <= 0L) return
                dragging = true
                try { onDragState(true) } catch (_: Throwable) {}
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (!dragging) return
                dragging = false
                val target = if (durationMs > 0L) {
                    (seekBar?.progress ?: 0).toLong() * durationMs / 1000L
                } else 0L
                try { onSeek(target) } catch (_: Throwable) {}
                try { onDragState(false) } catch (_: Throwable) {}
                updatePositionLabel(target, durationMs)
            }
        })
        return row
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive && attached) {
                if (!dragging && updating.compareAndSet(false, true)) {
                    try {
                        val pos = try { getPosition() } catch (_: Throwable) { 0L }
                        val dur = try { getDuration() } catch (_: Throwable) { 0L }
                        if (attached && !dragging) {
                            applyProgress(pos, dur)
                        }
                    } catch (_: Throwable) {
                    } finally {
                        updating.set(false)
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun applyProgress(posMs: Long, durMs: Long) {
        if (durMs <= 0L) return
        durationMs = durMs
        val clamped = posMs.coerceIn(0L, durMs)
        seekBar?.progress = (clamped * 1000L / durMs).toInt().coerceIn(0, 1000)
        updatePositionLabel(clamped, durMs)
    }

    private fun updatePositionLabel(posMs: Long, durMs: Long) {
        timeNow?.text = fmt(posMs)
        timeTotal?.text = fmt(durMs)
    }

    private fun fmt(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%d:%02d", m, s)
    }
}
